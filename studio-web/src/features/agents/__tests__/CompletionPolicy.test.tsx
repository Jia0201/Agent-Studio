import { readFileSync } from 'node:fs';
import { expect, it } from 'vitest';
import { initialExecution, validateDraftSave, withExecution } from '../creation/execution';
import { agentDraftDefinitionSchema, completionPolicySchema, createAgentFromDraftSchema, patchAgentDraftSchema }
  from '@agent-studio/contracts/legacy/agent/applications';

const fixtures = JSON.parse(readFileSync(new URL(
  '../../../../../studio-contracts/fixtures/completion-policy-v1.json', import.meta.url), 'utf8'));
const member = {key:'main', name:'售后', role:'入口', systemPrompt:'', deploymentId:null,
  skillVersionIds:[], mcpConnectionIds:[], allowTargets:['member_audit']};
const draft = {kind:'multi', templateKey:'supervisor',
  members:[member, {...member, key:'member_audit', allowTargets:[]}], completionPolicy:fixtures.valid[0]};

it('工作台修改普通字段保留验收条件，只有草稿更新可显式清除', () => {
  const loaded = agentDraftDefinitionSchema.parse(draft);
  loaded.members[0].systemPrompt = '修改后的提示词';
  const edited = withExecution(loaded, {...initialExecution(), mode:'plan', collaboration:'supervisor'});
  const validation = validateDraftSave(edited, '售后');
  if (!validation.success) throw validation.error;
  const request = JSON.parse(JSON.stringify(validation.data));
  expect(request.applicationName).toBe('售后');
  expect(request.definition.members[0].systemPrompt).toBe('修改后的提示词');
  expect(request.definition.execution.mode).toBe('plan');
  expect(request.definition.completionPolicy).toEqual(draft.completionPolicy);
  const clear = {definition:{...loaded, completionPolicy:null}};
  expect(patchAgentDraftSchema.parse(clear).definition.completionPolicy).toBeNull();
  expect(createAgentFromDraftSchema.safeParse({...clear, name:'售后'}).success).toBe(false);
  expect(agentDraftDefinitionSchema.safeParse(clear.definition).success).toBe(false);
  expect(patchAgentDraftSchema.safeParse({definition:{...loaded, members:[member]}}).success).toBe(false);
});

it('共享正反例拒绝重复回执、非法文件名和不确定的数值', () => {
  for (const value of fixtures.valid) expect(completionPolicySchema.safeParse(value).success).toBe(true);
  for (const value of [...fixtures.invalid, ...fixtures.invalidSemantic])
    expect(completionPolicySchema.safeParse(value).success).toBe(false);
  expect(completionPolicySchema.safeParse({receipts:[{tool:'x', pointer:'/ok', equals:2 ** 53}]}).success).toBe(false);
});
