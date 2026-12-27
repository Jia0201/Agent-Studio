import { api, ApiError, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import type { SessionAttachment } from '@agent-studio/contracts/legacy/agent/sandbox';

export const kinds = {
  http: { label: 'HTTP', file: '', hint: '调用已部署的 API', source: '' },
  java: { label: 'Java', file: 'Main.java', hint: '使用 Java 21 运行', source:
    'class Main {\n    public static Object main(com.fasterxml.jackson.databind.JsonNode input) {\n        return java.util.Map.of("message", "你好，" + input.path("name").asText());\n    }\n}' },
  python: { label: 'Python', file: 'main.py', hint: '编写 Python 函数', source:
    'def main(input):\n    return {"message": "你好，" + input["name"]}' },
  node: { label: 'Node.js', file: 'main.cjs', hint: '运行 JavaScript 函数', source:
    "function main(input) {\n  return { message: '你好，' + input.name };\n}" },
};
export type Kind = keyof typeof kinds;
export const kindKeys = Object.keys(kinds) as Kind[];
export const statuses = {draft:'草稿', published:'已发布', modified:'有未发布修改'};
export type Config = {
  name:string; kind:Kind; functionName:string; description:string; inputSchema:Record<string,unknown>;
  source?:string; method?:'GET'|'POST'|'PUT'|'DELETE'; url?:string;
  contentType?:'application/json'|'multipart/form-data'|'application/x-www-form-urlencoded';
  fileField?:string;
};
export type Summary = Pick<Config,'name'|'kind'|'functionName'|'description'> & {
  id:string; revision:string; createdAt:string; updatedAt:string; status:keyof typeof statuses;
  publishedVersionId:string|null; publishedRevision:string|null;
};
export type Detail = Summary & {configuration:Config};
export type Page = {items:Summary[];total:number;page:number;pageSize:number};
export type Receipt = {result:unknown;durationMs:number};
const root = '/studio/tools';
const at = (id:string) => root + '/' + encodeURIComponent(id);
function write(method:string, body:unknown, key:string, revision?:string) {
  return {method,body:JSON.stringify(body),headers:{'Idempotency-Key':key,...(revision ? {'If-Match':revision} : {})}};
}
export const list = (search:string, kind:string, status:string, page:number, size:number, signal:AbortSignal) =>
  api<Page>(root+'?'+new URLSearchParams({search,kind,status,page:String(page),pageSize:String(size)}),{signal});
export const get = (id:string, signal:AbortSignal) => api<Detail>(at(id),{signal});
export const save = (config:Config, previous?:Detail, key=clientUuid()) =>
  api<Detail>(previous ? at(previous.id) : root, write(previous ? 'PATCH':'POST',config,key,previous?.revision));
export const deleteTool = (item:Summary, key:string) =>
  api<{ok:true}>(at(item.id),write('DELETE',undefined,key,item.revision));
export const publish = (detail:Detail,key=clientUuid()) =>
  api<Detail>(at(detail.id)+'/publish', write('POST',{expectedRevision:detail.revision},key));
export const test = (detail:Detail,args:object,key=clientUuid(),files?:SessionAttachment[]) =>
  api<Receipt>(at(detail.id)+'/test',write('POST',{expectedRevision:detail.revision,arguments:args,
    ...(files?.length ? {files} : {})},key));

const messages:Record<string,string> = {
  INVALID_TOOL_FUNCTION_NAME:'函数名格式不正确或与内置工具重名，请换一个名称。',
  INVALID_TOOL_CONFIGURATION:'请检查工具名称、描述和执行配置。',
  INVALID_TOOL_SCHEMA:'入参定义不符合要求。请提供对象类型的 JSON Schema。',
  INVALID_TOOL_ARGUMENTS:'测试参数与入参定义不匹配，请检查字段类型和必填项。',
  INVALID_TOOL_SOURCE:'未识别到 main 入口，请参考示例检查代码。',
  TOOL_SOURCE_TOO_LARGE:'源码不能超过 16 KiB。', TOOL_INPUT_TOO_LARGE:'入参不能超过 16 KiB。',
  TOOL_RESULT_TOO_LARGE:'结果超过上限，请减少返回的数据量。',
  TOOL_SANDBOX_UNAVAILABLE:'当前环境未启用该语言的沙箱，请联系管理员检查执行策略。',
  TOOL_SANDBOX_BUSY:'沙箱繁忙，请稍后再试。', TOOL_BUSY:'工具执行队列已满，请稍后再试。',
  TOOL_CODE_FAILED:'代码执行失败，请检查 main 入口、依赖和参数。',
  TOOL_OUTPUT_INVALID:'请只返回一个可序列化的 JSON 对象，不要额外打印内容。',
  TOOL_RESULT_UNKNOWN:'运行结果尚未确认，请先核对执行记录，避免重复调用。',
  TOOL_IN_USE:'仍有智能体、发布版本或会话引用此工具，暂时无法删除。',
  TOOL_BINDING_CHANGED:'发布版本已变化，请刷新列表后重试。',
  RESOURCE_VERSION_CONFLICT:'草稿已有更新。请先复制本次修改，再重新读取最新版本。',
  RESOURCE_NOT_FOUND:'工具不存在或已失去访问权限。',
  TOOL_CONNECTION_DENIED:'接口未获授权，请改用公网 HTTPS 地址或联系管理员核对连接规则。',
  TOOL_CONNECTIONS_UNAVAILABLE:'工具连接未配置，请联系管理员配置 HTTP 端点。',
  INVALID_TOOL_HTTP:'请使用不带查询参数、账号和片段的 HTTPS 地址。',
  INVALID_TOOL_FILE_FIELD:'请检查文件字段名，不能与入参定义中的字段重名。',
  INVALID_TOOL_FILES:'请选择 1 至 8 个符合要求的文件，文件字段请勿重复填写在测试入参中。',
  TOOL_FILES_TOO_LARGE:'单个文件不能超过 1 MiB，合计不能超过 2 MiB。',
  TOOL_HTTP_FAILED:'接口请求失败，请核对地址和响应格式。',
};
export function failure(cause:unknown) {
  if (cause instanceof ApiError && cause.code && messages[cause.code]) return messages[cause.code];
  return errorText(cause);
}
export function initial(kind:Kind):Config {
  return {name:'',functionName:'',kind,description:'',
    inputSchema:kind==='http' ? {type:'object',properties:{}} : {
      type:'object',properties:{name:{type:'string',description:'姓名'}},required:['name'],additionalProperties:false},
    ...(kind === 'http' ? {method:'GET',url:''} : {source:kinds[kind].source}),
};
}
export const pretty = (data:unknown) => JSON.stringify(data,null,2);
export const bytes = (data:string) => new TextEncoder().encode(data).length;
export function objectJson(source:string):Record<string,unknown> {
  const result = JSON.parse(source);
  if (!result || typeof result !== 'object' || Array.isArray(result)) throw new Error();
  return result;
}
export function sample(schema:Config['inputSchema']) {
  const properties = schema.properties;
  if (!properties || typeof properties !== 'object') return '{}';
  return pretty(Object.fromEntries(Object.entries(properties).map(([key,field]) => [key,
    field?.default ?? field?.enum?.[0] ?? ({number:0,integer:0,boolean:false,object:{},array:[]} as Record<string,unknown>)[field?.type]
      ?? (key === 'name' ? '小明' : key === 'orderId' ? 'A1001' : '')])));
}
export const extensions:Record<string,Kind> = {py:'python',java:'java',js:'node',cjs:'node'};
export async function readFile(file:File) {
  const ext = file.name.split('.').pop()?.toLowerCase() ?? '';
  const kind = extensions[ext];
  if (!Object.hasOwn(extensions,ext)) throw new Error('请选择 .java、.py、.js 或 .cjs 文件。');
  if (file.size > 16384) throw new Error('文件超过 16 KiB，请精简后重试。');
  let source:string;
  try { source = new TextDecoder('utf-8',{fatal:true}).decode(await file.arrayBuffer()); }
  catch {throw new Error('请使用 UTF-8 编码的源文件。');}
  if (!source.trim() || source.includes('\0')) throw new Error('请上传有效的文本源文件。');
  const name = file.name.slice(0,-ext.length-1).slice(0,80);
  return {...initial(kind),name,source,functionName:/^[a-zA-Z_][a-zA-Z0-9_]{0,63}$/.test(name) ? name : ''};
}
