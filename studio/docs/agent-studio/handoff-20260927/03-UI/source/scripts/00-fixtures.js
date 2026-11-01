
'use strict';
/* All records below are design fixtures, never fetched from a product backend.
   Vendor names are labels from the supplied handoff, not capability assertions.
   No real model IDs, keys, prices, health checks or model-generated reasoning. */
const FIXTURES = {
  apps: [
    {id:'after-sales',name:'售后服务助手',goal:'查询订单与物流状态，按需协调成员处理售后问题。',kind:'自主团队',mode:'自主 ReAct',members:3,version:'v1.2',draft:3,status:'已发布',icon:'network',updated:'2026-09-26 14:20'},
    {id:'document',name:'文档问答助手',goal:'基于授权文档回答问题，并保留可核对的引用来源。',kind:'单 Agent',mode:'自主 ReAct',members:1,version:'v1.0',draft:2,status:'已发布',icon:'file',updated:'2026-09-25 17:40'},
    {id:'review',name:'材料校验流程',goal:'核对材料完整性、必填字段与规则符合情况。',kind:'单 Agent',mode:'固定模板',members:1,version:null,draft:1,status:'草稿',icon:'checkfile',updated:'2026-09-25 10:15'}
  ],
  members: [
    {id:'coordinator',name:'协调 Agent',role:'理解任务，按需委派与汇总',goal:'识别用户目标；仅在有必要时委派订单或物流成员。',model:'DeepSeek · 示例语言模型',prompt:'你是售后服务协调员。\n\n先判断用户是否提供订单号；缺少必要信息时先追问。根据当前问题选择订单或物流成员，不要求所有成员依次执行。\n\n仅允许只读查询。核对工具结果与来源后再给出答复；没有证据时明确说明。',temperature:'0',topP:'',skills:['reason-routing','reply-format'],tools:[],context:'最小必要上下文',memory:'成员私有',maxTurns:'8',timeout:'60',contract:'text + references'},
    {id:'order',name:'订单 Agent',role:'查询当前用户授权的订单',goal:'查询订单状态，并向协调 Agent 返回来源可核对的订单信息。',model:'Qwen · 示例语言模型',prompt:'你是订单查询助手。\n\n仅查询当前用户有权访问的订单。缺少订单号时先询问，不自行猜测。使用已授权的 lookup_order 工具查询订单。\n\n返回订单状态、更新时间与数据来源。遇到工具错误时保留错误信息，不编造结果。',temperature:'0',topP:'',skills:['order-service','reply-format'],tools:['order-api:lookup_order','logistics-api:lookup_status'],context:'显式传入字段',memory:'成员私有',maxTurns:'6',timeout:'30',contract:'order_id, status, updated_at, source'},
    {id:'logistics',name:'物流 Agent',role:'核查物流轨迹与异常',goal:'根据已知运单号核查物流轨迹，区分确认事实与建议。',model:'GLM · 示例语言模型',prompt:'你是物流核查助手。仅使用授权工具查询物流。\n\n没有物流轨迹时说明未提供；轨迹更新时间较早时说明时效边界。不得根据停留时长推断丢件。\n\n仅提供建议，不承诺退款、补发或人工处理结果。',temperature:'0.2',topP:'',skills:['reply-format'],tools:['logistics-api:lookup_status'],context:'显式传入字段',memory:'成员私有',maxTurns:'6',timeout:'30',contract:'tracking_id, events, source'}
  ],
  skills: [
    {id:'order-service',name:'order-service',desc:'订单查询规则与权限边界',version:3,status:'启用',updated:'2026-09-26 11:30',text:'# order-service\n\n## 任务\n根据用户提供的订单号查询授权订单。\n\n## 执行规则\n1. 没有订单号时先询问用户。\n2. 只调用已授权的 lookup_order。\n3. 不编造订单或物流状态。\n4. 返回结构化信息并附来源。\n\n## 输出\n订单号、状态、更新时间、数据来源。'},
    {id:'reason-routing',name:'reason-routing',desc:'按输入和已有证据选择下一步',version:2,status:'启用',updated:'2026-09-25 16:10',text:'# reason-routing\n\n## 任务\n理解本轮目标，选择必要的成员。\n\n## 规则\n缺少订单号先追问；允许直接回答、调用只读工具或委派成员。\n不要强制全员依次执行。'},
    {id:'reply-format',name:'reply-format',desc:'结果、来源与不确定性的统一表达',version:1,status:'启用',updated:'2026-09-24 09:45',text:'# reply-format\n\n## 输出规则\n先给出已核实结果，再列出数据来源。\n区分事实、建议和未提供的信息。\n不展示模型内部思维链。'}
  ],
  connections:[
    {id:'order-api',name:'order-api',transport:'Streamable HTTP',url:'https://example.invalid/order/mcp',version:'v2',status:'启用',health:'未验证',tools:[{name:'lookup_order',desc:'按订单号查询授权订单',readOnly:true,required:'orderId'}]},
    {id:'logistics-api',name:'logistics-api',transport:'Streamable HTTP',url:'https://example.invalid/logistics/mcp',version:'v1',status:'启用',health:'未验证',tools:[{name:'lookup_status',desc:'查询运单轨迹与当前状态',readOnly:true,required:'trackingId'}]}
  ],
  providers:[
    {id:'deepseek',name:'DeepSeek',alias:'DeepSeek · 团队连接',protocol:'OpenAI 兼容',url:'https://example.invalid/deepseek',credential:'team-model-key',models:1,status:'未验证'},
    {id:'qwen',name:'Qwen / 百炼',alias:'Qwen · 团队连接',protocol:'目录适配',url:'https://example.invalid/qwen',credential:'qwen-team-key',models:1,status:'未验证'}
  ],
  publicProviders:['Qwen / 百炼','DeepSeek','GLM','Xiaomi','OpenAI','Google','Anthropic','Kimi','MiniMax','豆包 / 方舟'],
  models:['DeepSeek · 示例语言模型','Qwen · 示例语言模型','GLM · 示例语言模型'],
  memories:[
    {id:'mem-01',scope:'成员私有',member:'订单 Agent',revision:2,body:'订单查询结果必须包含数据来源；缺少订单号时先追问，不进行无依据查询。',injected:false,updated:'2026-09-25 16:30'},
    {id:'mem-02',scope:'当前用户会话',member:'协调 Agent',revision:1,body:'当前会话关注订单 B 的物流停留情况。',injected:true,updated:'2026-09-26 14:10'}
  ],
  testCases:[
    {id:'case-01',name:'按需查询订单',input:'订单 A 到了吗？',required:['order'],forbidden:['logistics'],expected:'只委派订单成员'},
    {id:'case-02',name:'按需核查物流',input:'订单 B 物流停了，帮我看看。',required:['order','logistics'],forbidden:[],expected:'先订单，后物流'},
    {id:'case-03',name:'信息不足先追问',input:'帮我查订单。',required:[],forbidden:['order','logistics'],expected:'追问订单号，不调用查询'}
  ],
  run:{id:'demo-run-08',app:'售后服务助手',version:'v1.2',environment:'测试',status:'示例完成',duration:2.8,input:'订单 B 物流停了，帮我看看。',date:'2026-09-26 14:10',source:'素材包示例',nodes:[
    {id:'root',parent:null,name:'协调 Agent',type:'Agent 调用',depth:0,start:0,duration:2.8,model:null,status:'示例完成',summary:'理解问题，按需委派订单与物流成员。'},
    {id:'m1',parent:'root',name:'识别目标与委派',type:'模型调用',depth:1,start:0,duration:.34,model:'DeepSeek',status:'示例完成',summary:'选择订单成员，查询订单 B。'},
    {id:'order-1',parent:'root',name:'订单 Agent',type:'Agent 调用',depth:1,start:.35,duration:1.03,model:'Qwen',status:'示例完成',summary:'查询订单状态和运单号。'},
    {id:'tool-1',parent:'order-1',name:'lookup_order',type:'工具调用',depth:2,start:.64,duration:.25,model:null,status:'示例完成',summary:'读取订单 B，返回运单号。'},
    {id:'logistics-1',parent:'root',name:'物流 Agent',type:'Agent 调用',depth:1,start:1.38,duration:.98,model:'GLM',status:'示例完成',summary:'核查运单轨迹，不执行写操作。'},
    {id:'tool-2',parent:'logistics-1',name:'lookup_status',type:'工具调用',depth:2,start:1.68,duration:.28,model:null,status:'示例完成',summary:'读取物流轨迹。'},
    {id:'m2',parent:'root',name:'汇总查询结果',type:'模型调用',depth:1,start:2.37,duration:.43,model:'DeepSeek',status:'示例完成',summary:'整合两次查询结果，输出可核对的答复。'}
  ]},
  request:{demo:true,sent:false,invocation_id:'m2',model:'DeepSeek · 示例语言模型',parameters:{temperature:0},messages:[
    {role:'system',content:'你是售后服务协调员。仅使用已获得的查询证据回答。'},
    {role:'user',content:'订单 B 物流停了，帮我看看。'},
    {role:'tool',name:'lookup_order',content:{order_id:'B',status:'运输中',tracking_id:'DEMO-B',source:'订单系统 · 示例'}},
    {role:'tool',name:'lookup_status',content:{tracking_id:'DEMO-B',latest_event:'到达转运中心',source:'物流服务 · 示例'}}
  ]},
  spaces:[{id:'retail',name:'零售服务项目',members:3,scope:'项目授权',role:'空间编辑者',status:'演示'}, {id:'private',name:'内部验证',members:1,scope:'个人私有',role:'空间编辑者',status:'演示'}],
  modelExample:{text:'如何让售后 Agent 根据问题按需调用成员，而不是让所有成员依次执行？',a:'可以把「允许调用的关系」与「本次实际执行路径」分开。\n\n协调 Agent 先理解本轮任务，再选择必要的动作：\n\n1. 用户只问订单是否送达：查询订单成员。\n2. 用户提到物流异常：先查询订单，再按需调用物流成员。\n3. 用户没有提供订单号：先追问，不执行查询。\n\n成员之间的虚线表示允许委派，不代表固定执行顺序。每次运行另行记录实际调用树。',b:'不必让全员依次执行。可以用三条业务路径区分：\n\n• 订单状态问题 → 订单 Agent\n• 物流异常问题 → 订单 Agent → 物流 Agent\n• 缺少订单号 → 协调 Agent 追问\n\n关键是给每个成员定义职责、允许使用的工具，以及完成或返回错误的条件。运行时只展示已采集的动作和结果，不补造模型内部思考过程。'}
};

