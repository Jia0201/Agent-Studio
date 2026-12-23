import type { ReactNode } from 'react';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { HelpTooltip } from '@/shared/ui/HelpTooltip';
import { Select } from '@/shared/ui';
import { editableRoles, modelRoleError, type ModelRoles, type RoleDirectory } from './modelRoles';
import { initialExecution, type ExecutionDraft } from './execution';
import type { ContextScope } from './nativeContext';
import './model-roles.css';

type Props = {
  value?: ExecutionDraft;
  models: RoleDirectory;
  executionModel: ReactNode;
  isolation?: ContextScope['isolation'];
  onChange: (next: ExecutionDraft) => void;
  disabled?: boolean;
  loading?: boolean;
};

export function ModelRoleFields({value = initialExecution(), models, executionModel, isolation, onChange, disabled, loading}: Props) {
  const roles = value.modelRoles;
  const unsupported = isolation !== 'execution';
  const executionField = <div>
    <span className="agent-role-heading">执行模型</span>
    {executionModel}
  </div>;
  if (unsupported && !roles) return <div className="agent-role-fields is-single">{executionField}</div>;
  const alert = !loading && !unsupported && modelRoleError(roles, models);
  function reset() {
    const {modelRoles, ...other} = value;
    onChange(other);
  }
  function change(patch: Partial<ModelRoles>) {
    const next = editableRoles({decisionType:'llm', ...roles, ...patch});
    onChange({...value,modelRoles:next});
  }
  function picker(title: string, key: 'decisionDeploymentId' | 'orchestrationDeploymentId') {
    const active = roles?.[key];
    return <Select aria-label={title} value={active ?? ''} disabled={disabled || unsupported || loading}
      onValueChange={id => change({[key]:id})}>
      <option value="">{loading ? '正在读取模型…' : !roles ? '沿用现有配置' : '使用默认模型'}</option>
      {models.map(model => <option key={model.id} value={model.id}>{chatModelLabel(model.name,model.model)}</option>)}
      {active && !models.some(m => m.id === active) && <option value={active} disabled>原模型暂不可用</option>}
    </Select>;
  }
  return <fieldset className="agent-role-fields" aria-label="应用模型分工" disabled={disabled}>
    <div>
      <div className="agent-role-heading">
        <span>决策模型</span>
        <HelpTooltip label="决策模型" content="根据意图在已授权的智能体中选择执行者。"/>
      </div>
      {picker('决策模型','decisionDeploymentId')}
    </div>
    <div>
      <div className="agent-role-heading">
        <span>编排模型</span>
        <HelpTooltip label="编排模型" content="负责拆解任务、调度成员和汇总结果。决策与编排配置由整个应用共用。"/>
      </div>
      {picker('编排模型','orchestrationDeploymentId')}
    </div>
    {executionField}
    {alert && <p role="alert">{alert}</p>}
    {!roles && <p className="agent-role-legacy">
      <button type="button" disabled={disabled || loading} onClick={()=>change({})}>使用默认模型启用决策和编排</button>
    </p>}
    {unsupported && <p role="alert">{!isolation ? '尚未确认运行环境。' : '当前环境无法使用独立的决策和编排模型。'}
      {isolation && <button type="button" disabled={disabled} onClick={reset}>移除独立模型配置</button>}
    </p>}
  </fieldset>;
}
