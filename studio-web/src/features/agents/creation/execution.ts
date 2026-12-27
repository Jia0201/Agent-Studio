import { patchAgentDraftSchema, type CreateAgentApplication } from '@agent-studio/contracts/legacy/agent/applications';
import { editorDefinition } from './draftSettings';
import type { AgentDraftDefinition } from '../types';

export type ExecutionDraft = NonNullable<CreateAgentApplication['execution']>;

export function validateDraftSave(draft: AgentDraftDefinition, applicationName: string) {
  const definition = draft.execution ? {...draft, execution:executionPolicy(draft.execution)} : draft;
  return patchAgentDraftSchema.safeParse({definition:editorDefinition(definition), ...(draft.kind === 'multi' ? {applicationName} : {})});
}
export type TeamMember = ExecutionDraft['members'][number];
export const maxExtraMembers = 15;

// Only edit the draft. Never infer a team leader or discard a second member.
export function singleMemberDraft(definition: AgentDraftDefinition): AgentDraftDefinition {
  if (definition.members.length !== 1) return definition;
  const next: AgentDraftDefinition = {
    ...definition, kind:'single', templateKey:'single',
    members:[{...definition.members[0], allowTargets:[]}],
  };
  if (definition.execution) next.execution = {...definition.execution, collaboration:'single', leader:''};
  return next;
}

export function initialExecution(): ExecutionDraft {
  return {
    maxIterations: '', timeoutSeconds: '', maxTokens: '',
    mode: 'react', replan: true, showProgress: true, steps: 20, replans: 3,
    collaboration: 'single', leader: '', members: [],
    shareProgress: true, discussion: true, review: true, reassign: true, parallelism: 4, rounds: 3,
  };
}

// Historical drafts may contain retired role choices. Never resubmit them on edit.
export function executionPolicy<T extends {modelRoles?: ExecutionDraft['modelRoles']}>(value: T) {
  const {modelRoles: _retired, ...policy} = value;
  return policy;
}

export const executionLimits = {
  steps: [1, 100, '最大计划步骤'],
  replans: [0, 20, '最大重新规划次数'],
  parallelism: [1, 8, '最大并行任务数'],
  rounds: [1, 10, '最大讨论轮数'],
  maxIterations: [1, 32, '最大轮次'],
  timeoutSeconds: [1, 300, '超时（秒）'],
  maxTokens: [0, 2147483647, 'Token 上限'],
} as const;

// Legacy supervisor templates don't expose a roster. Never submit hidden members.
export function creationExecution(value: ExecutionDraft, options?: {allowSupervisorMembers?: boolean}): ExecutionDraft {
  value = executionPolicy(value);
  if (value.collaboration === 'teams') return value;
  const keepMembers = value.collaboration === 'supervisor' && options?.allowSupervisorMembers;
  return {...value, members: keepMembers ? value.members : [], leader: ''};
}

export function executionError(value?: ExecutionDraft, options?: {existing?: boolean}): string {
  if (!value) return '';
  for (const key of Object.keys(executionLimits) as (keyof typeof executionLimits)[]) {
    const number = value[key];
    const [min, max, name] = executionLimits[key];
    if (number !== '' && (!Number.isSafeInteger(number) || number < min || number > max)) {
      return name + '须为 ' + min + ' 到 ' + max + ' 的整数';
    }
  }
  const {collaboration, members, leader} = value;
  // Existing applications manage their own roster outside the creation form.
  if (options?.existing && collaboration !== 'teams') return '';
  if (collaboration === 'single') return members.length || leader ? '单智能体不能设置成员或负责人' : '';
  const teams = collaboration === 'teams';
  if (teams && !members.length) return '请添加至少一名团队成员';
  if (!teams && leader) return '主从协作只能由主智能体委派任务';
  if (members.length > maxExtraMembers) return '最多可添加 ' + maxExtraMembers + (teams ? ' 名团队成员' : ' 个子智能体');
  const names = members.map(member => member.name.trim());
  if (names.includes('')) return '请填写成员名称，或移除空白成员';
  if (new Set(names).size !== names.length) return '同一团队内的成员名称需要区分';
  const ids = new Set(members.map(member => member.id));
  if (ids.size !== members.length) return '成员标识重复，请重新添加成员';
  if (leader && !ids.has(leader)) return '请重新选择团队负责人';
  return '';
}

// In an existing application, member configuration is authoritative for all model and resource bindings.
export function executionFromDefinition(definition: AgentDraftDefinition): ExecutionDraft {
  const legacyLimits = definition.members[0]?.executionPolicy;
  const policy: NonNullable<AgentDraftDefinition['execution']> = definition.execution ?? {
    ...initialExecution(),
    maxIterations:legacyLimits?.maxTurns ?? '',
    timeoutSeconds:legacyLimits?.timeoutSeconds ?? '',
    collaboration: definition.kind === 'multi' ? 'supervisor' : 'single',
  };
  const members = definition.members.filter(m => m.key !== 'main').map(m => ({
    id: m.key.replace(/^member_/, ''), name: m.name, role: m.systemPrompt, deploymentId: m.deploymentId ?? '',
  }));
  return {...executionPolicy(policy), members};
}

export function withExecution(definition: AgentDraftDefinition, value: ExecutionDraft): AgentDraftDefinition {
  const { members: _members, resources: _resources, ...policy } = executionPolicy(value);
  const leaderChanged = policy.leader !== (definition.execution?.leader ?? '');
  const key = policy.leader ? 'member_' + policy.leader : 'main';
  const leader = leaderChanged ? definition.members.find(m => m.key === key) : definition.members[0];
  if (!leader) return definition;
  // A change of leader must never silently transfer another member's delegation permissions.
  const members = leaderChanged
    ? [leader, ...definition.members.filter(m => m !== leader)].map(m => ({
        ...m, allowTargets: [] as string[],
        role: m === leader && m.role === 'worker' ? 'coordinator'
          : m === definition.members[0] && m.role === 'coordinator' ? 'worker' : m.role,
      }))
    : [...definition.members];
  if (leader.executionPolicy) {
    members[0] = {...members[0], executionPolicy: {
      maxTurns:policy.maxIterations === '' ? 8 : policy.maxIterations,
      timeoutSeconds:policy.timeoutSeconds === '' ? 120 : policy.timeoutSeconds,
    }};
  }
  return {...definition, execution: policy, members};
}
