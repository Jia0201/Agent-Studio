import {expect, it, vi} from 'vitest';
import {readFileSync} from 'node:fs';
import {ChannelClient, type ChannelMode} from '../channel';
import {watchHomeIcon} from '../useHomeIcon';

const png = Uint8Array.of(137, 80, 78, 71, 13, 10, 26, 10);
const image = () => new Response(png, {headers:{'Content-Type':'image/png'}});
const access = () => ({
  accessToken:crypto.randomUUID(), expiresAt:new Date(Date.now() + 60_000).toISOString(),
  presentation:{homeId:crypto.randomUUID()},
}) as Parameters<ChannelClient['connectPreview']>[0];

async function connected(mode:ChannelMode = 'experience-preview') {
  const token = access();
  const request = vi.fn();
  const client = new ChannelClient(request, mode);
  if (mode === 'experience') {
    request.mockResolvedValueOnce(Response.json(token));
    await client.guest(crypto.randomUUID());
    request.mockClear();
  } else client.connectPreview(token);
  return {client, request, token};
}

it('uses the shared icon contract and never requests invalid or absent assets', async () => {
  const {valid, invalid} = JSON.parse(readFileSync(
    new URL('../../../../studio-contracts/fixtures/mobile-home-icons.json', import.meta.url), 'utf8'
  ));
  const {client, request} = await connected();
  for (const home of [...invalid, valid[0]]) {
    expect(await client.homeIcon(home.iconAssetId)).toBeUndefined();
  }
  expect(request).not.toHaveBeenCalled();
  request.mockResolvedValueOnce(image());
  expect(await client.homeIcon(valid[1].iconAssetId)).toBeInstanceOf(Blob);
});

it.each(['experience-preview', 'experience', 'preview-legacy'] as const)(
  'reads each bound %s icon once without asset paths or management cookies', async mode => {
    const {client, request, token} = await connected(mode);
    const id = crypto.randomUUID(), historyId = crypto.randomUUID();
    const session = 'exec_' + 'b'.repeat(32);
    expect(await client.homeIcon(undefined)).toBeUndefined();
    expect(await client.homeIcon('https://other.example/x.png')).toBeUndefined();
    await expect(client.homeIcon(id, '../admin')).rejects.toMatchObject({code:'CHANNEL_PATH_DENIED'});
    expect(request).not.toHaveBeenCalled();
    request.mockResolvedValueOnce(image()).mockResolvedValueOnce(image());
    const first = await client.homeIcon(id);
    expect(first?.type).toBe('image/png');
    expect(await client.homeIcon(id)).toBe(first);
    await client.homeIcon(historyId, session);
    expect(await client.homeIcon(id)).toBe(first);
    const base = mode === 'preview-legacy' ? '/api/mobile/channel' : '/api/mobile/experience-channel';
    expect(request.mock.calls.map(([path]) => path)).toEqual([base + '/icon', base + '/sessions/' + session + '/icon']);
    for (const [,init] of request.mock.calls) {
      expect(init.headers.get('Authorization')).toBe('Bearer ' + token.accessToken);
      expect(init.headers.get('Accept')).toBe('image/png');
      expect(init).toMatchObject({credentials:'omit', redirect:'error', cache:'no-store'});
    }
    client.clear();
    await expect(client.homeIcon(id)).rejects.toMatchObject({code:'CHANNEL_EXPIRED'});
    expect(request).toHaveBeenCalledTimes(2);
  });

it('rejects a wrong content type, malformed bytes or oversized streams without disabling chat', async () => {
  const {client, request} = await connected();
  const id = crypto.randomUUID();
  for (const response of [
    new Response(png, {headers:{'Content-Type':'image/svg+xml'}}),
    new Response('<svg/>', {headers:{'Content-Type':'image/png'}}),
    new Response(png, {headers:{'Content-Type':'image/png','Content-Length':'1000000'}}),
    new Response(new Blob([png, new Uint8Array(512*1024)], {type:'image/png'})),
  ]) {
    request.mockResolvedValueOnce(response);
    await expect(client.homeIcon(id)).rejects.toMatchObject({code:'INVALID_HOME_ICON'});
    expect(client.authenticated).toBe(true);
  }
});

it('uses one object URL, restores the mark on decode failure, and revokes on navigation', async () => {
  const {client, request} = await connected();
  const id = crypto.randomUUID();
  const update = vi.fn();
  const revoke = vi.spyOn(URL, 'revokeObjectURL');
  try {
    request.mockResolvedValueOnce(image());
    watchHomeIcon(client, id, undefined, update)();
    const close = watchHomeIcon(client, id, undefined, update);
    await vi.waitFor(() => expect(update).toHaveBeenCalledOnce());
    const icon = update.mock.calls[0][0];
    expect(icon.src).toMatch(/^blob:/);
    icon.onError();
    expect(update).toHaveBeenLastCalledWith();
    close();
    expect(revoke).toHaveBeenCalledExactlyOnceWith(icon.src);
    const next = watchHomeIcon(client, id, undefined, update);
    await vi.waitFor(() => expect(update).toHaveBeenCalledTimes(3));
    next();
    expect(revoke).toHaveBeenLastCalledWith(update.mock.calls[2][0].src);
    expect(request).toHaveBeenCalledOnce();
  } finally {
    revoke.mockRestore();
  }
});

it('ignores a late response after leaving a historical session', async () => {
  const {client, request} = await connected();
  let resolve!: (response:Response) => void;
  request.mockReturnValueOnce(new Promise<Response>(finish => {resolve = finish;}));
  const update = vi.fn();
  const stop = watchHomeIcon(client, crypto.randomUUID(), crypto.randomUUID(), update);
  await Promise.resolve();
  stop();
  expect(request.mock.calls[0][1].signal.aborted).toBe(true);
  resolve(image());
  await new Promise(done => setImmediate(done));
  expect(update).not.toHaveBeenCalled();
});
