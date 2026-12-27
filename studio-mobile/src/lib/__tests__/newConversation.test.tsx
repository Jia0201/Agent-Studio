import {renderToStaticMarkup} from 'react-dom/server';
import {expect, it, vi} from 'vitest';
import {ChannelClient, type ChannelMode} from '../channel';
import type {MobileHome, MobilePresentation} from '@agent-studio/contracts/legacy/agent/mobile-home';
import type {AgentRunView} from '../channel';
import {acceptedTurn, updateRun, useChat} from '../useChat';
import {ChannelFilePicker} from '@/components/SessionFiles';

// A connected, idle H5. Exercise the actual navigation action used by both the header and the host.
async function connect(preview: boolean, mode: ChannelMode = 'experience', settings: Record<string, unknown> = {}, draft = '') {
  const transport = vi.fn();
  const access = {
    accessToken: crypto.randomUUID(), expiresAt: new Date(Date.now() + 60_000).toISOString(),
    presentation: {document:{name:'已授权的首页', ...settings}},
  };
  const client = new ChannelClient(transport, preview ? 'experience-preview' : mode);
  if (!preview && mode === 'experience') transport.mockResolvedValueOnce(Response.json(access));
  const initial = !preview && mode === 'experience' ? await client.guest(crypto.randomUUID())
    : client.connectPreview(access as Parameters<ChannelClient['connectPreview']>[0]);
  let chat!: ReturnType<typeof useChat>;
  function Connected() {
    chat = useChat(client, initial.presentation, initial.expiresAt);
    if (draft && !chat.input) chat.setInput(draft);
    return null;
  }
  renderToStaticMarkup(<Connected/>);
  transport.mockClear();
  return {chat, transport, client};
}

it('starts a fresh chat in an authorized preview without a presentation request or a second authorization', async () => {
  const {chat, transport} = await connect(true);
  expect(await chat.navigate()).toBe(true);
  expect(transport).not.toHaveBeenCalled();
  transport.mockResolvedValueOnce(Response.json({sessionId:'previous', presentation:{}, runs:[]}));
  expect(await chat.navigate('previous')).toBe(true);
  expect(transport.mock.calls.map(([url]) => url)).toEqual(['/api/mobile/experience-channel/sessions/previous']);
});

it.each(['experience', 'preview-legacy'] as const)('still reads current publication in non-preview %s', async mode => {
  const {chat, transport} = await connect(false, mode);
  transport.mockResolvedValueOnce(Response.json({document:{name:'最新发布'}}));
  expect(await chat.navigate()).toBe(true);
  const prefix = mode === 'experience' ? 'experience-channel' : 'channel';
  expect(transport.mock.calls.map(([url]) => url)).toEqual(['/api/mobile/' + prefix + '/presentation']);
});

it('sends ordinary text without requesting file access or adding a file grant', async () => {
  const {chat, transport} = await connect(true);
  transport.mockResolvedValueOnce(Response.json({code: 'INVALID_MESSAGE'}, {status: 400}));
  await chat.send('你好');
  expect(chat.files.payload).toEqual({});
  expect(transport).toHaveBeenCalledTimes(1);
  expect(JSON.parse(transport.mock.calls[0][1].body)).toEqual({ input: '你好' });
});

it.each([true, false])('sends a welcome question once, without the pending draft or attachment (preview=%s)', async preview => {
  const {chat, transport} = await connect(preview, 'experience', {questions: ['查询订单']}, '暂不发送的草稿');
  const attachments = [{name: 'draft.txt', contentBase64: btoa('draft')}];
  chat.files.payload = {fileAccess: true, attachments};
  const clear = vi.spyOn(chat.files, 'clear');
  transport.mockResolvedValueOnce(Response.json({accepted: true, run: null, sessionId: crypto.randomUUID(), presentation}));
  const question = chat.presentation.document.questions[0];
  await chat.send('   ');
  expect(transport).not.toHaveBeenCalled();
  const first = chat.send(question);
  const second = chat.send(question);
  expect(await first).toBe(true);
  expect(await second).toBeUndefined();
  expect(transport).toHaveBeenCalledTimes(1);
  const [url, init] = transport.mock.calls[0];
  expect(url).toBe('/api/mobile/experience-channel/runs');
  expect(init.method).toBe('POST');
  expect(JSON.parse(init.body)).toEqual({input: question});
  expect(clear).not.toHaveBeenCalled();
  expect(chat.input).toBe('暂不发送的草稿');
});

it.each([true, false])('preserves legacy attachments and requests access only on click (preview=%s)', async preview => {
  for (const settings of [{}, {showAttachments:false}, {inputsVersion:1, showAttachments:true}]) {
    const {chat, transport} = await connect(preview, 'experience', settings);
    const picker = renderToStaticMarkup(<ChannelFilePicker draft={chat.files} disabled={chat.filesLocked}/>);
    expect(picker).toContain('添加附件');
    expect(transport).not.toHaveBeenCalled();
    transport.mockResolvedValueOnce(Response.json({enabled:true}));
    chat.files.prepare();
    expect(transport.mock.calls.map(([url]) => url)).toEqual(['/api/mobile/experience-channel/agent-session-files']);
  }
});

it.each([true, false])('hides disabled attachments while allowing plain text (preview=%s)', async preview => {
  const {chat, transport} = await connect(preview, 'experience', {inputsVersion:1, showAttachments:false});
  expect(renderToStaticMarkup(<ChannelFilePicker draft={chat.files} disabled={chat.filesLocked}/>)).toBe('');
  chat.files.prepare();
  expect(transport).not.toHaveBeenCalled();
  expect(chat.files.payload).toEqual({});
  transport.mockResolvedValueOnce(Response.json({code:'INVALID_MESSAGE'}, {status:400}));
  await chat.send('你好');
  expect(transport.mock.calls.map(([url]) => url)).toEqual(['/api/mobile/experience-channel/runs']);
  expect(JSON.parse(transport.mock.calls[0][1].body)).toEqual({input:'你好'});
});

it('does not reuse a cleared preview identity', async () => {
  const {chat, transport, client} = await connect(true);
  client.clear();
  expect(await chat.navigate()).toBe(false);
  expect(transport).not.toHaveBeenCalled();
});

const document: MobileHome = { kind: 'mobile_home', name: '我的服务助手', applicationId: '11111111-1111-4111-8111-111111111111', style: 'chatgpt', title: '需要什么帮助？', description: '欢迎提问', inputPlaceholder: '输入你的问题', questions: ['查询订单'], showHistory: true, showAttachments: false, showVoice: false, cardVersionIds: [] };

const presentation: MobilePresentation = {homeId:crypto.randomUUID(), versionId:crypto.randomUUID(),
  revision:1, deploymentId:null, document, cards:[]};
const run: AgentRunView = {id:crypto.randomUUID(), sessionId:crypto.randomUUID(), input:'订单 B',
  status:'queued', lastSequence:'0'};

it('keeps an accepted session without inventing a run', () => {
  const pending = acceptedTurn({accepted:true, sessionId:run.sessionId, run:null, presentation});
  expect(pending.sessionId).toBe(run.sessionId);
  expect(pending.run).toBeNull();
  expect(() => acceptedTurn({sessionId:run.sessionId, run:null, presentation})).toThrow();
});

it('only accepts a run for the acknowledged session', () => {
  expect(acceptedTurn({run, presentation}).sessionId).toBe(run.sessionId);
  expect(() => acceptedTurn({accepted:true, sessionId:'other', run, presentation})).toThrow();
  expect(() => acceptedTurn({run,presentation}, {sessionId:'other',presentation})).toThrow();
});

it('keeps the original presentation when a newer version has been published', () => {
  const newer = {...presentation, revision:2, document:{...document, title:'新版首页'}};
  const receipt = {accepted:true, sessionId:run.sessionId, run:null, presentation:newer};
  expect(acceptedTurn(receipt, {sessionId:run.sessionId,presentation}).presentation).toEqual(presentation);
  expect(acceptedTurn(receipt).presentation).toEqual(newer);
});

it('replaces the active run in place and keeps earlier messages', () => {
  const older = {...run, id:crypto.randomUUID(), status:'failed' as const};
  const finished = {...run, status:'succeeded' as const, result:{text:'真实结果'}};
  const started = updateRun([older], run);
  expect(updateRun(started, finished)).toEqual([older, finished]);
  expect(started).toEqual([older, run]);
});
