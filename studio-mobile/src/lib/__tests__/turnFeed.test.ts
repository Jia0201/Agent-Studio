import {readFileSync} from 'node:fs';
import {expect, it, vi} from 'vitest';
import {ChannelClient, type AgentRunView, type ChannelMode} from '../channel';
import {recoverSubmission} from '../useTurnFeed';
import {subscribeTurn, startFeed, type Feed} from '../turnStream';

type State = {sessionId:string; runId:string; nextCursor:string; run:Partial<AgentRunView>};
const {valid, invalid, validStates, invalidStates} = JSON.parse(readFileSync(
  new URL('../../../../studio-contracts/fixtures/experience-reply-delta-v1.json', import.meta.url), 'utf8',
)) as {valid: {runId:string; eventSequence:string; payload:{reply_id:string;delta:string}}[]; invalid: unknown[]; validStates: State[]; invalidStates: State[]};
const run: AgentRunView = {
  id: valid[0].runId, sessionId: validStates[0].sessionId, status: 'running', lastSequence: '1',
  input: 'test', createdAt: '2026-12-26T01:01:00Z', result: null,
};
const start: Feed = {run, cursor:'0', reply:{runId:run.id, text:''}};
const frame = (type: string, data: unknown) => 'event: ' + type + '\r\ndata: ' + JSON.stringify(data) + '\r\n\r\n';
const stream = (body: string | ReadableStream) => new Response(body, {headers:{'Content-Type':'text/event-stream; charset=utf-8'}});
const encode = (s: string) => new TextEncoder().encode(s);
const final = frame('state', validStates[0]);

async function channel(mode: ChannelMode = 'experience-preview') {
  const request = vi.fn();
  const access = {
    accessToken:crypto.randomUUID(), expiresAt:'2099-01-01T00:00:00Z', presentation:{},
  };
  const client = new ChannelClient(request, mode);
  if (mode === 'experience') {
    request.mockResolvedValueOnce(Response.json(access));
    await client.guest(crypto.randomUUID());
  } else client.connectPreview(access as Parameters<ChannelClient['connectPreview']>[0]);
  request.mockClear();
  return {client, request};
}

it.each(['experience-preview', 'experience'] as const)('%s publishes split UTF-8 before completion and deduplicates the final text', async mode => {
  const {client, request} = await channel(mode);
  let socket!: ReadableStreamDefaultController<Uint8Array>;
  const cancel = vi.fn();
  request.mockResolvedValueOnce(stream(new ReadableStream({start(c) {socket = c;}, cancel})));
  const received: Feed[] = [];
  const pending = subscribeTurn(client, start, new AbortController().signal, page => received.push(page));
  const bytes = encode(': connected\n\n' + frame('delta',valid[0]));
  for (const byte of bytes) socket.enqueue(Uint8Array.of(byte));
  await vi.waitFor(() => expect(received[0]?.reply.text).toBe('你'), {timeout:10_000});
  socket.enqueue(encode(frame('delta', valid[0]) + frame('delta', valid[1]) + final));
  await pending;
  expect(received.map(page => page.reply.text)).toEqual(['你','你好','你好']);
  expect(received.at(-1)?.run).toMatchObject({input:'test',status:'succeeded'});
  expect(cancel).toHaveBeenCalledTimes(1);
  expect(request).toHaveBeenCalledTimes(1);
  const [url, options] = request.mock.calls[0];
  expect(url).toBe('/api/mobile/experience-channel/sessions/'+run.sessionId+'/events?runId='+run.id+'&after=0');
  expect(options.headers.has('Authorization')).toBe(true);
  expect(options.headers.get('Accept')).toBe('text/event-stream');
  expect(options.credentials).toBe('omit');
  expect(options.redirect).toBe('error');
});

it('reconnects only by SSE GET with the last committed sequence and never re-posts', async () => {
  const {client, request} = await channel();
  request.mockResolvedValueOnce(stream(frame('delta',valid[0]) + 'event: delta\ndata: {'))
    .mockResolvedValueOnce(stream(frame('delta',valid[1]) + final));
  const received: Feed[] = [];
  await subscribeTurn(client, start, new AbortController().signal, value => received.push(value));
  expect(received.map(page => page.reply.text)).toEqual(['你','你好','你好']);
  expect(request.mock.calls.map(([url]) => new URL(url,'https://example.invalid').searchParams.get('after')))
    .toEqual(['0',valid[0].eventSequence]);
  expect(request.mock.calls.every(([,options]) => !options.method && options.headers.get('Accept') === 'text/event-stream')).toBe(true);
});

it.each(['experience-preview', 'experience'] as const)('%s rejects invalid, cross-session, cross-run and private frames without retry', async mode => {
  const {client, request} = await channel(mode);
  const publish = vi.fn();
  const bad = [
    ...invalid.map(event => frame('delta',event)), frame('delta',{...valid[0],runId:'other'}),
    frame('delta',{...valid[0],source:'child'}), frame('delta',{...valid[0],eventType:'model.reasoning'}),
    frame('delta',{...valid[0],payload:{...valid[0].payload,source:'child'}}),
    ...invalidStates.map(state => frame('state',state)), frame('state',{...validStates[0],sessionId:'other'}),
    frame('state',{...validStates[0],run:{...validStates[0].run,input:'untrusted'}}),
    frame('state',{...validStates[0],run:{...validStates[0].run,id:'other'}}), frame('raw', valid[0]),
  ];
  for (const input of bad) {
    request.mockResolvedValueOnce(stream(input));
    await expect(subscribeTurn(client, start, new AbortController().signal, publish))
      .rejects.toMatchObject({code:'INVALID_EVENT_STREAM'});
  }
  expect(request).toHaveBeenCalledTimes(bad.length);
  expect(publish).not.toHaveBeenCalled();
});

it('ends a subscription immediately on revocation and never converts a JSON response to polling', async () => {
  const {client, request} = await channel();
  request.mockResolvedValueOnce(Response.json({items:[]}))
    .mockResolvedValueOnce(Response.json({code:'CHANNEL_REVOKED'}, {status:401}));
  const signal = new AbortController().signal;
  await expect(subscribeTurn(client, start, signal, vi.fn())).rejects.toMatchObject({code:'INVALID_EVENT_STREAM'});
  await expect(subscribeTurn(client, start, signal, vi.fn())).rejects.toMatchObject({status:401});
  expect(client.authenticated).toBe(false);
  expect(request).toHaveBeenCalledTimes(2);
});

it('drops queued events on navigation and closes the old stream', async () => {
  const {client, request} = await channel();
  const controller = new AbortController();
  request.mockResolvedValueOnce(stream(frame('delta',valid[0])+frame('delta',valid[1])+final));
  const publish = vi.fn(() => controller.abort());
  await expect(subscribeTurn(client, start, controller.signal, publish)).rejects.toMatchObject({name:'AbortError'});
  expect(publish).toHaveBeenCalledTimes(1);
  expect(request).toHaveBeenCalledTimes(1);
});

it('limits standalone home SSE to public states', async () => {
  const {client, request} = await channel('preview-legacy');
  const signal = new AbortController().signal;
  const publish = vi.fn();
  request.mockResolvedValueOnce(stream(final)).mockResolvedValueOnce(stream(frame('delta',valid[0])));
  await subscribeTurn(client, start, signal, publish);
  expect(publish.mock.calls[0][0].reply.text).toBe('你好');
  await expect(subscribeTurn(client, start, signal, publish)).rejects.toMatchObject({code:'INVALID_EVENT_STREAM'});
  expect(publish).toHaveBeenCalledTimes(1);
  expect(request).toHaveBeenCalledTimes(2);
  expect(request.mock.calls.every(([url, init]) => url.startsWith('/api/mobile/channel/sessions/')
    && init.headers.get('Accept') === 'text/event-stream')).toBe(true);
});

it('starts at the first submission receipt watermark, never the watermark of a restored history', async () => {
  const {client, request} = await channel();
  const accepted = {...run, lastSequence:'9007199254740991'};
  request.mockResolvedValueOnce(stream(frame('delta',valid[0]) + final));
  await subscribeTurn(client, startFeed(accepted, true), new AbortController().signal, vi.fn());
  expect(request.mock.calls[0][0]).toContain('after=9007199254740991');
  expect(startFeed(accepted).cursor).toBe('0');
  expect(startFeed({...run, lastSequence:'invalid'},true).cursor).toBe('0');
});

it('uses only one session read when no run is visible and rejects late or cross-session responses', async () => {
  const {client, request} = await channel();
  const existing = {sessionId:run.sessionId, runs:[run]};
  request.mockResolvedValueOnce(Response.json(existing));
  await expect(recoverSubmission(client, run.sessionId, new Set([run.id]), new AbortController().signal)).resolves.toBeUndefined();
  expect(request).toHaveBeenCalledTimes(1);
  request.mockResolvedValueOnce(Response.json(existing));
  const controller = new AbortController();
  const read = recoverSubmission(client, run.sessionId, new Set(), controller.signal);
  controller.abort();
  await expect(read).rejects.toMatchObject({name:'AbortError'});
  request.mockResolvedValueOnce(Response.json({sessionId:run.sessionId, runs:[{...run, sessionId:'other'}]}));
  await expect(client.session(run.sessionId)).rejects.toThrow();
});

it('delivers the official attachment and tool approval when the state arrives before any text', async () => {
  const {client, request} = await channel();
  const file = {id:crypto.randomUUID(), name:'report.txt', size:3, sha256:'0'.repeat(64)};
  const approval = {language:'python', approvalId:crypto.randomUUID(), expiresAt:'2099-01-01', inputSha256:'0'.repeat(64)};
  const waiting = {...validStates[0], nextCursor:'2',
    run:{id:run.id, sessionId:run.sessionId, status:'waiting_tool_confirmation', attachments:[file], scriptApproval:approval}};
  request.mockResolvedValueOnce(stream(frame('state',waiting) + final));
  const received: Feed[] = [];
  await subscribeTurn(client, start, new AbortController().signal, current => received.push(current));
  expect(received[0].run.attachments).toEqual([file]);
  expect(received[0].run.scriptApproval).toEqual(approval);
  expect(received[1].run.scriptApproval).toBeUndefined();
  expect(received[1].run.attachments).toEqual([file]);
});

it('accepts the queued receipt and retains the input while the running state adds file metadata and time', async () => {
  const {client, request} = await channel();
  const queued: AgentRunView = {id:run.id, sessionId:run.sessionId, input:'首轮', status:'queued', lastSequence:'0'};
  const file = {id:crypto.randomUUID(), name:'photo.jpg', size:12, sha256:'0'.repeat(64)};
  const running = {...validStates[0], nextCursor:'1', run:{id:run.id, sessionId:run.sessionId,
    status:'running', createdAt:run.createdAt, attachments:[file]}};
  request.mockResolvedValueOnce(Response.json({accepted:true,sessionId:run.sessionId,run:queued,presentation:{}}))
    .mockResolvedValueOnce(stream(frame('state',running) + final));
  const accepted = await client.send({input:queued.input}, crypto.randomUUID());
  const received: Feed[] = [];
  await subscribeTurn(client, startFeed(accepted.run!,true), new AbortController().signal, next => received.push(next));
  expect(request.mock.calls[1][0]).toContain('&after=0');
  expect(received[0].run).toMatchObject({input:'首轮', createdAt:run.createdAt, status:'running', attachments:[file]});
  expect(received[1].run).toMatchObject({input:'首轮', status:'succeeded', attachments:[file]});
});

it('rejects traversal, malformed run IDs and invalid cursors before attaching a consumer token', async () => {
  const {client, request} = await channel();
  for (const [session, id, after] of [['../../auth',run.id,'0'], [run.sessionId,'..','0'], [run.sessionId,run.id,'-1']]) {
    await expect(client.subscribe(session, id, after, new AbortController().signal))
      .rejects.toMatchObject({status:400,code:after === '-1' ? 'INVALID_CURSOR' : 'CHANNEL_PATH_DENIED'});
  }
  expect(request).not.toHaveBeenCalled();
});

it('switches replies, ignores old and repeated large sequences and replaces the partial answer at completion', async () => {
  const {client, request} = await channel();
  const changed = {...valid[1],payload:{reply_id:'next',delta:'处理中'}};
  const terminal = {...validStates[0],run:{...validStates[0].run,result:{text:'最终答案'}}};
  const frames = [valid[0], changed, valid[0], changed].map(value => frame('delta',value)).join('');
  request.mockResolvedValueOnce(stream(frames + frame('state',terminal)));
  const received: Feed[] = [];
  await subscribeTurn(client, start, new AbortController().signal, value => received.push(value));
  expect(received.map(page => page.reply.text)).toEqual(['你','处理中','最终答案']);
  expect(received.map(page => page.cursor)).toEqual(['9007199254740992','9007199254740993','9007199254740994']);
});

it.each(['approval_timeout','unconfirmed'])('accepts %s without replaying a turn', async reason => {
  const {client,request} = await channel();
  const failed = validStates.find(state => state.run.failureReason === reason);
  expect(failed?.run.status).toBe('failed');
  request.mockResolvedValueOnce(stream(frame('state',failed)));
  const received: Feed[] = [];
  await subscribeTurn(client,start,new AbortController().signal,value=>received.push(value));
  expect(received.at(-1)?.run.failureReason).toBe(reason);
  expect(request).toHaveBeenCalledTimes(1);
});
