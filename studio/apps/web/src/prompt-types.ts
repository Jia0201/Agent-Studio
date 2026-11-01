export type PromptVariable = { name:string; displayName:string; description:string; required:boolean; defaultValue:string };
export type PromptTemplate = { id:string; workspaceId:string; createdByUserId:string; name:string; description:string; content:string; category:string; supportedOperations:string[]; variables:PromptVariable[]; currentVersion:number; createdAt:string; updatedAt:string; usageCount?:number; canEdit?:boolean };
export type PromptVersion = Omit<PromptTemplate,'currentVersion'> & { version:number };
export type PromptSnapshot = { promptTemplateId:string; promptTemplateVersion:number; promptTemplateVariables:Record<string,string>; renderedPrompt:string };
export const promptOperations = { chat:'语言模型', text:'视觉模型', image:'图像生成', 'image-edit':'图像编辑', video:'视频生成', tts:'语音合成', system:'系统提示词', agent:'Agent 模板', skill:'Skills 模板' };
export const PROMPT_SCENE_OPERATION = {language:'chat',vision:'text',image:'image',image_edit:'image-edit',video:'video',system_prompt:'system',speech:'tts',agent:'agent',skill:'skill'} as const;
export type PromptOperation = typeof PROMPT_SCENE_OPERATION[keyof typeof PROMPT_SCENE_OPERATION];
export function identifyVariables(content:string, existing:PromptVariable[]=[]):PromptVariable[] {
  return [...new Set(Array.from(content.matchAll(/\{\{([a-zA-Z_][a-zA-Z0-9_]*)\}\}/g),match=>match[1]))].map(name=>existing.find(variable=>variable.name===name)??{name,displayName:name,description:'',required:true,defaultValue:''});
}
export function renderPrompt(content:string, values:Record<string,string>):string {
  return content.replace(/\{\{([a-zA-Z_][a-zA-Z0-9_]*)\}\}/g,(_,name:string)=>values[name]??'');
}
