import { describe,expect,it } from 'vitest';
import { legacyParameterDefinitions,resolveParameterSettings } from '../../packages/domain/parameter-settings';
import { parametersSchema,type DeploymentInput,type ParameterDefinition } from '../../packages/contracts/index';

const definitions:ParameterDefinition[]=[
  {key:'system',label:'系统提示词',support:'supported',type:'string',platformDefaultMode:'provider-default',advanced:false,definitionVersion:3,maxLength:32000},
  {key:'temperature',label:'温度',support:'supported',type:'number',min:0,max:2,step:.1,platformDefaultMode:'custom',platformDefaultValue:.7,advanced:false,definitionVersion:3},
  {key:'top_p',label:'Top-p（核采样）',support:'supported',type:'number',min:0,max:1,step:.05,platformDefaultMode:'provider-default',advanced:false,definitionVersion:3},
  {key:'top_k',label:'Top-k',support:'supported',type:'integer',min:0,max:100,step:1,platformDefaultMode:'provider-default',advanced:true,definitionVersion:3},
  {key:'max_tokens',label:'最大输出 Token',support:'unverified',type:'integer',min:1,max:4096,step:1,platformDefaultMode:'provider-default',advanced:true,definitionVersion:3},
];

describe('个人模型参数解析',()=>{
  it('区分继承、厂商默认和自定义，并保留合法的 0',()=>{
    const result=resolveParameterSettings(definitions,
      {temperature:{mode:'custom',value:1.1},top_p:{mode:'custom',value:.8}},
      {temperature:{mode:'provider-default'},top_p:{mode:'inherit'},top_k:{mode:'custom',value:0}});
    expect(result.parameters).toEqual({top_p:.8,top_k:0});
    expect(result.omittedParameters).toContain('temperature');
    expect(result.settings.temperature).toEqual({mode:'provider-default'});
  });

  it('不允许使用待核实参数、越界值或非整数 top-k',()=>{
    expect(()=>resolveParameterSettings(definitions,{}, {max_tokens:{mode:'custom',value:10}})).toThrow('尚未核实');
    expect(()=>resolveParameterSettings(definitions,{}, {temperature:{mode:'custom',value:2.1}})).toThrow('最大值');
    expect(()=>resolveParameterSettings(definitions,{}, {temperature:{mode:'custom',value:.15}})).toThrow('步长');
    expect(()=>resolveParameterSettings(definitions,{}, {top_k:{mode:'custom',value:1.5}})).toThrow('整数');
  });
  it('媒体操作不会因为共享组件而出现文字生成参数',()=>{
    const config={name:'测试',providerId:'10000000-0000-4000-8000-000000000001',credentialId:'10000000-0000-4000-8000-000000000002',model:'mock',capabilities:{operations:['chat','image'],vision:true,cancel:false,parameters:Object.keys(parametersSchema.shape)},parameters:{},endpointConfig:{}} as DeploymentInput;
    expect(legacyParameterDefinitions(config,'chat').map(item=>item.key)).toContain('top_k');
    expect(legacyParameterDefinitions(config,'image').map(item=>item.key)).toEqual(['size','n','quality']);
  });
  it('执行开区间和思考模式的条件限制',()=>{
    const conditional:ParameterDefinition[]=[
      {key:'thinking_mode',label:'思考模式',support:'supported',type:'enum',options:['enabled','disabled'],platformDefaultMode:'provider-default',advanced:true,definitionVersion:4},
      {key:'temperature',label:'温度',support:'supported',type:'number',min:0,max:2,exclusiveMax:true,step:.1,platformDefaultMode:'provider-default',advanced:false,definitionVersion:4,disabledWhen:[{key:'thinking_mode',equals:'enabled',reason:'思考模式不支持温度'}]},
    ];
    expect(()=>resolveParameterSettings(conditional,{}, {temperature:{mode:'custom',value:2}})).toThrow('必须小于');
    expect(()=>resolveParameterSettings(conditional,{}, {thinking_mode:{mode:'custom',value:'enabled'},temperature:{mode:'custom',value:.5}})).toThrow('思考模式不支持温度');
    expect(resolveParameterSettings(conditional,{}, {thinking_mode:{mode:'custom',value:'disabled'},temperature:{mode:'custom',value:0}}).parameters.temperature).toBe(0);
  });
});
