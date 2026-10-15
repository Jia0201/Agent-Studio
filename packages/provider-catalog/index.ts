/** Public metadata only. Never store credentials or infer account entitlement here. */
import { agentToolsDefinition } from './agent-tools';
export type CatalogOperation = 'chat' | 'image' | 'image-edit' | 'video';
export type CatalogProtocol = 'openai' | 'anthropic' | 'gemini' | 'openai-responses' | 'native';
export type CatalogAdapter = 'openai' | 'anthropic' | 'gemini' | 'dashscope-image' | 'dashscope-video' | 'openai-responses' | 'unsupported';
export interface CatalogConnectionField {
  id: 'apiKey' | 'workspaceId';
  label: string;
  kind: 'secret' | 'text';
  required: boolean;
  maxLength: number;
  pattern?: string;
  placeholder?: string;
}
export interface CatalogRoute {
  id: string;
  protocol: CatalogProtocol;
  operations: CatalogOperation[];
  /** Full HTTP URL, not an SDK base_url. Placeholders are NOT executable. */
  requestUrl: string;
  method: 'POST';
  auth: 'bearer' | 'x-api-key' | 'api-key' | 'x-goog-api-key';
  mode: 'sync' | 'stream' | 'async';
  /** Controlled runtime implementation. Metadata never supplies executable code. */
  adapter: CatalogAdapter;
  wireFormat: string;
  runtimeStatus: 'implemented-unverified' | 'needs-adapter';
  statusUrlTemplate?: string;
  resultUrlTemplate?: string;
  headers?: Record<string, string>;
  sources: string[];
  notes: string[];
}
export interface CatalogModel {
  id: string;
  displayName: string;
  routeIds: string[];
  recommended: boolean;
  lifecycle: 'recommended' | 'standard' | 'preview' | 'deprecated';
  parameterContracts: Partial<Record<CatalogOperation, Record<string, unknown>>>;
  sources: string[];
}
export interface CatalogProvider {
  id: string;
  name: string;
  region: 'cn' | 'global';
  defaultRouteId: string;
  inputs: Array<'apiKey' | 'workspaceId'>;
  connectionFields?: CatalogConnectionField[];
  connectionProfiles?: Array<{id:string;name:string;requiredInputs:Array<'apiKey'|'workspaceId'>;notes:string}>;
  routes: CatalogRoute[];
  models: CatalogModel[];
  excludedModels?: Array<{id: string; reason: string; source: string}>;
  notes: string[];
}

const docs = {
  qwenChat: 'https://help.aliyun.com/zh/model-studio/text-generation-model',
  qwenMessages: 'https://help.aliyun.com/zh/model-studio/anthropic-api-messages',
  qwenImage: 'https://help.aliyun.com/zh/model-studio/qwen-image-generation-and-editing-api-reference',
  wan: 'https://help.aliyun.com/zh/model-studio/text-to-video-api-reference',
  deepseek: 'https://api-docs.deepseek.com/guides/function_calling',
  deepseekMessages: 'https://api-docs.deepseek.com/guides/anthropic_api/',
  glm: 'https://docs.bigmodel.cn/cn/guide/develop/http/introduction',
  glmModels: 'https://docs.bigmodel.cn/cn/guide/capabilities/thinking',
  glmImage: 'https://docs.bigmodel.cn/api-reference/模型-api/图像生成',
  glmVideo: 'https://docs.bigmodel.cn/api-reference/模型-api/视频生成异步',
  glmTask: 'https://docs.bigmodel.cn/api-reference/模型-api/查询异步结果',
  mimo: 'https://mimo.mi.com/docs/en-US/quick-start/faq/api-integration',
  mimoMessages: 'https://mimo.mi.com/docs/zh-CN/api/chat/anthropic-api',
  mimoReasoning: 'https://platform.xiaomimimo.com/docs/en-US/usage-guide/passing-back-reasoning_content',
  openai: 'https://developers.openai.com/api/docs/models',
  openaiImage: 'https://developers.openai.com/api/docs/models/gpt-image-2.5-sunburst',
  openaiVideo: 'https://developers.openai.com/api/reference/typescript/resources/videos/methods/create',
  google: 'https://ai.google.dev/gemini-api/docs/openai',
  googleModels: 'https://ai.google.dev/gemini-api/docs/models',
  googleImage: 'https://ai.google.dev/gemini-api/docs/image-generation',
  googleVideo: 'https://ai.google.dev/gemini-api/docs/veo',
  anthropic: 'https://platform.claude.com/docs/en/api/overview',
  anthropicModels: 'https://platform.claude.com/docs/en/models/overview',
  kimi: 'https://platform.kimi.com/docs/api/overview',
  kimiMessages: 'https://platform.kimi.com/docs/api/messages',
  kimiModels: 'https://platform.kimi.com/docs/models',
  minimax: 'https://platform.minimax.cn/docs/guides/text-generation',
  minimaxImage: 'https://platform.minimaxi.com/docs/guides/image-generation',
  minimaxVideo: 'https://platform.minimaxi.com/docs/guides/video-generation',
  minimaxTask: 'https://platform.minimaxi.com/docs/api-reference/video-generation-query',
  ark: 'https://raw.githubusercontent.com/volcengine/OpenViking/main/docs/en/guides/02-volcengine-purchase-guide.md',
  arkImage: 'https://raw.githubusercontent.com/volcengine/volcengine-python-sdk/master/volcenginesdkarkruntime/resources/images/images.py',
  arkVideo: 'https://raw.githubusercontent.com/volcengine/volcengine-python-sdk/master/volcenginesdkarkruntime/resources/content_generation/tasks.py',
};
const cnQwen = 'https://{workspaceId}.cn-beijing.maas.aliyuncs.com';
const arkBase = 'https://ark.cn-beijing.volces.com/api/v3';
type ParameterSupport='supported'|'unsupported'|'unverified';
type ParameterContract={definitions:Array<Record<string,unknown>>};
const parameter=(key:string,label:string,type:'string'|'number'|'integer'|'enum',support:ParameterSupport,extra:Record<string,unknown>={})=>({key,label,type,support,platformDefaultMode:'provider-default',advanced:key==='top_k'||key==='max_tokens',definitionVersion:2,sourceNote:support==='unverified'?'当前模型、操作和接口组合仍需核实，运行时不会发送。':support==='unsupported'?'官方资料明确不支持或不生效。':'已按当前官方资料建立受控契约。',...extra});
const chatParameters=(options:{sourceUrl:string;temperature?:ParameterSupport;temperatureMax?:number;temperatureExclusiveMax?:boolean;topP?:ParameterSupport;topPMin?:number;topPExclusiveMin?:boolean;topK?:ParameterSupport;maxTokens?:ParameterSupport;maxOutput?:number;thinking?:ParameterSupport;reasoningEffort?:ParameterSupport;reasoningEffortOptions?:string[];samplingDisabledWhenThinking?:boolean}):ParameterContract=>({definitions:[
  parameter('system','系统提示词','string','supported',{maxLength:32000,description:'由对应协议适配器转换为系统消息或系统字段。'}),
  parameter('temperature','温度','number',options.temperature??'supported',{min:0,max:options.temperatureMax??2,exclusiveMax:options.temperatureExclusiveMax??false,step:.1,description:'控制输出随机性；建议不要与 Top-p 同时大幅调整。',...(options.samplingDisabledWhenThinking?{disabledWhen:[{key:'thinking_mode',equals:'enabled',reason:'当前思考模式不支持调整温度'}]}:{})}),
  parameter('top_p','Top-p（核采样）','number',options.topP??'supported',{min:options.topPMin??0,max:1,exclusiveMin:options.topPExclusiveMin??false,step:.05,description:'控制累计概率候选范围；建议不要与温度同时大幅调整。',...(options.samplingDisabledWhenThinking?{disabledWhen:[{key:'thinking_mode',equals:'enabled',reason:'当前思考模式不支持调整 Top-p'}]}:{})}),
  parameter('top_k','Top-k','integer',options.topK??'unverified',{min:0,max:1000000,step:1,description:options.topK==='unsupported'?'当前模型或接口明确不接受 Top-k。':'限制每步采样的候选 Token 数量。'}),
  parameter('max_tokens','最大输出 Token','integer',options.maxTokens??'supported',{min:1,max:options.maxOutput??131072,step:1,description:'限制本次回复的最大输出长度；模型可能提前停止。'}),
  parameter('thinking_mode','思考模式','enum',options.thinking??'unverified',{options:['enabled','disabled'],description:'控制支持该能力的模型是否启用思考模式。'}),
  parameter('reasoning_effort','思考强度','enum',options.reasoningEffort??'unverified',{options:options.reasoningEffortOptions??['minimal','low','medium','high','max'],description:'控制支持该能力的模型投入的推理强度。'}),
].map(definition=>({...definition,sourceUrl:options.sourceUrl}))});
const imageParameters=(verified:boolean,sourceUrl:string):ParameterContract=>({definitions:[
  parameter('size','输出尺寸','enum',verified?'supported':'unverified',{options:['1024x1024','1536x1024','1024x1536','1280x720','720x1280'],advanced:false,sourceUrl}),
  parameter('n','图片张数','integer',verified?'supported':'unverified',{min:1,max:4,step:1,advanced:false,sourceUrl}),
  parameter('quality','图像质量','enum',verified?'supported':'unverified',{options:['auto','low','medium','high'],advanced:false,sourceUrl}),
]});
const videoParameters=(sourceUrl:string):ParameterContract=>({definitions:[
  parameter('seconds','视频时长（秒）','enum','unverified',{options:['4','8','12'],advanced:false,description:'各模型使用 duration、时长枚举或固定时长，当前统一字段尚未完成逐协议转换。',sourceUrl}),
  parameter('size','输出尺寸','enum','unverified',{options:['1280x720','720x1280'],advanced:false,description:'视频模型可能分别使用 resolution 与 ratio，不能直接套用图片尺寸。',sourceUrl}),
]});

function contracts(providerId:string,modelId:string,operations:readonly CatalogOperation[]):CatalogModel['parameterContracts']{
  if(operations.includes('image')||operations.includes('image-edit')){const verified=providerId==='openai',sourceUrl=({qwen:docs.qwenImage,glm:docs.glmImage,openai:docs.openaiImage,google:docs.googleImage,minimax:docs.minimaxImage,doubao:docs.arkImage} as Record<string,string>)[providerId];return Object.fromEntries(operations.filter(operation=>operation==='image'||operation==='image-edit').map(operation=>[operation,imageParameters(verified,sourceUrl)])) as CatalogModel['parameterContracts'];}
  if(operations.includes('video'))return {video:videoParameters(({qwen:docs.wan,glm:docs.glmVideo,google:docs.googleVideo,minimax:docs.minimaxVideo,doubao:docs.arkVideo} as Record<string,string>)[providerId])};
  const byProvider:Record<string,Parameters< typeof chatParameters>[0]>={
    qwen:{sourceUrl:docs.qwenChat,temperature:'supported',temperatureMax:2,temperatureExclusiveMax:true,topP:'supported',topPMin:0,topPExclusiveMin:true,topK:'supported',maxTokens:'supported',thinking:'supported'},
    deepseek:{sourceUrl:'https://api-docs.deepseek.com/api/create-chat-completion/',temperature:'supported',topP:'supported',topK:'unsupported',maxTokens:'supported',thinking:'supported',reasoningEffort:'supported',samplingDisabledWhenThinking:true},
    glm:{sourceUrl:docs.glmModels,temperature:'supported',topP:'supported',topK:'unverified',maxTokens:'supported',thinking:'unverified'},
    xiaomi:{sourceUrl:docs.mimoReasoning,temperature:'supported',temperatureMax:1.5,topP:'supported',topPMin:.01,topK:'unverified',maxTokens:'supported',thinking:'supported',samplingDisabledWhenThinking:true},
    openai:{sourceUrl:docs.openai,temperature:'unsupported',topP:'unsupported',topK:'unsupported',maxTokens:'supported',thinking:'unsupported',reasoningEffort:'supported'},
    google:{sourceUrl:docs.googleModels,temperature:'supported',temperatureMax:2,topP:'supported',topK:'unverified',maxTokens:'supported',reasoningEffort:'unverified'},
    anthropic:modelId==='claude-haiku-4-5-20251001'?{sourceUrl:docs.anthropicModels,temperature:'supported',temperatureMax:1,topP:'supported',topK:'supported',maxTokens:'supported',maxOutput:64000,thinking:'unverified'}:{sourceUrl:docs.anthropicModels,temperature:'unsupported',topP:'unsupported',topK:'unsupported',maxTokens:'supported',maxOutput:128000,thinking:'unverified'},
    kimi:modelId==='kimi-k3'?{sourceUrl:'https://platform.kimi.com/docs/api/models-overview',temperature:'unsupported',topP:'unsupported',topK:'unverified',maxTokens:'supported',thinking:'unsupported',reasoningEffort:'supported',reasoningEffortOptions:['low','high','max']}:modelId==='kimi-k2.6'?{sourceUrl:'https://platform.kimi.com/docs/api/models-overview',temperature:'unsupported',topP:'unsupported',topK:'unverified',maxTokens:'supported',thinking:'supported',reasoningEffort:'unsupported'}:{sourceUrl:'https://platform.kimi.com/docs/api/models-overview',temperature:'unsupported',topP:'unsupported',topK:'unverified',maxTokens:'supported',thinking:'unsupported',reasoningEffort:'unsupported'},
    minimax:{sourceUrl:docs.minimax,temperature:'supported',temperatureMax:1,topP:'supported',topPMin:0,topPExclusiveMin:true,topK:'unverified',maxTokens:'supported',thinking:'unverified'},
    doubao:{sourceUrl:docs.ark,temperature:'unverified',topP:'unverified',topK:'unverified',maxTokens:'unverified',thinking:'unverified'},
  };
  const chat=chatParameters(byProvider[providerId]??{sourceUrl:'https://example.invalid',temperature:'unverified',topP:'unverified',topK:'unverified',maxTokens:'unverified'});
  chat.definitions.push(agentToolsDefinition(providerId,modelId));
  return {chat};
}

function route(id: string, protocol: CatalogProtocol, requestUrl: string, sources: string[],
  extra: Partial<Omit<CatalogRoute, 'id' | 'protocol' | 'requestUrl' | 'sources'>> = {}): CatalogRoute {
  return {id, protocol, requestUrl, sources, method: 'POST', operations: ['chat'],
    auth: 'bearer', mode: 'stream', wireFormat: 'openai-chat-completions',
    adapter: protocol==='openai'?'openai':protocol==='anthropic'?'anthropic':protocol==='gemini'?'gemini':'unsupported',
    runtimeStatus: protocol==='openai'||protocol==='anthropic'?'implemented-unverified':'needs-adapter', notes: [], ...extra};
}
function models(ids: string[], routeIds: string[], sources: string[], recommended = true): CatalogModel[] {
  return ids.map(id => ({id, displayName:id, routeIds: [...routeIds], sources: [...sources], recommended,
    lifecycle:recommended?'recommended':'preview', parameterContracts:{}}));
}

const providers: CatalogProvider[] = [
  {
    id: 'qwen', name: 'Qwen · 百炼', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey', 'workspaceId'],
    routes: [
      route('chat', 'openai', `${cnQwen}/compatible-mode/v1/chat/completions`, [docs.qwenChat]),
      route('messages', 'anthropic', `${cnQwen}/apps/anthropic/v1/messages`, [docs.qwenMessages],
        {auth: 'x-api-key', wireFormat: 'anthropic-messages'}),
      route('image-compatible', 'openai', `${cnQwen}/compatible-mode/v1/images/generations`, [docs.qwenImage],
        {operations: ['image', 'image-edit'], mode: 'sync', wireFormat: 'qwen-image-json', runtimeStatus: 'needs-adapter',
          notes: ['编辑也使用 images/generations 和 JSON image 字段，不使用 OpenAI multipart edits。']}),
      route('image-sync', 'native', `${cnQwen}/api/v1/services/aigc/multimodal-generation/generation`, [docs.qwenImage],
        {operations: ['image', 'image-edit'], mode: 'sync', wireFormat: 'dashscope-multimodal-generation', runtimeStatus: 'needs-adapter'}),
      route('image-async', 'native', `${cnQwen}/api/v1/services/aigc/image-generation/generation`, [docs.qwenImage],
        {operations: ['image', 'image-edit'], mode: 'async', wireFormat: 'dashscope-image-task', adapter:'dashscope-image', runtimeStatus: 'implemented-unverified',
          statusUrlTemplate: `${cnQwen}/api/v1/tasks/{taskId}`, headers: {'X-DashScope-Async': 'enable'}}),
      route('video', 'native', `${cnQwen}/api/v1/services/aigc/video-generation/video-synthesis`, [docs.wan],
        {operations: ['video'], mode: 'async', wireFormat: 'dashscope-wan-task', adapter:'dashscope-video', runtimeStatus: 'implemented-unverified',
          statusUrlTemplate: `${cnQwen}/api/v1/tasks/{taskId}`, headers: {'X-DashScope-Async': 'enable'},
          notes: ['Wan 2.7 使用 resolution、ratio、duration；结果为 output.video_url，不可套用旧版 size。']}),
    ],
    models: [
      ...models(['qwen3.8-max'], ['chat', 'messages'], [docs.qwenMessages, docs.qwenChat]),
      ...models(['qwen3.7-plus', 'qwen3.7-flash'], ['chat'], [docs.qwenChat]),
      ...models(['qwen-image-3.0-pro', 'qwen-image-3.0'], ['image-compatible', 'image-sync', 'image-async'], [docs.qwenImage]),
      ...models(['wan2.7-t2v'], ['video'], [docs.wan]),
    ],
    notes: ['默认北京业务空间域名。旧 dashscope 域名配置保留，不自动重写。', '只收录阿里自有 Qwen / Wan；不将百炼上架的其他厂商模型归为 Qwen。'],
  },
  {
    id: 'deepseek', name: 'DeepSeek', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', 'https://api.deepseek.com/chat/completions', [docs.deepseek]),
      route('messages', 'anthropic', 'https://api.deepseek.com/anthropic/v1/messages', [docs.deepseekMessages],
        {auth: 'x-api-key', wireFormat: 'anthropic-messages'})],
    models: models(['deepseek-v4-pro', 'deepseek-v4-flash'], ['chat', 'messages'], [docs.deepseek, docs.deepseekMessages]),
    notes: ['视觉实验模型不在默认清单；不从文字模型名称推断视觉或图像生成能力。'],
  },
  {
    id: 'glm', name: 'GLM · 智谱', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', 'https://open.bigmodel.cn/api/paas/v4/chat/completions', [docs.glm]),
      route('image', 'native', 'https://open.bigmodel.cn/api/paas/v4/images/generations', [docs.glmImage],
        {operations: ['image'], mode: 'sync', wireFormat: 'glm-image-json', runtimeStatus: 'needs-adapter'}),
      route('video', 'native', 'https://open.bigmodel.cn/api/paas/v4/videos/generations', [docs.glmVideo, docs.glmTask],
        {operations: ['video'], mode: 'async', wireFormat: 'glm-video-task', runtimeStatus: 'needs-adapter',
          statusUrlTemplate: 'https://open.bigmodel.cn/api/paas/v4/async-result/{taskId}'})],
    models: [...models(['glm-5.2'], ['chat'], [docs.glmModels]),
      ...models(['glm-image', 'cogview-4-250304'], ['image'], [docs.glmImage]),
      ...models(['cogvideox-3'], ['video'], [docs.glmVideo])],
    notes: ['本次查到的 Anthropic 接入说明属于 Coding Plan，按本期范围不预置。', 'Vidu 等第三方模型不列入自有模型清单。'],
  },
  {
    id: 'xiaomi', name: 'Xiaomi · MiMo', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', 'https://api.xiaomimimo.com/v1/chat/completions', [docs.mimo, docs.mimoReasoning]),
      route('messages', 'anthropic', 'https://api.xiaomimimo.com/anthropic/v1/messages', [docs.mimoMessages],
        {auth: 'api-key', wireFormat: 'anthropic-messages', runtimeStatus: 'needs-adapter',
          notes: ['原生执行器的 x-api-key 不等于此接口文档中的 api-key；不得仅切换 URL。']})],
    models: models(['mimo-v2.5-pro', 'mimo-v2.5'], ['chat', 'messages'], [docs.mimoReasoning, docs.mimoMessages]),
    notes: ['思考模式的采样参数有限制；工具轮次需要按文档回传 reasoning_content。'],
  },
  {
    id: 'openai', name: 'OpenAI', region: 'global', defaultRouteId: 'responses', inputs: ['apiKey'],
    routes: [route('responses', 'openai-responses', 'https://api.openai.com/v1/responses', [docs.openai],
      {wireFormat: 'openai-responses', adapter:'openai-responses', runtimeStatus: 'implemented-unverified'}),
      route('chat', 'openai', 'https://api.openai.com/v1/chat/completions', [docs.openai],
        {notes: ['仅用于已确认支持 Chat Completions 的模型；不可将 Responses 模型自动绑定此路径。']}),
      route('image', 'openai', 'https://api.openai.com/v1/images/generations', [docs.openaiImage],
        {operations: ['image'], mode: 'sync', wireFormat: 'openai-image-json'}),
      route('image-edit', 'openai', 'https://api.openai.com/v1/images/edits', [docs.openaiImage],
        {operations: ['image-edit'], mode: 'sync', wireFormat: 'openai-image-multipart'})],
    models: [...models(['gpt-6-astra', 'gpt-5.6-sol', 'gpt-5.6-luna'], ['responses'], [docs.openai]),
      ...models(['gpt-image-2.5-sunburst'], ['image', 'image-edit'], [docs.openaiImage])],
    excludedModels: ['sora-2', 'sora-2-pro'].map(id => ({id, source: docs.openaiVideo,
      reason: '官方 API 文档标记弃用，计划于 2026-09-24 关闭，不加入新建默认模型。'})),
    notes: ['此项为全球官方 API，不代表中国大陆站点或境内可用性承诺。', '已核实 Sora 视频 API 的弃用公告，暂不预置视频模型。'],
  },
  {
    id: 'google', name: 'Google · Gemini', region: 'global', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', 'https://generativelanguage.googleapis.com/v1beta/openai/chat/completions', [docs.google]),
      route('image', 'gemini', 'https://generativelanguage.googleapis.com/v1beta/models/{modelId}:generateContent', [docs.googleImage],
        {operations: ['image', 'image-edit'], auth: 'x-goog-api-key', mode: 'sync', wireFormat: 'gemini-generate-content', runtimeStatus: 'needs-adapter'}),
      route('video', 'gemini', 'https://generativelanguage.googleapis.com/v1beta/models/{modelId}:predictLongRunning', [docs.googleVideo],
        {operations: ['video'], auth: 'x-goog-api-key', mode: 'async', wireFormat: 'google-long-running-operation', runtimeStatus: 'needs-adapter',
          statusUrlTemplate: 'https://generativelanguage.googleapis.com/v1beta/{operationName}',
          notes: ['operationName 是服务返回的资源路径，不是普通 taskId；必须限制目标域名和路径，不能直接抓取任意 URL。']})],
    models: [...models(['gemini-3.8-flash', 'gemini-3.5-flash-lite'], ['chat'], [docs.googleModels, docs.google]),
      ...models(['gemini-3.1-flash-image', 'gemini-3-pro-image'], ['image'], [docs.googleModels, docs.googleImage]),
      ...models(['veo-3.1-generate-preview'], ['video'], [docs.googleVideo], false)],
    notes: ['全球 Gemini Developer API，不是 Vertex AI，也不是中国大陆站点。', '预览模型不默认推荐；未核实 Anthropic 兼容入口。'],
  },
  {
    id: 'anthropic', name: 'Anthropic · Claude', region: 'global', defaultRouteId: 'messages', inputs: ['apiKey'],
    routes: [route('messages', 'anthropic', 'https://api.anthropic.com/v1/messages', [docs.anthropic],
      {auth: 'x-api-key', wireFormat: 'anthropic-messages', headers: {'anthropic-version': '2023-06-01'}})],
    models: models(['claude-opus-5', 'claude-sonnet-5', 'claude-haiku-4-5-20251001'], ['messages'], [docs.anthropicModels]),
    notes: ['不虚构官方 OpenAI 兼容入口。图片理解不等于图片生成。', '全球官方 API；各模型的采样/思考参数须分别校验，不应统一填入 temperature/top_p。'],
  },
  {
    id: 'kimi', name: 'Kimi · 月之暗面', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', 'https://api.moonshot.cn/v1/chat/completions', [docs.kimi]),
      route('messages', 'anthropic', 'https://api.moonshot.cn/anthropic/v1/messages', [docs.kimiMessages],
        {wireFormat: 'anthropic-messages', runtimeStatus: 'needs-adapter', notes: ['文档使用 Bearer 鉴权，不继承 x-api-key。']})],
    models: models(['kimi-k3', 'kimi-k2.7-code', 'kimi-k2.6'], ['chat'], [docs.kimiModels]),
    notes: ['备选 Messages 路由的模型适用范围需逐模型验证。', '不将已下线的 kimi-k2.5 / moonshot-v1 加入默认清单。'],
  },
  {
    id: 'minimax', name: 'MiniMax', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', 'https://api.minimax.cn/v1/chat/completions', [docs.minimax]),
      route('messages', 'anthropic', 'https://api.minimax.cn/anthropic/v1/messages', [docs.minimax],
        {wireFormat: 'anthropic-messages', runtimeStatus: 'needs-adapter'}),
      route('image', 'native', 'https://api.minimaxi.com/v1/image_generation', [docs.minimaxImage],
        {operations: ['image', 'image-edit'], mode: 'sync', wireFormat: 'minimax-image-json', runtimeStatus: 'needs-adapter',
          notes: ['编辑输入使用 subject_reference；业务错误需检查 base_resp，不只检查 HTTP 状态。']}),
      route('video', 'native', 'https://api.minimaxi.com/v1/video_generation', [docs.minimaxVideo, docs.minimaxTask],
        {operations: ['video'], mode: 'async', wireFormat: 'minimax-video-task', runtimeStatus: 'needs-adapter',
          statusUrlTemplate: 'https://api.minimaxi.com/v1/query/video_generation?task_id={taskId}',
          resultUrlTemplate: 'https://api.minimaxi.com/v1/files/retrieve?file_id={fileId}',
          notes: ['任务完成返回 file_id，仍需获取文件 URL；不是一次轮询就直接得到视频。']})],
    models: [...models(['MiniMax-M3', 'MiniMax-M2.7'], ['chat', 'messages'], [docs.minimax]),
      ...models(['image-01'], ['image'], [docs.minimaxImage]),
      ...models(['MiniMax-Hailuo-2.3'], ['video'], [docs.minimaxVideo])],
    notes: ['文本与媒体官方文档目前出现 minimax.cn / minimaxi.com 两种域名，分别记录，不自动统一替换；上线前需账户实测。'],
  },
  {
    id: 'doubao', name: '豆包 · 火山方舟', region: 'cn', defaultRouteId: 'chat', inputs: ['apiKey'],
    routes: [route('chat', 'openai', `${arkBase}/chat/completions`, [docs.ark]),
      route('image', 'native', `${arkBase}/images/generations`, [docs.arkImage],
        {operations: ['image', 'image-edit'], mode: 'sync', wireFormat: 'ark-image-json', runtimeStatus: 'needs-adapter',
          notes: ['编辑仍使用 JSON images/generations；不可改成 multipart images/edits。']}),
      route('video', 'native', `${arkBase}/contents/generations/tasks`, [docs.arkVideo],
        {operations: ['video'], mode: 'async', wireFormat: 'ark-content-task', runtimeStatus: 'needs-adapter',
          statusUrlTemplate: `${arkBase}/contents/generations/tasks/{taskId}`})],
    models: models(['doubao-seed-2-0-lite-260428'], ['chat'], [docs.ark]),
    notes: ['官方 SDK 示例中的 Seedream/Seedance 使用账户 Endpoint ID 占位符；未核实的固定模型 ID 不作为可运行预置。',
      '需要账户已开通相应模型；自定义模型可填写控制台提供的模型 ID / Endpoint ID。',
      '未将 Coding Plan 专属兼容入口混入标准方舟接入。'],
  },
];

export const publicProviderCatalog = {
  schemaVersion: 2,
  revision: '2026-09-27.1',
  reviewedAt: '2026-09-13',
  verification: 'official-docs-only',
  liveTested: false,
  regionPreference: 'cn',
  tokenPlan: 'user-managed',
  customProviderProtocols: ['openai', 'anthropic'],
  activationPolicy: 'locally-valid-implemented-models-are-enabled-unverified',
  providers: providers.map(provider=>({...provider,models:provider.models.map(model=>({...model,parameterContracts:contracts(provider.id,model.id,[...new Set(model.routeIds.flatMap(id=>provider.routes.find(route=>route.id===id)?.operations??[]))])})),connectionFields:provider.inputs.map(id=>id==='apiKey'
    ?{id,label:'API Key',kind:'secret' as const,required:true,maxLength:8192,placeholder:'保存后不再回显明文'}
    :{id,label:'百炼业务空间 ID',kind:'text' as const,required:true,maxLength:100,pattern:'^[a-zA-Z0-9_-]+$',placeholder:'不要填写 AI Studio 工作空间 ID'}),connectionProfiles:provider.id==='qwen'?
      [{id:'public-cn',name:'中国内地公共地址',requiredInputs:['apiKey'],notes:'使用 dashscope.aliyuncs.com；不改写已有旧连接。'},{id:'business-cn',name:'北京业务空间专属地址',requiredInputs:['apiKey','workspaceId'],notes:'使用百炼业务空间 ID 生成专属域名。'}]:
      [{id:'default',name:provider.region==='cn'?'中国内地官方地址':'全球官方地址',requiredInputs:['apiKey'],notes:'使用公共目录记录的官方默认地址。'}]})),
} as const;

/** Return isolated public metadata, never a mutable singleton or executable deployment. */
export function getPublicProviderCatalog() {
  return structuredClone(publicProviderCatalog);
}

export type ProviderImportPlanItem={catalogModelId:string;displayName:string;operations:CatalogOperation[];routes:Partial<Record<CatalogOperation,CatalogRoute>>};
export type ProviderImportSkip={catalogModelId:string;reason:'not-recommended'|'adapter-not-implemented'|'missing-operation-route'};

/** Pure plan builder used by preview and import. It never contacts an upstream service. */
export function planCatalogImport(providerId:string){
  const provider=getPublicProviderCatalog().providers.find(value=>value.id===providerId);
  if(!provider)return null;
  const selected:ProviderImportPlanItem[]=[],skipped:ProviderImportSkip[]=[];
  for(const model of provider.models){
    if(!model.recommended){skipped.push({catalogModelId:model.id,reason:'not-recommended'});continue;}
    const available=model.routeIds.map(id=>provider.routes.find(route=>route.id===id)).filter((value):value is CatalogRoute=>Boolean(value));
    const executable=available.filter(route=>route.runtimeStatus==='implemented-unverified'&&route.adapter!=='unsupported');
    if(!executable.length){skipped.push({catalogModelId:model.id,reason:'adapter-not-implemented'});continue;}
    const routes:Partial<Record<CatalogOperation,CatalogRoute>>={};
    for(const route of executable)for(const operation of route.operations)routes[operation]??=route;
    const operations=Object.keys(routes) as CatalogOperation[];
    if(!operations.length){skipped.push({catalogModelId:model.id,reason:'missing-operation-route'});continue;}
    selected.push({catalogModelId:model.id,displayName:model.displayName,operations,routes});
  }
  return {provider,selected,skipped};
}
