import {describe,it,expect,vi} from 'vitest';
import {ChannelClient,ChannelError,submissionUnknown,activeRun,type AgentRunView} from '../channel';
const reply=(body:unknown,status=200)=>new Response(JSON.stringify(body),{status,headers:{'Content-Type':'application/json'}});
const accessBody={accessToken:'controlled-memory-only-token',expiresAt:'2099-01-01T00:00:00Z',presentation:{homeId:'home'}};
describe('consumer-only channel client',()=>{
 it('stops using an experience token after unpublish or access-mode change',async()=>{for(const [status,code] of [[404,'EXPERIENCE_UNPUBLISHED'],[403,'EXPERIENCE_ACCESS_MODE_CHANGED']] as const){const transport=vi.fn().mockResolvedValueOnce(reply(accessBody)).mockResolvedValueOnce(reply({code},status)),client=new ChannelClient(transport,'experience');await client.guest(crypto.randomUUID());await expect(client.sessions()).rejects.toMatchObject({code});expect(client.authenticated).toBe(false);await expect(client.sessions()).rejects.toMatchObject({code:'CHANNEL_EXPIRED'});expect(transport).toHaveBeenCalledTimes(2);}});
 it('public guests use independent experience APIs and never send a Studio cookie',async()=>{const id='a1234567-1234-1234-1234-123456789abc',transport=vi.fn().mockResolvedValueOnce(reply(accessBody)).mockResolvedValueOnce(reply({items:[]})),client=new ChannelClient(transport,'experience');const result=await client.guest(id);expect(result).not.toHaveProperty('accessToken');expect(transport.mock.calls[0][0]).toBe(`/api/mobile/experiences/${id}/guest`);expect(transport.mock.calls[0][1].credentials).toBe('omit');await client.sessions();expect(transport.mock.calls[1][0]).toBe('/api/mobile/experience-channel/sessions');expect(transport.mock.calls[1][1].headers.get('Authorization')).toBe(`Bearer ${accessBody.accessToken}`);});
 it.each(['experience-preview','preview-legacy'] as const)('opens %s locally without exchange or cookies', async mode=>{
   const transport=vi.fn().mockResolvedValueOnce(reply({items:[]}));
   const client=new ChannelClient(transport,mode);
   expect(client).not.toHaveProperty('exchange');
   const result=client.connectPreview(accessBody as Parameters<ChannelClient['connectPreview']>[0]);
   expect(result).not.toHaveProperty('accessToken');
   expect(transport).not.toHaveBeenCalled();
   await client.sessions();
   const [path,init]=transport.mock.calls[0];
   expect(path).toBe(mode==='preview-legacy'?'/api/mobile/channel/sessions':'/api/mobile/experience-channel/sessions');
   expect(init.credentials).toBe('omit');
   expect(init.headers.get('Authorization')).toBe('Bearer controlled-memory-only-token');
   expect(JSON.stringify(client)).not.toContain(accessBody.accessToken);
 });
 it('reconciliation retains explicit caller idempotency key and never automatically replays a failed POST',async()=>{const transport=vi.fn().mockResolvedValueOnce(reply(accessBody)).mockRejectedValueOnce(new TypeError('Disconnected')).mockResolvedValueOnce(reply({accepted:true,sessionId:'session',run:null,presentation:{}}));const client=new ChannelClient(transport,'experience');await client.guest(crypto.randomUUID());await expect(client.send({input:'hello'},'fixed-key')).rejects.toThrow('Disconnected');expect(transport).toHaveBeenCalledTimes(2);await client.send({input:'hello'},'fixed-key');expect(transport.mock.calls[1][1].headers.get('Idempotency-Key')).toBe('fixed-key');expect(transport.mock.calls[2][1].headers.get('Idempotency-Key')).toBe('fixed-key');});
 it('clears revoked tokens and refuses subsequent requests until authorized again',async()=>{const transport=vi.fn().mockResolvedValueOnce(reply(accessBody)).mockResolvedValueOnce(reply({code:'CHANNEL_REVOKED'},401));const client=new ChannelClient(transport,'experience');await client.guest(crypto.randomUUID());await expect(client.sessions()).rejects.toMatchObject({status:401});await expect(client.sessions()).rejects.toMatchObject({code:'CHANNEL_EXPIRED'});expect(transport).toHaveBeenCalledTimes(2);});
 it('invalidates access when the published presentation changed before first send',async()=>{const transport=vi.fn().mockResolvedValueOnce(reply(accessBody)).mockResolvedValueOnce(reply({code:'MOBILE_PRESENTATION_CHANGED',message:'重新授权'},409));const client=new ChannelClient(transport,'experience');await client.guest(crypto.randomUUID());await expect(client.send({input:'query'},'key')).rejects.toMatchObject({code:'MOBILE_PRESENTATION_CHANGED'});expect(client.authenticated).toBe(false);expect(transport).toHaveBeenCalledTimes(2);});
 it('never treats uncertain delivery or transport failure as a safe new-key retry',()=>{expect(submissionUnknown(new ChannelError(409,'DELIVERY_RESULT_UNKNOWN','unknown'))).toBe(true);expect(submissionUnknown(new ChannelError(503,'UPSTREAM_TIMEOUT','unknown'))).toBe(true);expect(submissionUnknown(new TypeError('disconnect'))).toBe(true);expect(submissionUnknown(new ChannelError(403,'DENIED','denied'))).toBe(false);});
 it('rejects empty and oversized input before any HTTP dispatch',()=>{const transport=vi.fn();const client=new ChannelClient(transport);expect(()=>client.send({input:' '},'key')).toThrow('32768');expect(()=>client.send({input:'x'.repeat(32769)},'key')).toThrow('32768');expect(transport).not.toHaveBeenCalled();});
 it('requires a valid future expiry before retaining a token',async()=>{const transport=vi.fn().mockResolvedValueOnce(reply({...accessBody,expiresAt:'invalid'}));const client=new ChannelClient(transport,'experience');await expect(client.guest(crypto.randomUUID())).rejects.toMatchObject({code:'CHANNEL_EXPIRED'});expect(client.authenticated).toBe(false);});
});
describe('public run projections',()=>{
 const run:AgentRunView={id:'run',sessionId:'session',input:'input',status:'running',result:null,createdAt:'2026-11-01T00:00:00Z',lastSequence:'0'};
 it('failed, cancelled and unknown outcomes are terminal; cancellation request still awaits confirmation',()=>{for(const status of ['failed','cancelled','unknown','succeeded','timed_out'] as const)expect(activeRun({...run,status})).toBe(false);expect(activeRun({...run,status:'cancel_requested'})).toBe(true);});
});
