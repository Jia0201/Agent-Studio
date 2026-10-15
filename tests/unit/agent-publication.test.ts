import { describe, expect, it } from 'vitest';
import { randomBytes, randomUUID } from 'node:crypto';
import { agentIconSchema } from '../../packages/contracts/agent/applications';
import { parseAgentBearer, createAgentApiKeySchema } from '../../packages/domain/agent-api-keys';
import { publicAgentDelta, externalAgentPath } from '../../apps/api/agents/external';
import { runtimeLoadEvidenceSchema } from '../../packages/domain/agent-release-repository';

describe('发布与外部调用安全合同',()=>{
  it('图标只接受平台内置标识或私有资产 ID，不接受 URL/HTML',()=>{
    expect(agentIconSchema.parse({kind:'builtin',name:'headset'})).toMatchObject({name:'headset'});
    expect(agentIconSchema.safeParse({kind:'upload',assetId:randomUUID()}).success).toBe(true);
    for(const value of [{kind:'builtin',name:'<script>'},{kind:'upload',url:'javascript:alert(1)'},{kind:'upload',assetId:'https://external.example/icon.svg'}])expect(agentIconSchema.safeParse(value).success).toBe(false);
  });
  it('密钥要求独立随机 secret、有限期限和明确的应用范围',()=>{
    const id=randomUUID(),secret=`ast_${id}_${randomBytes(32).toString('base64url')}`;
    expect(parseAgentBearer(`Bearer ${secret}`)).toEqual({id,secret});
    for(const value of [undefined,'',`Basic ${secret}`,'Bearer weak','Bearer '+secret+' trailing'])expect(()=>parseAgentBearer(value)).toThrow();
    for(const value of [{name:'x',applicationIds:[],expiresInDays:30},{name:'x',applicationIds:[id,id],expiresInDays:30},{name:'x',applicationIds:[id],expiresInDays:366}])expect(createAgentApiKeySchema.safeParse(value).success).toBe(false);
    expect(externalAgentPath.test(`/agent/chat_stream/${id}/${id}`)).toBe(true);
    expect(externalAgentPath.test('/api/agent-api-keys')).toBe(false);
  });
  it('流式输出只投影文本，不回传模型请求、系统提示词和工具原始载荷',()=>{
    expect(publicAgentDelta({eventType:'agent.output.delta',payload:{frameworkEvent:{delta:'你好',secret:'do-not-forward'},request:{authorization:'secret'}}})).toEqual({delta:'你好'});
    for(const type of ['model.request','tool.operation.completed','context.snapshot.created'])expect(publicAgentDelta({eventType:type,payload:{delta:'secret'}})).toBeNull();
  });
  it('加载证据明确不是模型调用或外部工具验证',()=>{
    const evidence={applicationVersionId:randomUUID(),contentHash:'a'.repeat(64),runtimeDigest:`sha256:${'b'.repeat(64)}`,framework:'agentscope',frameworkVersion:'2.0.8',constructedMembers:1,modelCallPerformed:false,resourceConnectionsTested:false};
    expect(runtimeLoadEvidenceSchema.safeParse(evidence).success).toBe(true);
    expect(runtimeLoadEvidenceSchema.safeParse({...evidence,modelCallPerformed:true}).success).toBe(false);
  });
});
