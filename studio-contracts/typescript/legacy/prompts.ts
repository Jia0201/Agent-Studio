import { z } from 'zod';

export const promptOperations = ['chat', 'text', 'image', 'image-edit', 'video', 'tts', 'system', 'agent', 'skill'] as const;
export const promptVariableSchema = z.object({
  name: z.string().regex(/^[a-zA-Z_][a-zA-Z0-9_]*$/).max(120),
  displayName: z.string().max(120).default(''), description: z.string().max(500).default(''),
  required: z.boolean().default(true), defaultValue: z.string().max(16000).default(''),
}).strict();
export type PromptVariable = z.infer<typeof promptVariableSchema>;
export const promptTemplateSchema = z.object({
  name: z.string().trim().min(1).max(120), description: z.string().max(500).default(''),
  content: z.string().min(1).refine(value => new TextEncoder().encode(value).length <= 50 * 1024, '模板内容不能超过 50KB'),
  category: z.string().trim().min(1).max(50).default('通用'),
  supportedOperations: z.array(z.enum(promptOperations)).min(1).max(promptOperations.length).optional(),
  variables: z.array(promptVariableSchema).max(100).default([]), tags: z.array(z.string().trim().min(1).max(40)).max(20).default([]),
}).strict();
export const promptTemplateUseSchema = z.object({templateId: z.uuid(), templateVersion: z.number().int().positive(), variables: z.record(z.string().regex(/^[a-zA-Z_][a-zA-Z0-9_]*$/), z.string().max(50000)).default({})}).strict();
export type PromptTemplateUse = z.infer<typeof promptTemplateUseSchema>;
export type PromptTemplateSnapshot = {promptTemplateId:string;promptTemplateVersion:number;promptTemplateVariables:Record<string,string>;renderedPrompt:string};
export type PromptTemplateInput = z.infer<typeof promptTemplateSchema>;

export function extractPromptVariables(content:string):string[] {
  return [...new Set([...content.matchAll(/\{\{([a-zA-Z_][a-zA-Z0-9_]*)\}\}/g)].map(match=>match[1]))];
}
export function normalizePromptVariables(content:string, definitions:PromptVariable[]):PromptVariable[] {
  const names=extractPromptVariables(content);
  if (names.length>100) throw new Error('模板变量不能超过 100 个');
  if(new Set(definitions.map(item=>item.name)).size!==definitions.length)throw new Error('模板变量名称不能重复');
  return names.map(name=>definitions.find(item=>item.name===name)??{name,displayName:name,description:'',required:true,defaultValue:''});
}
export function renderPrompt(content:string, definitions:PromptVariable[], supplied:Record<string,string>):{text:string;variables:Record<string,string>} {
  const normalized=normalizePromptVariables(content,definitions), values:Record<string,string>=Object.create(null) as Record<string,string>;
  if(Object.keys(supplied).some(name=>!normalized.some(item=>item.name===name)))throw new Error('包含未定义的模板变量');
  for(const variable of normalized){const value=Object.hasOwn(supplied,variable.name)?supplied[variable.name]:variable.defaultValue;if(variable.required&&!value.trim())throw new Error(`请填写变量：${variable.displayName||variable.name}`);values[variable.name]=value;}
  // 使用函数替换，变量值中的 $&、花括号等始终作为纯文本，不递归解释。
  const text=content.replace(/\{\{([a-zA-Z_][a-zA-Z0-9_]*)\}\}/g,(_match,name:string)=>values[name]);
  if(new TextEncoder().encode(text).length>256000)throw new Error('渲染后的提示词过长');
  return {text,variables:{...values}};
}
