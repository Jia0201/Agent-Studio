import {isH5Command,type H5Command,type H5Notice,H5_PROTOCOL_VERSION} from '@agent-studio/contracts/h5-control';
export type HostConnection={host:Window;origin:string;nonce:string};
export function trustedCommand(event:Pick<MessageEvent,'source'|'origin'|'data'>,connection:HostConnection):H5Command|null{return event.source===connection.host&&event.origin===connection.origin&&isH5Command(event.data)&&event.data.nonce===connection.nonce?event.data:null;}
type WithoutEnvelope<T>=T extends unknown?Omit<T,'protocolVersion'|'nonce'>:never;
export function notifyHost(connection:HostConnection|undefined,event:WithoutEnvelope<H5Notice>){connection?.host.postMessage({...event,protocolVersion:H5_PROTOCOL_VERSION,nonce:connection.nonce},connection.origin);}
