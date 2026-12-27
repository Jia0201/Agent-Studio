import type { DebugData } from '../debugApi';
import type { Event } from '@/entries/java/api';

// Synthetic projected gateway events. Both members share a reply and have independent iteration counters.
export function handoffFixture(): DebugData {
  const events: Event[] = [];
  const input = '订单 A-1024 刚收到，尺码偏小，能换货吗？';
  const text = '订单 **A-1024** 在换货期内。请保持商品和吊牌完好，在订单详情中选择「申请售后 → 换货」。';
  const id = '11111111-1111-4111-8111-111111111111';
  const start = Date.parse('2026-12-20T10:00:00Z');
  let clock = start;
  type Payload = Record<string, unknown>;
  function emit(type: string, payload: Payload = {}, elapsed = 0) {
    const seq = String(events.length + 1);
    events.push({ id: 'e' + seq, seq, type, runId: id, occurredAt: new Date(clock += elapsed).toISOString(),
      payload: { reply_id: 'shared', run_id: id, ...payload } });
  }
  const model = (key: string, meta: Payload, prompt: string, answer: string, selection?: string, calls: unknown[] = []) => {
    const event = {request_id: key, ...meta};
    emit('model.call.started', event);
    emit('model.call.completed', {...event, status: 'succeeded', selection, debugDetails: {
      model: meta.model_role === 'decision' ? 'router' : 'assistant',
      request: JSON.stringify({messages:[{role:'user',content:prompt}]}),
      response: JSON.stringify({text:answer, toolCalls:calls, finishReason:calls.length ? 'tool_calls' : 'stop'}),
    }}, 380);
  };
  emit('run.started');
  model('plan', {purpose:'plan'}, input, '查询签收时间，再核对换货条件。');
  const first = '查询订单 A-1024 的签收时间。', receipt = '订单 A-1024 于昨天签收。';
  const second = '核对换货政策。上一步结果为「' + receipt + '」', policy = '签收后七天内，商品及吊牌完好即可换货。';
  function member(key: string, task: string, result: string, step: number) {
    const instance = 'instance-' + step;
    const route = 'route-' + step;
    model(route, {purpose:'route',model_role:'decision'}, task, key, key);
    const meta = {member_key:key,member_instance_id:instance};
    const agent = {...meta,span_id:instance,route_request_id:route,step,steps:2};
    emit('agent.instance.started', {...agent,debugDetails:{input:task}});
    const child = {...meta,parent_span_id:instance};
    if (step === 1) {
      const args = JSON.stringify({orderId:'A-1024'});
      const call = {id:'tool-1',name:'check_order',argumentsJson:args};
      model('lookup', {...child,iteration:1,model_role:'execution'}, task, '', undefined, [call]);
      const action = {...child, execution_request_id:'lookup'};
      model('approve', {...action,purpose:'action',model_role:'decision'}, '选择 check_order 或重新决策。',
        'call_1_check_order','call_1_check_order');
      const tool = {...action,toolName:call.name,toolCallId:call.id};
      emit('tool.call', {...tool,debugDetails:{input:args}});
      emit('tool.result', {...tool,isError:false,debugDetails:{output:'{"status":"已签收","daysSinceDelivery":1}'}}, 82);
    }
    model('report-' + step, {...child,iteration:step === 1 ? 2 : 1,model_role:'execution'},
      step === 1 ? task + ' 查询结果为已签收 1 天。' : task, result);
    emit('agent.instance.completed', {...agent,status:'succeeded',debugDetails:{output:result}});
  }
  member('orders', first, receipt, 1);
  member('policy', second, policy, 2);
  model('summary', {purpose:'aggregate'}, [input,receipt,policy].join('\n'), text);
  emit('agent.output.completed', {text,output:text});
  return { events, evidence:null, issues:[], run: {
    id, sessionId:'22222222-2222-4222-8222-222222222222', traceId:'a'.repeat(32), applicationVersionId:id,
    status:'succeeded',input,result:{text},errorCode:null,safeMessage:null,lastSequence:String(events.length),
    createdAt:new Date(start).toISOString(), startedAt:new Date(start).toISOString(), endedAt:new Date(clock).toISOString(),
    members:[{key:'orders',name:'订单助手'},{key:'policy',name:'售后助手'}],
  }};
}
