import test from 'node:test';import assert from 'node:assert/strict';
import {mergeEvents,runEvents,traceNodes,timestamp,executionTimestamp} from './evidence.ts';
test('reconnect duplicates are merged by lossless sequence',()=>{const old={id:'a',seq:'9007199254740993',type:'agent.message'};assert.deepEqual(mergeEvents([old],[old,{id:'b',seq:'9007199254740994'}]).map(e=>e.id),['a','b']);});
test('a Debug run never includes the following run',()=>{const events=[{id:'1',seq:'1',type:'session.run_started',payload:{run_id:'a'}},{id:'2',seq:'2',type:'agent.message'},{id:'3',seq:'3',type:'session.run_started',payload:{run_id:'b'}}];assert.equal(runEvents(events,'a').length,2);assert.equal(runEvents(events,'missing').length,0);});
test('tools pair by call ID; uncorrelated model events do not invent duration or parent',()=>{
 const nodes=traceNodes([{id:'1',seq:'1',type:'span.model_request_start',createdAt:100},{id:'2',seq:'2',type:'agent.tool_use',occurred_at:110,payload:{toolCallId:'t',name:'lookup'}},{id:'3',seq:'3',type:'span.model_request_end',createdAt:120},{id:'4',seq:'4',type:'agent.tool_result',occurred_at:140,payload:{toolCallId:'t'}}]);
 assert.equal(nodes[0].end,undefined);assert.equal(nodes[1].start,undefined);assert.equal(nodes[1].end,140);assert.equal(nodes[1].parentId,undefined);assert.equal(timestamp(),undefined);
});
test('model spans pair by actual reply ID across interleaved calls; missing IDs stay unknown',()=>{
 const nodes=traceNodes([{id:'1',seq:'1',type:'span.model_request_start',occurred_at:10,payload:{reply_id:'a',request:{messages:[]}}},{id:'2',seq:'2',type:'span.model_request_start',occurred_at:20,payload:{reply_id:'b'}},{id:'3',seq:'3',type:'span.model_request_end',occurred_at:30,payload:{reply_id:'b'}},{id:'4',seq:'4',type:'span.model_request_end',occurred_at:50,payload:{reply_id:'a',response:{blocks:[]}}}]);
 assert.equal(nodes[0].id,'a');assert.equal(nodes[0].end,50);assert.equal(nodes[1].end,30);assert.equal(nodes[0].events.length,2);assert.equal(nodes[0].parentId,undefined);
});

test('isolated model requests within one reply pair by request ID across streamed events',()=>{
 const payload={run_id:'run',officialSessionId:'session',reply_id:'same-reply',capture:{call:'not_captured'}};
 const nodes=traceNodes([
  {id:'a',seq:'1',eventType:'model.call.started',occurred_at:10,payload:{...payload,request_id:'first'}},
  {id:'b',seq:'2',eventType:'model.call.started',occurred_at:20,payload:{...payload,request_id:'second'}},
  {id:'delta',seq:'3',eventType:'agent.output.delta'},
  {id:'c',seq:'4',eventType:'model.call.completed',occurred_at:30,payload:{...payload,request_id:'first'}},
  {id:'d',seq:'5',eventType:'model.call.completed',occurred_at:50,payload:{...payload,request_id:'second'}},
 ]);
 assert.deepEqual(nodes.map(n=>n.events.map(e=>e.id)),[['a','c'],['b','d']]);
 assert.deepEqual(nodes.map(n=>n.end),[30,50]);
 assert.ok(nodes.every(n=>!n.callId&&!n.parentId));
});

test('request pairing respects run, session and explicit spans, leaving ambiguous evidence separate',()=>{
 const payload={officialSessionId:'session',frameworkEvent:{request_id:'req'}};
 const start={id:'s',seq:'1',type:'span.model_request_start',runId:'run',payload};
 const end={...start,id:'e',seq:'3',type:'span.model_request_end'};
 assert.equal(traceNodes([start,end]).length,1);
 assert.equal(traceNodes([start,{...end,runId:'other'}]).length,2);
 assert.equal(traceNodes([start,{...end,payload:{...payload,officialSessionId:'other'}}]).length,2);
 assert.equal(traceNodes([start,{...end,payload:{}}]).length,2);
 assert.equal(traceNodes([{...start,spanId:'x'},{...end,spanId:'y'}]).length,2);
 assert.equal(traceNodes([start,{...start,id:'s2',seq:'2'},end]).length,3);
});

test('recorded timestamps and arguments-ready are never execution starts',()=>{
 assert.equal(executionTimestamp({id:'record',seq:'1',createdAt:1000}),undefined);
 assert.equal(executionTimestamp({id:'record',seq:'1',occurredAt:'2026-11-01T00:00:00Z',payload:{capture:{timing:'recorded_only'}}}),undefined);
 const nodes=traceNodes([{id:'tool',seq:'1',type:'tool.operation.arguments_ready',occurredAt:'2026-11-01T00:00:00Z',payload:{callId:'actual-call',capture:{timing:'captured',executionStart:'not_captured'}}},{id:'result',seq:'2',type:'tool.operation.succeeded',occurredAt:'2026-11-01T00:00:02Z',payload:{callId:'actual-call',capture:{timing:'captured'}}}]);
 assert.equal(nodes.length,1);assert.equal(nodes[0].start,undefined);assert.equal(nodes[0].end,Date.parse('2026-11-01T00:00:02Z'));
});
test('actual timestamps take precedence over persistence timestamps',()=>{
 const nodes=traceNodes([{id:'a',seq:'1',type:'model.call.started',spanId:'call',createdAt:5000,occurredAt:'2026-11-01T00:00:00Z',payload:{capture:{timing:'captured'}}},{id:'b',seq:'2',type:'model.call.completed',spanId:'call',createdAt:99000,occurredAt:'2026-11-01T00:00:02Z',payload:{capture:{timing:'captured'}}}]);
 assert.equal(nodes[0].end!-nodes[0].start!,2000);
});
test('requesting cancellation or a child idle event does not close the root timeline',()=>{
 const nodes=traceNodes([{id:'run',seq:'1',type:'session.run_started',occurred_at:0,payload:{run_id:'run'}},{id:'cancel',seq:'2',type:'session.interrupted',occurred_at:100,payload:{status:'interrupt_requested'}},{id:'child',seq:'3',type:'session.status_idle',occurred_at:200,payload:{member_instance_id:'child'}}]);
 assert.equal(nodes[0].end,undefined);
});

test('a run or a generic model message ID is not invented as a call ID',()=>{
 const nodes=traceNodes([{id:'run',seq:'1',type:'session.run_started',payload:{run_id:'run'}},{id:'a',seq:'2',type:'span.model_request_start',occurred_at:0,payload:{id:'message-id'}},{id:'b',seq:'3',type:'span.model_request_end',occurred_at:100,payload:{id:'message-id'}}]);
 assert.equal(nodes[0].callId,undefined);assert.equal(nodes[1].callId,undefined);assert.equal(nodes[1].end,undefined);
});
