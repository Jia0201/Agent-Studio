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
