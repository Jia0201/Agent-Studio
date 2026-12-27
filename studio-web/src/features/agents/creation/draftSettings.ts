import type { AgentDraftDefinition, AgentDraftMember } from '../types';

export type SandboxPolicy = NonNullable<AgentDraftDefinition['sandbox']>;

export function defaultSandbox(): SandboxPolicy {
  return {
    languages: ['python', 'node', 'java', 'shell'], mode: 'auto',
    skills: true, read: true, write: true, workspace: true,
  };
}

export function applicationIcon(draft: AgentDraftDefinition) {
  const entry = draft.members[0]?.icon;
  return draft.kind === 'multi' ? draft.icon ?? entry : entry;
}

export function memberIcon(draft: AgentDraftDefinition, member: Pick<AgentDraftMember, 'key' | 'icon'>) {
  return member.key === draft.members[0]?.key ? applicationIcon(draft) : member.icon;
}

// Materialize editor defaults only on save, without mutating the loaded revision.
export function editorDefinition(draft: AgentDraftDefinition): AgentDraftDefinition {
  const icon = applicationIcon(draft);
  return {
    ...draft,
    ...(draft.kind === 'multi' && icon ? {icon} : {}),
    ...(draft.sandbox === undefined ? {sandbox:defaultSandbox()} : {}),
  };
}
