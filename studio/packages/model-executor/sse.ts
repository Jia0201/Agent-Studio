export type ByteStream={getReader():{read():Promise<{done:boolean;value?:Uint8Array}>;cancel():Promise<void>}};
export async function* parseSSE(body:ByteStream){
  const reader=body.getReader(),decoder=new TextDecoder('utf-8',{fatal:true});let buffer='';
  try{
    while(true){const {done,value}=await reader.read();buffer+=done?decoder.decode():decoder.decode(value,{stream:true});buffer=buffer.replace(/\r\n/g,'\n');
      let boundary:number;while((boundary=buffer.indexOf('\n\n'))>=0){if(boundary>2*1024*1024)throw new Error('SSE 事件超出大小限制');const block=buffer.slice(0,boundary);buffer=buffer.slice(boundary+2);let event='message',id='',data='';for(const line of block.split('\n')){if(line.startsWith('data:'))data+=line.slice(5).replace(/^ /,'')+'\n';if(line.startsWith('event:'))event=line.slice(6).trim();if(line.startsWith('id:'))id=line.slice(3).trim();}if(data)yield {event,id,data:data.slice(0,-1)};}
      if(buffer.length>2*1024*1024)throw new Error('SSE 事件超出大小限制');if(done)break;
    }
  }finally{await reader.cancel().catch(()=>{});}
}
