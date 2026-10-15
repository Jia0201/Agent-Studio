/** 初始化依据，不是前端能力白名单；导入后按数据库绑定的版本校验。 */
export function agentToolsDefinition(provider:string,model:string){
  const reviews:Record<string,{models:string[];url:string}>={
    qwen:{models:['qwen3.8-max','qwen3.7-plus','qwen3.7-flash'],url:'https://help.aliyun.com/zh/model-studio/qwen-function-calling'},
    deepseek:{models:['deepseek-v4-pro'],url:'https://api-docs.deepseek.com/guides/tool_calls/'},
    xiaomi:{models:['mimo-v2.5-pro','mimo-v2.5'],url:'https://mimo.mi.com/docs/en-US/usage-guide/passing-back-reasoning_content'},
    kimi:{models:['kimi-k3','kimi-k2.6'],url:'https://platform.kimi.com/docs/guide/use-kimi-api-to-complete-tool-calls'},
    openai:{models:['gpt-6-astra','gpt-5.6-sol','gpt-5.6-luna'],url:'https://developers.openai.com/api/docs/guides/function-calling'},
    anthropic:{models:['claude-opus-5','claude-sonnet-5','claude-haiku-4-5-20251001'],url:'https://platform.claude.com/docs/en/agents-and-tools/tool-use/overview'},
  };
  const review=reviews[provider],supported=review?.models.includes(model)??false;
  return {key:'tools',label:'Agent 工具调用',type:'json',support:supported?'supported':'unverified',platformDefaultMode:'provider-default',definitionVersion:3,advanced:true,
    ...(supported?{sourceUrl:review.url}:{}),sourceNote:supported?'协议及工具往返已适配；厂商账户权限未实测。':'当前模型或思考内容回传契约尚未完成核实，不开放工具执行。'};
}
