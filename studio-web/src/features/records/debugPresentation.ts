import type {AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
export function runTiming(run:AgentRunView){
 const startedAt=run.capture?.startedAt==='not_captured'?undefined:run.startedAt,endedAt=run.capture?.endedAt==='not_captured'?undefined:run.endedAt;
 const start=startedAt?Date.parse(startedAt):NaN,end=endedAt?Date.parse(endedAt):NaN;
 const elapsed=Number.isFinite(start)&&Number.isFinite(end)&&end>=start?end-start:undefined;
 const captured=run.capture?.startedAt!=='not_captured'&&run.capture?.endedAt!=='not_captured'&&run.durationMs!=null&&Number.isFinite(run.durationMs)&&run.durationMs>=0?run.durationMs:undefined;
 return {startedAt,endedAt,durationMs:captured??elapsed};
}
