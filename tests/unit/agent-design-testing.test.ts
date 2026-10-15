import { describe, expect, it } from 'vitest';
import { readCardField, cardDataPathSchema, resultCardSchema, detachedTemplateDraft } from '../../packages/contracts/agent/design-documents';
import { agentTestSuiteSchema, evaluateAgentCase, startAgentTestBatchSchema } from '../../packages/contracts/agent/testing';
const id='11111111-1111-4111-8111-111111111111';
const testCase={id:'case_1',name:'读取上下文',input:'测试',expectedText:'完成',mustCall:['application_context'],mustNotCall:['send_email']};
describe('新版结果卡和测试集纯合同，不代表数据库或Live执行',()=>{
  it('路径仅读取自有属性，保留0/false/空字符串',()=>{
    const data={result:{count:0,enabled:false,note:'',items:[{title:'标题'}]}};
    expect(readCardField(data,'result.count')).toBe('0');expect(readCardField(data,'result.enabled')).toBe('false');expect(readCardField(data,'result.note')).toBe('');expect(readCardField(data,'result.items.0.title')).toBe('标题');
    expect(readCardField(data,'missing')).toBe('未提供');expect(readCardField(Object.create({secret:'不应读取'}),'secret')).toBe('未提供');
  });
  it.each(['__proto__.polluted','constructor.name','result.prototype.x','result[0]','result()','(()=>1)()'])('拒绝危险映射 %s',path=>{expect(cardDataPathSchema.safeParse(path).success).toBe(false);expect(readCardField({},path)).toBe('未提供');});
  it('预览字符串仅为数据，不执行脚本',()=>{
    const card=resultCardSchema.parse({kind:'result_card',name:'订单',description:'',type:'fields',tone:'neutral',fields:[{label:'状态',path:'status'}],sampleData:{status:'<script>throw 1</script>'}});
    expect(readCardField(card.sampleData,'status')).toBe('<script>throw 1</script>');
    expect(resultCardSchema.safeParse({...card,fields:[{label:'x',path:'x',execute:'eval'}]}).success).toBe(false);
  });
  it('复制模板保留角色与限制，清空私人资源、参数与授权',()=>{
    const draft=detachedTemplateDraft({kind:'application_template',name:'测试',description:'',goal:'验证',category:'general',definition:{kind:'single',templateKey:'single',members:[{key:'agent',name:'助手',role:'助手',systemPrompt:'保持原指令',deploymentId:id,skillVersionIds:[id],mcpConnectionIds:[id],memoryResourceIds:[id],memoryWrite:'append_reply',toolIds:['application_context'],parameterSettings:{temperature:{mode:'custom',value:0}},executionPolicy:{maxTurns:3,timeoutSeconds:60}}]}});
    expect(draft.members[0]).toMatchObject({deploymentId:null,skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:[],memoryWrite:'off',toolIds:[],parameterSettings:{},systemPrompt:'保持原指令',executionPolicy:{maxTurns:3,timeoutSeconds:60}});
  });
  it('必须终态成功并满足实际输出和工具才能通过',()=>{
    expect(evaluateAgentCase(testCase,{status:'running',output:'完成'},['application_context']).status).toBe('running');
    for(const status of ['failed','cancelled','timed_out','unknown'])expect(evaluateAgentCase(testCase,{status,output:'完成'},['application_context']).status).toBe('failed');
    expect(evaluateAgentCase(testCase,{status:'succeeded',output:'已完成'},['application_context'])).toEqual({status:'passed',failures:[]});
    expect(evaluateAgentCase(testCase,{status:'succeeded',output:'其他'},['send_email']).failures).toHaveLength(3);
  });
  it('阻止重复用例、矛盾工具要求及超过批准数量',()=>{
    expect(agentTestSuiteSchema.safeParse({name:'测试',applicationId:id,cases:[testCase,testCase]}).success).toBe(false);
    expect(agentTestSuiteSchema.safeParse({name:'测试',applicationId:id,cases:[{...testCase,mustNotCall:['application_context']}]}).success).toBe(false);
    expect(startAgentTestBatchSchema.safeParse({suiteVersionId:id,candidateVersionId:id,confirmedRunCount:41}).success).toBe(false);
  });
});
