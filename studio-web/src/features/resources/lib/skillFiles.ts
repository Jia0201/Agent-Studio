import type {SkillFile,SkillDocument} from '@agent-studio/contracts/skill-workspace';
export function bytesToBase64(bytes:Uint8Array){let raw='';for(let i=0;i<bytes.length;i+=32768)raw+=String.fromCharCode(...bytes.subarray(i,i+32768));return btoa(raw);}
export function fileBytes(file:SkillFile){return Uint8Array.from(atob(file.contentBase64),c=>c.charCodeAt(0));}
export function textFile(path:string,text:string):SkillFile{return {path,contentBase64:bytesToBase64(new TextEncoder().encode(text))};}
export function readText(file:SkillFile){if(!/\.(md|py|txt|json|ya?ml|csv|toml|xml|html|css|js|ts)$/i.test(file.path))return null;try{return new TextDecoder('utf-8',{fatal:true}).decode(fileBytes(file));}catch{return null;}}
export function validFilePath(path:string){return path.length>0&&path.length<=240&&!path.includes('\\')&&!path.includes(':')&&path.split('/').every(part=>part!==''&&!part.startsWith('.'));}
export function filePathConflict(path:string,files:SkillFile[],except?:string){return files.some(file=>file.path!==except&&(file.path===path||file.path.startsWith(path+'/')||path.startsWith(file.path+'/')));}
// Sandbox choices belong to a single test, never to a saved or generated document.
export function draftDocument(input: SkillDocument): SkillDocument {
  return {
    name: input.name,
    description: input.description,
    files: input.files.map(({path, contentBase64}) => ({path, contentBase64})),
  };
}
export function emptySkill(): SkillDocument {
  return {name: '', description: '', files: [textFile('SKILL.md', '')]};
}
export function downloadSkillFile(file:SkillFile){const href=URL.createObjectURL(new Blob([fileBytes(file)],{type:'application/octet-stream'}));const link=document.createElement('a');link.href=href;link.download=file.path.split('/').at(-1)||'file';link.click();setTimeout(()=>URL.revokeObjectURL(href),1000);}
