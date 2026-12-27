import {fileFieldError} from './ToolHttp';
import {bytes, kinds, objectJson, type Config} from './toolsApi';

export function toolConfigIssue(config:Config,schema:string) {
  if (!config.name.trim()) return '请填写工具名称。';
  if (!/^[A-Za-z_][A-Za-z0-9_]{0,63}$/.test(config.functionName.trim()))
    return '函数名以字母或下划线开头，最多 64 个字母、数字或下划线。';
  if (!config.description.trim()) return '请说明智能体应在什么情况下调用此工具。';
  if (config.kind==='http') {
    try {
      const url=new URL(config.url ?? '');
      if (url.protocol!=='https:' && !(url.protocol==='http:' && url.hostname==='127.0.0.1')) throw new Error();
      if (url.search || url.hash || url.username || url.password) throw new Error();
    } catch {return '请填写完整的 HTTPS 地址，不包含账号、查询串或片段。';}
  } else if (!config.source?.trim() || bytes(config.source)>16384) return '请填写源码，最多 16 KiB。';
  try { if (objectJson(schema).type !== 'object' || bytes(schema)>16384) throw new Error(); }
  catch {return '入参定义须为 type 为 object 的 JSON Schema，最多 16 KiB。';}
  return fileFieldError(config,schema);
}

const base=['name','description','functionName','kind','inputSchema'];
const httpFields=[...base,'url','method','contentType','fileField'];
const sourceFields=[...base,'source'];
const methods=['GET','POST','PUT','DELETE'];
const formats=['application/json','multipart/form-data','application/x-www-form-urlencoded'];
const sensitive=/(?:api[_-]?key|password|secret|private[_-]?key|token|authorization|cookie)["']?\s*[:=]|\bBearer\s+[\w.-]+|-----BEGIN [\w ]*PRIVATE KEY-----|\bsk-[\w-]{16,}|:\/\/[^/\s:@]+:[^/\s@]+@/i;

/** Accept portable configuration only. Never copy a directory row or execute imported source. */
export function portableTool(raw:unknown):Config {
  const invalid='工具配置格式有误，请选择从工具目录导出的文件。';
  if (!raw || typeof raw!=='object' || Array.isArray(raw)) throw new Error(invalid);
  const data=raw as Record<string,unknown>;
  const allowed=data.kind==='http'?httpFields:sourceFields;
  if (typeof data.kind!=='string' || !Object.hasOwn(kinds,data.kind)
      || Object.keys(data).some(key=>!allowed.includes(key))
      || base.some(field=>!Object.hasOwn(data,field))
      || Object.entries(data).some(([field,value])=>field!=='inputSchema' &&
        (typeof value!=='string' || !value.trim() || value.includes('\0')))) throw new Error(invalid);
  const config=raw as Config;
  if (config.name.length>80 || config.description.length>1000 || /^(studio_|agent_)/.test(config.functionName.trim()))
    throw new Error('请检查工具名称、描述长度和函数名。');
  if (config.kind==='http' && (!config.url || config.url.length>2048 || !methods.includes(config.method ?? '')
      || config.contentType && (config.method!=='POST' || !formats.includes(config.contentType))
      || config.fileField && config.contentType!=='multipart/form-data')) throw new Error(invalid);
  const schema=JSON.stringify(data.inputSchema);
  const issue=toolConfigIssue(config,schema);
  if (issue) throw new Error(issue);
  if ([config.name,config.description,config.source,config.url,schema].some(text=>text && sensitive.test(text)))
    throw new Error('工具配置中可能含有凭据，请移除敏感内容后重试。');
  return config;
}
