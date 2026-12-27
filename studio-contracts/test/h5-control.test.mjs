import test from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
test('H5 command contract rejects injected credentials, invalid IDs and malformed envelopes',()=>{
 const script=`import {isH5Command} from ${JSON.stringify(new URL('../typescript/h5-control.ts',import.meta.url).href)};
 const good={type:'agent-studio.h5.new-session',protocolVersion:1,nonce:'nonce-1234567890123456',requestId:'req-1'};
 const select={...good,type:'agent-studio.h5.select-session'};
 const variants=[good,{...select,sessionId:'exec_0123456789abcdef0123456789abcdef'},{...select,sessionId:'exec_123'},{...good,type:'agent-studio.h5.select-session',sessionId:'00000000-0000-0000-0000-000000000001'},{...good,token:'secret'},{...good,protocolVersion:2},{...good,nonce:''},{...good,type:'agent-studio.h5.select-session',sessionId:'../private'},null];console.log(JSON.stringify(variants.map(isH5Command)));`;
 const result=spawnSync(process.execPath,['--experimental-strip-types','--input-type=module','-e',script],{encoding:'utf8',timeout:10000});
 assert.equal(result.status,0,result.stderr);assert.deepEqual(JSON.parse(result.stdout),[true,true,false,true,false,false,false,false,false]);
});
