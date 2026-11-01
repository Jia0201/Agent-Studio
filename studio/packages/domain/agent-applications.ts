import { createHash } from 'node:crypto';
import type { AgentApplicationDetail, AgentApplicationList, AgentApplicationListQuery, AgentDraftDefinition, CreateAgentApplication } from '../contracts/agent/applications';
import { AppError } from './security';

export type AgentApplicationScope = { workspaceId: string; userId: string };
export class AgentApplicationError extends AppError {
  constructor(statusCode: number, code: string, message: string, public readonly details?: Record<string, string | number>) {
    super(statusCode, message, code);
  }
}
export interface AgentApplicationRepository {
  list(scope: AgentApplicationScope, query: AgentApplicationListQuery): Promise<AgentApplicationList>;
  get(scope: AgentApplicationScope, id: string): Promise<AgentApplicationDetail>;
  create(scope: AgentApplicationScope, input: CreateAgentApplication, idempotencyKey: string): Promise<AgentApplicationDetail>;
  saveDraft(scope: AgentApplicationScope, id: string, revision: number, definition: AgentDraftDefinition, applicationName?: string): Promise<AgentApplicationDetail>;
}
function canonical(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (value && typeof value === 'object') return `{${Object.entries(value).sort(([a], [b]) => a.localeCompare(b)).map(([key, entry]) => `${JSON.stringify(key)}:${canonical(entry)}`).join(',')}}`;
  return JSON.stringify(value);
}
export const agentApplicationHash = (value: unknown) => createHash('sha256').update(canonical(value)).digest('hex');

export function initialAgentDraft(input: CreateAgentApplication): AgentDraftDefinition {
  const member = (key: string, name: string, role: string): AgentDraftDefinition['members'][number] => ({
    key, name, role, systemPrompt: '', deploymentId: null, skillVersionIds: [], mcpConnectionIds: [],
  });
  const members = input.kind === 'single' ? [member('agent', input.name, 'assistant')]
    : input.templateKey === 'supervisor' ? [member('coordinator', '协调成员', 'coordinator'), member('worker', '执行成员', 'worker')]
      : [member('agent_1', '成员 1', 'assistant'), member('agent_2', '成员 2', 'assistant')];
  if (input.templateKey === 'supervisor') members[0].allowTargets = ['worker'];
  return { kind: input.kind, templateKey: input.templateKey, members };
}
