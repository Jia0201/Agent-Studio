import {describe,it,expect,vi} from 'vitest';
import {trustedCommand,notifyHost,type HostConnection} from '../host-control';
describe('H5 host control boundary',()=>{
 const host={postMessage:vi.fn()} as unknown as Window,connection:HostConnection={host,origin:'https://studio.example',nonce:'0123456789abcdef'};
 const command={type:'agent-studio.h5.select-session',protocolVersion:1,nonce:connection.nonce,requestId:'request-1',sessionId:'a1234567-1234-1234-1234-123456789abc'};
 it('requires the source window, exact origin, protocol and nonce together',()=>{
  const event={source:host,origin:connection.origin,data:command};expect(trustedCommand(event,connection)).toEqual(command);
  for(const variant of [{...event,source:{} as Window},{...event,origin:'https://studio.example.attacker.test'},{...event,data:{...command,nonce:'wrong'}},{...event,data:{...command,protocolVersion:2}},{...event,data:{...command,accessToken:'must-not-forward'}}])expect(trustedCommand(variant,connection)).toBeNull();
 });
 it('sends only a scoped notice to the exact host origin',()=>{
  notifyHost(connection,{type:'agent-studio.h5.authorization-expired',code:'CHANNEL_EXPIRED'});
  expect(host.postMessage).toHaveBeenCalledWith({type:'agent-studio.h5.authorization-expired',code:'CHANNEL_EXPIRED',protocolVersion:1,nonce:connection.nonce},connection.origin);
 });
});
