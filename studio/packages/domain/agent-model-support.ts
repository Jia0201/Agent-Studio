import { resolveEndpoint } from '../model-executor';
import type { DeploymentInput } from '../contracts';

/** 仅执行器适配事实；不把模型实验的能力直接等同为 AgentScope 能力。 */
export function agentModelSupport(provider: {protocol:string;baseUrl:string}, config: DeploymentInput, mockEnabled: boolean) {
  if (!config.capabilities.operations.includes('chat')) return { available:false, reason:'此配置不支持语言操作' };
  try {
    const endpoint=resolveEndpoint(provider,config,'chat');
    if (!['openai','openai-responses','anthropic','mock'].includes(endpoint.adapter)) return { available:false, reason:'AgentScope 尚未接通此协议；模型实验不受影响' };
    if (endpoint.adapter==='mock'&&!mockEnabled) return { available:false, reason:'当前环境未启用受控测试模型' };
    const url=new URL(endpoint.requestUrl);
    if(url.username||url.password||url.search||url.hash) return { available:false,reason:'成员模型地址不能包含凭据、查询参数或片段' };
    return { available:true, reason:null };
  } catch { return { available:false, reason:'接口配置无效，需先修正模型配置' }; }
}
