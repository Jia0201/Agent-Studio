import { z } from 'zod';
import { promptTemplateUseSchema, type PromptTemplateSnapshot } from './prompts';
export * from './prompts';

export type Json = null | boolean | number | string | Json[] | { [key: string]: Json };
export const operations = ['chat', 'image', 'image-edit', 'tts', 'asr', 'video', 'embedding', 'rerank', 'decision'] as const;
export const operationSchema = z.enum(operations);
export type Operation = z.infer<typeof operationSchema>;
export const protocolSchema = z.enum(['openai', 'anthropic', 'gemini', 'cohere', 'jev', 'mock']);
export type Protocol = z.infer<typeof protocolSchema>;
export const adapterSchema=z.enum(['openai','openai-responses','anthropic','gemini','cohere','jev','mock','dashscope-image','dashscope-video']);
export type Adapter=z.infer<typeof adapterSchema>;
export const idSchema = z.uuid();
export const parametersSchema = z.object({
  system: z.string().max(32000).optional(), temperature: z.number().min(0).max(2).optional(),
  max_tokens: z.number().int().min(1).max(131072).optional(), top_p: z.number().min(0).max(1).optional(), top_k: z.number().int().min(0).max(1000000).optional(),
  size: z.enum(['1024x1024', '1536x1024', '1024x1536', '1280x720', '720x1280']).optional(),
  n: z.number().int().min(1).max(4).optional(), quality: z.enum(['auto','low','medium','high']).optional(),
  voice: z.string().min(1).max(60).optional(), speed: z.number().min(0.25).max(4).optional(),
  response_format: z.enum(['mp3','wav','aac','flac','opus']).optional(), language: z.string().max(12).optional(),
  seconds: z.enum(['4','8','12']).optional(), dimensions: z.number().int().min(1).max(65536).optional(),
  top_n: z.number().int().min(1).max(100).optional(), thinking_mode:z.enum(['enabled','disabled']).optional(), reasoning_effort:z.enum(['minimal','low','medium','high','max']).optional(),
  tools: z.array(z.object({ type: z.literal('function'), function: z.object({ name: z.string().regex(/^[a-zA-Z0-9_]{1,64}$/), description: z.string().max(2000).optional(), parameters: z.record(z.string(), z.unknown()) }) })).max(20).optional(),
}).strict();
export type Parameters = z.infer<typeof parametersSchema>;
export const parameterKeySchema=z.enum(Object.keys(parametersSchema.shape) as [keyof Parameters,...(keyof Parameters)[]]);
export type ParameterKey=z.infer<typeof parameterKeySchema>;
export const parameterDefinitionSchema=z.object({
  key:parameterKeySchema,label:z.string().min(1).max(80),support:z.enum(['supported','unsupported','unverified']),type:z.enum(['string','number','integer','boolean','enum','json']),
  min:z.number().optional(),max:z.number().optional(),exclusiveMin:z.boolean().optional(),exclusiveMax:z.boolean().optional(),step:z.number().positive().optional(),maxLength:z.number().int().positive().optional(),options:z.array(z.string()).optional(),
  platformDefaultMode:z.enum(['provider-default','custom']).default('provider-default'),platformDefaultValue:z.union([z.string(),z.number(),z.boolean(),z.array(z.unknown()),z.record(z.string(),z.unknown())]).optional(),
  // Display only. Omitting the parameter delegates its actual value to the provider.
  providerDefaultValue:z.union([z.number(),z.string()]).optional(),
  providerDefaultsByThinkingMode:z.object({enabled:z.number(),disabled:z.number()}).strict().optional(),
  advanced:z.boolean().default(false),description:z.string().max(500).optional(),disabledReason:z.string().max(200).optional(),definitionVersion:z.number().int().positive(),
  disabledWhen:z.array(z.object({key:z.enum(['thinking_mode','reasoning_effort']),equals:z.string(),reason:z.string().max(200)}).strict()).optional(),
  sourceUrl:z.url().max(1000).optional(),sourceNote:z.string().max(500).optional(),
}).strict().superRefine((value,ctx)=>{if(value.platformDefaultMode==='custom'&&value.platformDefaultValue===undefined)ctx.addIssue({code:'custom',message:'显式平台默认值不能为空',path:['platformDefaultValue']});if(value.min!==undefined&&value.max!==undefined&&value.min>value.max)ctx.addIssue({code:'custom',message:'参数最小值不能大于最大值',path:['min']});});
export type ParameterDefinition=z.infer<typeof parameterDefinitionSchema>;
export const parameterSettingSchema=z.discriminatedUnion('mode',[
  z.object({mode:z.literal('inherit')}).strict(),z.object({mode:z.literal('provider-default')}).strict(),
  z.object({mode:z.literal('custom'),value:z.union([z.string(),z.number(),z.boolean(),z.array(z.unknown()),z.record(z.string(),z.unknown())])}).strict(),
]);
export type ParameterSetting=z.infer<typeof parameterSettingSchema>;
export const parameterSettingsSchema=z.partialRecord(parameterKeySchema,parameterSettingSchema);
export type ParameterSettings=z.infer<typeof parameterSettingsSchema>;
export const capabilitiesSchema = z.object({ operations: z.array(operationSchema).min(1), vision: z.boolean().default(false), parameters: z.array(z.enum(Object.keys(parametersSchema.shape) as [keyof Parameters, ...(keyof Parameters)[]])).default([]), cancel: z.boolean().default(false) });
export type Capabilities = z.infer<typeof capabilitiesSchema>;
export const providerSchema = z.object({ name: z.string().trim().min(1).max(80), protocol: protocolSchema, baseUrl: z.url().max(500) }).strict();
export const credentialSchema = z.object({ providerId: idSchema, alias: z.string().trim().min(1).max(80), secret: z.string().min(4).max(8192) }).strict();
const endpointOperationSchema=z.object({adapter:adapterSchema,parameterDialect:z.enum(['standard','qwen','deepseek','mimo','kimi','anthropic','gemini']).optional(),addressMode:z.enum(['inherit','model-base','full-url']).default('inherit'),baseUrlOverride:z.url().max(1000).optional(),requestUrl:z.url().max(1000).optional(),statusUrlTemplate:z.string().url().max(1000).optional(),cancelUrlTemplate:z.string().url().max(1000).optional(),timeoutMs:z.number().int().min(1000).max(600000).default(120000)}).superRefine((value,ctx)=>{if(value.addressMode==='model-base'&&!value.baseUrlOverride)ctx.addIssue({code:'custom',message:'模型独立基础地址不能为空',path:['baseUrlOverride']});if(value.addressMode==='full-url'&&!value.requestUrl)ctx.addIssue({code:'custom',message:'完整请求 URL 不能为空',path:['requestUrl']});for(const key of ['statusUrlTemplate','cancelUrlTemplate'] as const){const text=value[key];if(text&&((text.match(/\{taskId\}/g)?.length??0)!==1||text.replace('{taskId}','').includes('{')))ctx.addIssue({code:'custom',message:'查单和取消地址只允许一个 {taskId} 占位符',path:[key]});}});
export type EndpointOperation=z.infer<typeof endpointOperationSchema>;
export const deploymentSchema = z.object({ name: z.string().trim().min(1).max(80), providerId: idSchema, credentialId: idSchema, model: z.string().trim().min(1).max(160), contextWindow: z.number().int().min(1).max(2147483647).optional(), capabilities: capabilitiesSchema, parameters: parametersSchema.default({}),endpointConfig:z.partialRecord(operationSchema,endpointOperationSchema).default({}) }).strict();
export type DeploymentInput = z.infer<typeof deploymentSchema>;
export type Message = { role: 'user' | 'assistant' | 'system'; content: string; attachments?: string[] };
export const submitSchema = z.object({
  parameterBase: z.literal('provider-default').optional(),
  idempotencyKey: idSchema, conversationId: idSchema.optional(), experimentId: idSchema.optional(), assetSessionId:idSchema.optional(),
  mode: z.enum(['conversation', 'experiment']).default('conversation'), operation: operationSchema.default('chat'),
  input: z.string().trim().min(1).max(64000), attachments: z.array(idSchema).max(8).default([]),
  documents: z.array(z.string().min(1).max(16000)).min(1).max(100).optional(),
  promptTemplate: promptTemplateUseSchema.optional(),
  variants: z.array(z.object({ deploymentId: idSchema, side: z.enum(['A','B']), parameters: parametersSchema.default({}), parameterSettings:parameterSettingsSchema.optional(), systemPromptTemplate: promptTemplateUseSchema.optional() })).min(1).max(2),
}).superRefine((v,ctx) => { if(new Set(v.variants.map(x=>x.side)).size!==v.variants.length) ctx.addIssue({code:'custom',message:'分支不可重复',path:['variants']}); });
export type Submit = z.infer<typeof submitSchema>;
export const activeStatuses = ['queued','submitting','running','cancel_requested','submitted'] as const;
export type Status = typeof activeStatuses[number] | 'succeeded' | 'failed' | 'cancelled' | 'interrupted' | 'submitting_unknown';
export const isActive = (s: string) => (activeStatuses as readonly string[]).includes(s);
export type Snapshot = {
  promptTemplateId?:string;promptTemplateVersion?:number;promptTemplateVariables?:Record<string,string>;renderedPrompt?:string;systemPromptTemplate?:PromptTemplateSnapshot;
  assetSessionId?:string;
  operation: Operation; deploymentId: string; deploymentVersion: number; providerId: string; credentialId: string;
  protocol: Protocol; baseUrl: string; model: string; capabilities: Capabilities; parameters: Parameters;
  omittedParameters?:ParameterKey[];parameterDefinitionVersion?:number;parameterSettings?:ParameterSettings;
  endpoint?:EndpointOperation&{requestUrl:string;statusUrlTemplate?:string;cancelUrlTemplate?:string};
  messages: Message[]; input: string; attachments: string[]; documents?: string[];
};
export type Usage = {
  inputTokens: string | null; outputTokens: string | null; totalTokens: string | null; cacheTokens: string | null;
  reasoningTokens: string | null; images: string | null; audioSeconds: string | null; videoSeconds: string | null;
  totalSource: 'reported' | 'derived' | 'unknown'; source: string; schemaVersion: number; raw: Json;
  unitSources?:Record<string,string>;
};
export type RunView = { id: string; side: string; status: Status; conversationId: string | null; turnId: string; branchId: string | null; snapshot: Snapshot; attemptId: string; text: string; result: Json; error: string | null; usage: Usage | null; createdAt: string; attempts?: AttemptView[]; artifacts?: ArtifactView[] };
export type AttemptView = { id: string; status: Status; text: string; error: string | null; result: Json; usage: Usage | null; request: Json; providerJobId: string | null; createdAt: string };
export type ArtifactView = { id: string; mime: string; name: string; size: number; sha256: string; status: string; category?: string | null };
export type StudioEvent = { id: number; runId: string; attemptId: string; type: string; data: Json };
export const operationLabels: Record<Operation,string> = { chat:'文本／视觉',image:'文生图','image-edit':'图像编辑',tts:'语音合成',asr:'语音识别',video:'视频',embedding:'Embedding',rerank:'Rerank',decision:'结构化决策' };
export const statusLabels: Record<Status,string> = { queued:'排队中',submitting:'连接中',submitted:'已提交，等待结果',running:'生成中',cancel_requested:'正在停止本地等待',succeeded:'已完成',failed:'失败',cancelled:'已停止',interrupted:'运行中断',submitting_unknown:'提交结果未知，请核对' };
