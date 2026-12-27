export type PromptVariable = { name:string; displayName:string; description:string; required:boolean; defaultValue:string };
export type PromptTemplate = { id:string; workspaceId:string; createdByUserId:string; name:string; description:string; content:string; category?:string; supportedOperations?:string[]; variables?:PromptVariable[]; currentVersion:number; createdAt:string; updatedAt:string; usageCount?:number; canEdit?:boolean };
export type PromptVersion = Omit<PromptTemplate,'currentVersion'> & { version:number };
export type PromptSnapshot = { promptTemplateId:string; promptTemplateVersion:number; promptTemplateVariables:Record<string,string>; renderedPrompt:string };
export function canEditPrompt(template: PromptTemplate, actor: {role: string; userId: string}) {
  return template.canEdit ?? (actor.role === 'admin' || actor.userId === template.createdByUserId);
}

// Legacy defaults are plain text, not a second round of template interpolation.
export function promptSnapshot(template: PromptTemplate): PromptSnapshot {
  const values = Object.fromEntries((template.variables ?? [])
    .filter(variable => variable.defaultValue?.trim())
    .map(variable => [variable.name, variable.defaultValue]));
  return {
    promptTemplateId: template.id,
    promptTemplateVersion: template.currentVersion,
    promptTemplateVariables: values,
    renderedPrompt: template.content.replace(/\{\{([a-zA-Z_][a-zA-Z0-9_]*)\}\}/g,
      (token, name: string) => Object.hasOwn(values, name) ? values[name] : token),
  };
}

// Only submit a frozen template reference when the final text is still exactly that version.
export function promptReference(snapshot: PromptSnapshot | undefined, text: string | undefined) {
  if (!snapshot || snapshot.renderedPrompt !== text) return undefined;
  return {
    templateId: snapshot.promptTemplateId,
    templateVersion: snapshot.promptTemplateVersion,
    variables: snapshot.promptTemplateVariables,
  };
}

export type PromptMode = 'new' | 'detail' | 'edit' | 'copy';

export function promptHref(mode: PromptMode, id?: string) {
  const params = new URLSearchParams({ mode });
  if (id) params.set('id', id);
  return '/prompts?' + params;
}
