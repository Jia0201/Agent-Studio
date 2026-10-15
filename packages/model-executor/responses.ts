import { AppError } from '../domain/security';

/** 仅做协议字段转换；支持范围及数值已由当前模型的数据库契约校验。 */
export function responsesParameters(parameters:Record<string,unknown>) {
  const output={...parameters};
  const allowed=new Set(['temperature','top_p','max_tokens','reasoning_effort','tools','parallel_tool_calls']);
  for(const key of Object.keys(output))if(!allowed.has(key))throw new AppError(400,`Responses 未实现参数 ${key}`,'PARAMETER_UNSUPPORTED');
  if(output.max_tokens!==undefined){output.max_output_tokens=output.max_tokens;delete output.max_tokens;}
  if(output.reasoning_effort!==undefined){output.reasoning={effort:output.reasoning_effort};delete output.reasoning_effort;}
  if(Array.isArray(output.tools))output.tools=output.tools.map(tool=>({type:'function',...tool.function}));
  return output;
}
