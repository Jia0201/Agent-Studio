import { createSandboxPackageSchema, sandboxPathSchema, type SandboxPackageInput } from '../../../../../packages/contracts/agent/sandbox';

export type SkillDraft={name:string;description:string;policyVersionId:string;entrypoint:string;files:{path:string;content:string}[]};
export type StoredSkillPackage={id:string;versionId:string;revision:number;name:string;description:string;instructions:string;policyVersionId:string;entrypoint:string;packageHash:string;contentHash:string;files:SandboxPackageInput['files']};
export const skillLimits={files:128,fileBytes:1_048_576,totalBytes:2_097_152,jsonBytes:3_200_000};
const encoder=new TextEncoder();
export function validateSkillFiles(files:SkillDraft['files'],entrypoint:string):string[] {
  const errors:string[]=[],paths=new Set<string>();let total=0;
  if(files.length<1||files.length>skillLimits.files)errors.push('文件数必须为 1–128。');
  for(const file of files){if(!sandboxPathSchema.safeParse(file.path).success)errors.push(`非法包内路径：${file.path}`);if(paths.has(file.path))errors.push(`文件路径重复：${file.path}`);paths.add(file.path);const size=encoder.encode(file.content).length;total+=size;if(size>skillLimits.fileBytes)errors.push(`文件超过 1 MiB：${file.path}`);}
  for(const path of paths){const segments=path.split('/');for(let i=1;i<segments.length;i++)if(paths.has(segments.slice(0,i).join('/')))errors.push(`文件和目录冲突：${path}`);}
  if(!paths.has('SKILL.md'))errors.push('包中必须包含 SKILL.md。');
  if(!entrypoint.endsWith('.py')||!paths.has(entrypoint))errors.push('入口必须指向包内已存在的 Python 文件。');
  if(total>skillLimits.totalBytes)errors.push('完整包不能超过 2 MiB。');
  return errors;
}
async function digest(bytes:Uint8Array){
  if(!globalThis.crypto?.subtle)throw new Error('浏览器无法进行完整性摘要校验，请使用 HTTPS 或 localhost 后导入。不会降级为不校验上传。');
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',Uint8Array.from(bytes).buffer))).map(value=>value.toString(16).padStart(2,'0')).join('');
}
function encodeBase64(bytes:Uint8Array){let binary='';for(let i=0;i<bytes.length;i+=8192)binary+=String.fromCharCode(...bytes.subarray(i,i+8192));return btoa(binary);}
function decodeBase64(value:string){const binary=atob(value);const bytes=Uint8Array.from(binary,character=>character.charCodeAt(0));if(encodeBase64(bytes)!==value)throw new Error('文件 Base64 编码不规范。');return bytes;}
export function packageDraft(input:Pick<SandboxPackageInput,'name'|'description'|'policyVersionId'|'entrypoint'|'files'>):SkillDraft {
  const decoder=new TextDecoder('utf-8',{fatal:true});
  try{return {name:input.name,description:input.description,policyVersionId:input.policyVersionId,entrypoint:input.entrypoint,files:input.files.map(file=>({path:file.path,content:decoder.decode(decodeBase64(file.contentBase64))}))};}catch{throw new Error('当前编辑器只支持 UTF-8 文本文件；二进制包可原样导出，不能伪装成可编辑文本。');}
}
export async function buildSkillPackage(draft:SkillDraft,idempotencyKey:string):Promise<SandboxPackageInput> {
  const errors=validateSkillFiles(draft.files,draft.entrypoint);if(errors.length)throw new Error(errors.join('；'));
  const files=await Promise.all(draft.files.map(async file=>{const bytes=encoder.encode(file.content);return {path:file.path,sha256:await digest(bytes),contentBase64:encodeBase64(bytes)};}));
  const manifest=files.map(({path,sha256})=>({path,sha256})).sort((a,b)=>a.path<b.path?-1:a.path>b.path?1:0);
  const raw={idempotencyKey,name:draft.name,description:draft.description,policyVersionId:draft.policyVersionId,entrypoint:draft.entrypoint,instructions:draft.files.find(file=>file.path==='SKILL.md')!.content,files,packageHash:await digest(encoder.encode(JSON.stringify(manifest)))};
  const parsed=createSandboxPackageSchema.safeParse(raw);if(!parsed.success)throw new Error(parsed.error.issues.map(issue=>`${issue.path.join('.')}：${issue.message}`).join('；'));
  return parsed.data;
}
export async function importSkillPackage(text:string,idempotencyKey:string):Promise<SkillDraft> {
  if(encoder.encode(text).length>skillLimits.jsonBytes)throw new Error('导入 JSON 超过 3.2 MB。');
  const input=createSandboxPackageSchema.parse(JSON.parse(text));
  const draft=packageDraft(input),verified=await buildSkillPackage(draft,idempotencyKey);
  if(input.packageHash!==verified.packageHash||input.files.some(file=>verified.files.find(other=>other.path===file.path)?.sha256!==file.sha256))throw new Error('包或文件摘要不匹配，导入已拒绝。');
  if(input.instructions!==verified.instructions)throw new Error('指令内容与 SKILL.md 不一致，请修正包后导入。');
  return draft;
}
