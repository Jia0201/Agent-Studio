type BrowserCrypto = {
  randomUUID?: () => string;
  getRandomValues?: Crypto['getRandomValues'];
};

/**
 * HTTP IP 页面没有 crypto.randomUUID。getRandomValues 在该场景仍通常可用；
 * 最后一级回退只生成非安全用途的请求幂等标识，不用于会话、密码或密钥。
 */
export function clientUuid(source:BrowserCrypto|null|undefined=globalThis.crypto):string {
  if(typeof source?.randomUUID==='function')return source.randomUUID();
  const bytes=new Uint8Array(16);
  if(typeof source?.getRandomValues==='function')source.getRandomValues(bytes);
  else {
    let seed=Date.now();
    for(let index=0;index<bytes.length;index++){seed=(seed*1664525+1013904223)>>>0;bytes[index]=(seed^(Math.random()*256))&255;}
  }
  bytes[6]=(bytes[6]&0x0f)|0x40;
  bytes[8]=(bytes[8]&0x3f)|0x80;
  const hex=[...bytes].map(value=>value.toString(16).padStart(2,'0')).join('');
  return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
}
