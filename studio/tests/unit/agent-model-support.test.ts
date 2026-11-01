import { describe, expect, it } from 'vitest';
import { deploymentSchema } from '../../packages/contracts';
import { agentModelSupport } from '../../packages/domain/agent-model-support';
const id='11111111-1111-4111-8111-111111111111';
const config=()=>deploymentSchema.parse({name:'适配校验',providerId:id,credentialId:id,model:'configured-model',capabilities:{operations:['chat'],parameters:['system','temperature']},parameters:{}});
describe('Agent 与模型实验适配范围分开',()=>{
  it('已实现兼容路径可以使用，未验证不被错误禁用',()=>{
    expect(agentModelSupport({protocol:'openai',baseUrl:'https://api.example.com/v1'},config(),false)).toEqual({available:true,reason:null});
    expect(agentModelSupport({protocol:'anthropic',baseUrl:'https://api.example.com/v1'},config(),false)).toEqual({available:true,reason:null});
    const responses=config();responses.endpointConfig={chat:{adapter:'openai-responses',addressMode:'full-url',requestUrl:'https://api.example.com/responses',timeoutMs:30000}};
    expect(agentModelSupport({protocol:'openai',baseUrl:'https://api.example.com/v1'},responses,false).available).toBe(true);
  });
  it('不把模型实验已支持协议当成 AgentScope 适配成功',()=>{
    for(const protocol of ['gemini','dashscope-video'])expect(agentModelSupport({protocol,baseUrl:'https://api.example.com'},config(),false).available).toBe(false);
    const media=config();media.capabilities.operations=['image'];expect(agentModelSupport({protocol:'openai',baseUrl:'https://api.example.com'},media,false).available).toBe(false);
  });
  it('禁用的Mock与URL内秘密不会成为可选成员',()=>{
    expect(agentModelSupport({protocol:'mock',baseUrl:'http://127.0.0.1:4319/v1'},config(),false).available).toBe(false);
    expect(agentModelSupport({protocol:'mock',baseUrl:'http://127.0.0.1:4319/v1'},config(),true).available).toBe(true);
    for(const baseUrl of ['https://user:password@example.com/v1','https://api.example.com/v1?api_key=not-a-secret','https://api.example.com/v1#fragment'])expect(agentModelSupport({protocol:'openai',baseUrl},config(),false).available).toBe(false);
  });
  it('完整URL按明确适配器解析，不按厂商名称猜测',()=>{
    const model=config();model.endpointConfig={chat:{adapter:'openai',addressMode:'full-url',requestUrl:'https://api.example.com/specific/entry',timeoutMs:30000}};
    expect(agentModelSupport({protocol:'anthropic',baseUrl:'https://different.example.com'},model,false).available).toBe(true);
  });
});
