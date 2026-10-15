import {afterEach,describe,expect,it,vi} from 'vitest';
import {AgentEngine} from '../../apps/worker/agent-engine';
import {DrizzleAgentExecutionRepository} from '../../packages/domain/agent-execution-repository';
import type {Database} from '../../packages/database';
import type {Env} from '../../packages/domain/env';
import type {AgentRunStart} from '../../packages/contracts/agent';

afterEach(()=>{vi.restoreAllMocks();vi.unstubAllGlobals();});
describe('Agent dispatch refusal versus unknown',()=>{
  it.each([true,false])('explicit build rejection is failed only when bound to this execution (%s)',async matching=>{
    const start={runId:'run-id',leaseEpoch:1,runtimeExecutionKey:'run-id:1'} as AgentRunStart;
    vi.spyOn(DrizzleAgentExecutionRepository.prototype,'claim').mockResolvedValue(start);
    const unknown=vi.spyOn(DrizzleAgentExecutionRepository.prototype,'markDispatchUnknown').mockResolvedValue();
    const rejected=vi.spyOn(DrizzleAgentExecutionRepository.prototype,'markDispatchRejected').mockResolvedValue();
    const fetcher=vi.fn().mockResolvedValueOnce(new Response(null,{status:204})).mockResolvedValueOnce(Response.json({detail:{code:'RUNTIME_IMAGE_MISMATCH',accepted:false,runId:matching?'run-id':'other-run',runtimeExecutionKey:start.runtimeExecutionKey}},{status:409}));
    vi.stubGlobal('fetch',fetcher);
    await new AgentEngine({} as Database,{AGENT_RUNTIME_URL:'http://127.0.0.1:1',AGENT_CONTROL_PLANE_KEY:'test-only-control-key-with-32-characters'} as Env).process(start.runId);
    expect(fetcher).toHaveBeenCalledTimes(2);
    expect(rejected).toHaveBeenCalledTimes(matching?1:0);
    expect(unknown).toHaveBeenCalledTimes(matching?0:1);
  });
  it.each([409,503])('unclassified HTTP %s remains unknown and is never automatically resent',async status=>{
    const start={runId:'run-id',leaseEpoch:1,runtimeExecutionKey:'run-id:1'} as AgentRunStart;
    vi.spyOn(DrizzleAgentExecutionRepository.prototype,'claim').mockResolvedValue(start);
    const unknown=vi.spyOn(DrizzleAgentExecutionRepository.prototype,'markDispatchUnknown').mockResolvedValue();
    const rejected=vi.spyOn(DrizzleAgentExecutionRepository.prototype,'markDispatchRejected').mockResolvedValue();
    const fetcher=vi.fn().mockResolvedValueOnce(new Response(null,{status:204})).mockResolvedValueOnce(Response.json({detail:'private upstream text must not be logged'},{status}));
    vi.stubGlobal('fetch',fetcher);
    await new AgentEngine({} as Database,{AGENT_RUNTIME_URL:'http://127.0.0.1:1',AGENT_CONTROL_PLANE_KEY:'test-only-control-key-with-32-characters'} as Env).process(start.runId);
    expect(unknown).toHaveBeenCalledTimes(1);expect(rejected).not.toHaveBeenCalled();expect(fetcher).toHaveBeenCalledTimes(2);
  });
});
