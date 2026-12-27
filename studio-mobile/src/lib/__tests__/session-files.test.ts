import {describe, expect, it, vi} from 'vitest';
import {isSessionFileUrl, sessionFileAccept, sessionFileInput, verifiedSessionFile} from '@agent-studio/contracts/legacy/agent/sandbox';
import {ChannelClient} from '../channel';

const run = '12345678-1234-4321-8123-000000000002';
const file = {id:'12345678-1234-4321-8123-000000000003',name:'report.txt',size:3,
  sha256:'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'};
const binary = (text: string) => new Response(text,{headers:{'Content-Disposition':'attachment; filename=report.txt'}});

describe('mobile session files', () => {
  it('allows direct media, protects the channel download routes and leaves normal links alone', async () => {
    const direct = {enabled:true,scriptFiles:false};
    expect(sessionFileAccept(false)).toContain('.pdf');
    expect(sessionFileAccept(false)).not.toContain('.xlsx');
    expect(sessionFileAccept(true)).toContain('.xlsx');
    expect(await sessionFileInput([new File(['abc'],'photo.jpg')],direct)).toEqual({
      fileAccess:true,attachments:[{name:'photo.jpg',contentBase64:'YWJj'}],
    });
    await expect(sessionFileInput([new File(['abc'],'budget.xlsx')],direct)).rejects.toThrow('已授权');
    expect(isSessionFileUrl('/api/mobile/channel/agent-session-files/id')).toBe(true);
    expect(isSessionFileUrl('https://example.com/api/mobile/experience-channel/agent%2dsession-files/id')).toBe(true);
    expect(isSessionFileUrl('https://example.com/orders')).toBe(false);
  });

  it.each(['preview-legacy', 'experience'] as const)('uses the bound %s identity for every file request', async mode => {
    const session = mode === 'experience' ? 'exec_' + 'a'.repeat(32) : crypto.randomUUID();
    const prefix = mode === 'experience' ? '/api/mobile/experience-channel' : '/api/mobile/channel';
    const accessToken = crypto.randomUUID();
    const transport = vi.fn();
    const initial = {accessToken,expiresAt:'2099-01-01T00:00:00Z',presentation:{}};
    if(mode === 'experience') transport.mockResolvedValueOnce(Response.json(initial));
    transport
      .mockResolvedValueOnce(Response.json({enabled:true,scriptFiles:false}))
      .mockResolvedValueOnce(Response.json({accepted:true,sessionId:session}))
      .mockResolvedValueOnce(binary('abc'));
    const client = new ChannelClient(transport,mode);
    if(mode === 'experience') await client.guest(crypto.randomUUID());
    else client.connectPreview(initial as Parameters<ChannelClient['connectPreview']>[0]);
    transport.mockClear();
    const access = await client.fileAccess();
    const payload = await sessionFileInput([new File(['abc'],'input.txt')],access);
    await client.send({input:'test',...payload},'first');
    expect(JSON.parse(transport.mock.calls[1][1].body)).toEqual({
      input:'test',fileAccess:true,attachments:[{name:'input.txt',contentBase64:'YWJj'}],
    });
    expect(await (await client.download(session,run,file)).text()).toBe('abc');
    const calls = transport.mock.calls;
    expect(calls.map(([path]) => path)).toEqual([
      prefix+'/agent-session-files',prefix+'/runs',prefix+'/agent-session-files/'+[session,run,file.id].join('/'),
    ]);
    for (const [url,init] of calls) {
      expect(url).not.toContain(accessToken);
      expect(init.headers.get('Authorization')).toBe('Bearer '+accessToken);
      expect(init.credentials).toBe('omit');
      expect(init.redirect).toBe('error');
    }
    await expect(client.download('../admin',run,file)).rejects.toThrow('标识无效');
    await expect(client.download(session,run,{...file,id:'https://example.com'})).rejects.toThrow('标识无效');
    client.clear();
    await expect(client.download(session,run,file)).rejects.toMatchObject({code:'CHANNEL_EXPIRED'});
    expect(transport).toHaveBeenCalledTimes(3);
  });

  it('requires attachment disposition, size and digest before presenting bytes', async () => {
    await expect(verifiedSessionFile(new Response('abc'),file)).rejects.toThrow();
    await expect(verifiedSessionFile(binary('ab'),file)).rejects.toThrow();
    await expect(verifiedSessionFile(binary('xyz'),file)).rejects.toThrow();
    await expect(verifiedSessionFile(binary('abc'),file)).resolves.toBeInstanceOf(Blob);
  });
});
