import { parameterDefinitionSchema,parametersSchema,type DeploymentInput,type Json,type Operation,type ParameterDefinition,type ParameterKey,type ParameterSetting,type ParameterSettings,type Parameters } from '../contracts/index';
import { AppError } from './security';

type ResolveResult={parameters:Parameters;omittedParameters:ParameterKey[];settings:ParameterSettings;definitionVersion:number};

function validateValue(definition:ParameterDefinition,value:unknown){
  if(definition.support==='unverified')throw new AppError(400,`${definition.label} 的支持情况尚未核实`,'PARAMETER_UNVERIFIED');
  if(definition.support==='unsupported')throw new AppError(400,`${definition.label} 不受当前模型或模式支持`,'PARAMETER_UNSUPPORTED');
  if(definition.disabledReason)throw new AppError(400,definition.disabledReason,'PARAMETER_DISABLED');
  if(definition.type==='number'||definition.type==='integer'){
    if(typeof value!=='number'||!Number.isFinite(value))throw new AppError(400,`${definition.label} 必须是数值`,'PARAMETER_TYPE');
    if(definition.type==='integer'&&!Number.isInteger(value))throw new AppError(400,`${definition.label} 必须是整数`,'PARAMETER_TYPE');
    if(definition.min!==undefined&&(definition.exclusiveMin?value<=definition.min:value<definition.min))throw new AppError(400,`${definition.label} ${definition.exclusiveMin?'必须大于':'不能低于最小值'} ${definition.min}`,'PARAMETER_RANGE');
    if(definition.max!==undefined&&(definition.exclusiveMax?value>=definition.max:value>definition.max))throw new AppError(400,`${definition.label} ${definition.exclusiveMax?'必须小于':'不能超过最大值'} ${definition.max}`,'PARAMETER_RANGE');
    if(definition.step!==undefined){const origin=definition.min??0,steps=(value-origin)/definition.step;if(Math.abs(steps-Math.round(steps))>1e-8)throw new AppError(400,`${definition.label} 必须按步长 ${definition.step} 调整`,'PARAMETER_STEP');}
  }
  if(definition.type==='string'){
    if(typeof value!=='string')throw new AppError(400,`${definition.label} 必须是文本`,'PARAMETER_TYPE');
    if(definition.maxLength!==undefined&&value.length>definition.maxLength)throw new AppError(400,`${definition.label} 超出长度限制`,'PARAMETER_RANGE');
  }
  if(definition.type==='boolean'&&typeof value!=='boolean')throw new AppError(400,`${definition.label} 必须是布尔值`,'PARAMETER_TYPE');
  if(definition.type==='enum'&&(typeof value!=='string'||!definition.options?.includes(value)))throw new AppError(400,`${definition.label} 不是允许的选项`,'PARAMETER_RANGE');
}

function nextSetting(current:ParameterSetting,layer:ParameterSettings,key:ParameterKey){const value=layer[key];return !value||value.mode==='inherit'?current:value;}

export function resolveParameterSettings(definitions:ParameterDefinition[],personal:ParameterSettings={},session:ParameterSettings={}):ResolveResult{
  const parameters:Record<string,unknown>={},omittedParameters:ParameterKey[]=[],settings:ParameterSettings={};
  const known=new Set(definitions.map(item=>item.key));
  for(const key of [...Object.keys(personal),...Object.keys(session)] as ParameterKey[])if(!known.has(key))throw new AppError(400,`当前模型没有参数定义：${key}`,'PARAMETER_UNSUPPORTED');
  for(const definition of definitions){
    let setting:ParameterSetting=definition.platformDefaultMode==='custom'?{mode:'custom',value:definition.platformDefaultValue!}:{mode:'provider-default'};
    setting=nextSetting(setting,personal,definition.key);setting=nextSetting(setting,session,definition.key);settings[definition.key]=setting;
  }
  for(const definition of definitions){
    const setting=settings[definition.key]!;
    if(setting.mode==='provider-default'){omittedParameters.push(definition.key);continue;}
    if(setting.mode==='custom'){
      const blocked=definition.disabledWhen?.find(condition=>{const dependency=settings[condition.key];return dependency?.mode==='custom'&&dependency.value===condition.equals;});
      if(blocked)throw new AppError(400,blocked.reason,'PARAMETER_DISABLED');
      validateValue(definition,setting.value);
      if(definition.key==='system'&&setting.value===''){omittedParameters.push(definition.key);continue;}
      parameters[definition.key]=setting.value;
    }
  }
  return {parameters:parametersSchema.parse(parameters),omittedParameters,settings,definitionVersion:Math.max(0,...definitions.map(item=>item.definitionVersion))};
}

export function customSettings(parameters:Parameters):ParameterSettings{return Object.fromEntries(Object.entries(parameters).map(([key,value])=>[key,{mode:'custom',value}])) as ParameterSettings;}

const metadata:Record<ParameterKey,Omit<ParameterDefinition,'key'|'support'|'platformDefaultMode'|'platformDefaultValue'|'definitionVersion'>>={
  system:{label:'系统提示词',type:'string',maxLength:32000,advanced:false,description:'作为本次对话的系统级指令。'},
  temperature:{label:'温度',type:'number',min:0,max:2,step:.1,advanced:false,description:'控制输出随机性，越低通常越稳定。'},
  top_p:{label:'Top-p（核采样）',type:'number',min:0,max:1,step:.05,advanced:false,description:'控制累计概率候选范围。'},
  top_k:{label:'Top-k',type:'integer',min:0,max:1000000,step:1,advanced:true,description:'限制每步采样的候选 Token 数量。'},
  max_tokens:{label:'最大输出 Token',type:'integer',min:1,max:131072,step:1,advanced:true},size:{label:'输出尺寸',type:'enum',options:['1024x1024','1536x1024','1024x1536','1280x720','720x1280'],advanced:false},
  n:{label:'图片张数',type:'integer',min:1,max:4,step:1,advanced:false},quality:{label:'图像质量',type:'enum',options:['auto','low','medium','high'],advanced:false},
  voice:{label:'音色',type:'string',maxLength:60,advanced:false},speed:{label:'语速',type:'number',min:.25,max:4,step:.25,advanced:false},response_format:{label:'音频格式',type:'enum',options:['mp3','wav','aac','flac','opus'],advanced:false},
  language:{label:'识别语言',type:'string',maxLength:12,advanced:false},seconds:{label:'视频时长（秒）',type:'enum',options:['4','8','12'],advanced:false},dimensions:{label:'向量维度',type:'integer',min:1,max:65536,step:1,advanced:false},top_n:{label:'返回条数',type:'integer',min:1,max:100,step:1,advanced:false},tools:{label:'函数定义',type:'json',advanced:true},thinking_mode:{label:'思考模式',type:'enum',options:['enabled','disabled'],advanced:true},reasoning_effort:{label:'思考强度',type:'enum',options:['minimal','low','medium','high','max'],advanced:true},
};

export function legacyParameterDefinitions(config:DeploymentInput,operation:Operation):ParameterDefinition[]{
  if(!config.capabilities.operations.includes(operation))return [];
  const byOperation:Record<Operation,ParameterKey[]>={chat:['system','temperature','top_p','top_k','max_tokens','thinking_mode','reasoning_effort','tools'],image:['size','n','quality'],'image-edit':['size','n','quality'],tts:['voice','speed','response_format'],asr:['language'],video:['seconds','size'],embedding:['dimensions'],rerank:['top_n']};
  return config.capabilities.parameters.filter(key=>byOperation[operation].includes(key)).map(key=>parameterDefinitionSchema.parse({key,support:'supported',platformDefaultMode:config.parameters[key]===undefined?'provider-default':'custom',...(config.parameters[key]===undefined?{}:{platformDefaultValue:config.parameters[key] as Json}),definitionVersion:1,...metadata[key]}));
}

export function publicParameterDefinitions(contract:Record<string,unknown>|null|undefined,operation:Operation):ParameterDefinition[]{
  const raw=contract?.[operation];if(!raw||typeof raw!=='object'||Array.isArray(raw))return [];
  const definitions=(raw as {definitions?:unknown}).definitions;if(!Array.isArray(definitions))return [];
  return definitions.map(value=>parameterDefinitionSchema.parse(value));
}
