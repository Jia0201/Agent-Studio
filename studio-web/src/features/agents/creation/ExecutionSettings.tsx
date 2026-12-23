import { useId, useState } from 'react';
import { Bot, Check, GitFork, ListChecks, Network, Plus, Repeat2, ShieldCheck, Trash2, UsersRound, X } from 'lucide-react';
import type { Deployment } from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { clientUuid } from '@/shared/lib/uuid';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Select } from '@/shared/ui';
import { creationExecution, executionError, executionLimits, initialExecution, maxExtraMembers, type ExecutionDraft, type TeamMember } from './execution';
import { contextSummary, type ContextScope } from './nativeContext';
import { roleChoices, roleSummary } from './modelRoles';
import './execution.css';

const strategies = [
  { id: 'react', title: '自主执行', tag: 'ReAct', hint: '根据每一步的结果决定下一步', icon: Repeat2 },
  { id: 'plan', title: '计划执行', tag: 'Plan', hint: '先拆分任务，再按计划自动推进', icon: ListChecks },
] as const;
const formats = [
  { id: 'single', title: '单智能体', icon: Bot },
  { id: 'supervisor', title: '主从协作', icon: GitFork },
  { id: 'teams', title: 'AI Teams', icon: UsersRound },
] as const;
const rules = [
  ['shareProgress', '共享任务进度'], ['discussion', '允许成员讨论'],
  ['review', '允许交叉审核'], ['reassign', '允许重新分配任务'],
] as const;

type SwitchKey = 'replan' | 'showProgress' | typeof rules[number][0];
type LimitKey = 'steps' | 'replans' | 'parallelism' | 'rounds';
type Props = {
  runtime?: ContextScope['runtime'];
  isolation?: ContextScope['isolation'];
  value?: ExecutionDraft;
  onChange: (value: ExecutionDraft) => void;
  models: Deployment[];
  disabled?: boolean;
  allowSupervisorMembers?: boolean;
  supervisorOptions?: React.ReactNode;
  existing?: { mainName: string; allowCollaboration?: boolean };
};

export function ExecutionSettings({ value: v = initialExecution(), onChange, models, disabled, allowSupervisorMembers, supervisorOptions, existing, runtime, isolation }: Props) {
  const id = useId();
  const [pending, setPending] = useState<{source: ExecutionDraft; next: ExecutionDraft}>();
  const teams = v.collaboration === 'teams';
  const independent = !!runtime && runtime !== 'agentscope';
  const restricted = independent && isolation !== 'execution';
  const routed = !!v.modelRoles || (independent && !restricted);
  const manualSupervisor = allowSupervisorMembers && !existing && supervisorOptions == null;
  const memberLabel = teams ? '成员' : '子智能体';
  const change = (patch: Partial<ExecutionDraft>) => onChange({ ...v, ...patch });
  const error = executionError(v, {existing:!!existing});
  function switchCollaboration(collaboration: ExecutionDraft['collaboration']) {
    if (existing) {
      // The member editor owns the roster and bindings in both modes.
      change({collaboration, leader:''});
      return;
    }
    // Only carry over members already visible in the current editor. A Teams
    // leader's delegation rights never follow a switch to another mode.
    const source = creationExecution(v, {allowSupervisorMembers:manualSupervisor});
    const next = creationExecution({...source, collaboration, leader:''}, {allowSupervisorMembers:manualSupervisor});
    if (source.members.length && !next.members.length) setPending({source:v, next});
    else onChange(next);
  }
  function toggle(key: SwitchKey, title: string, tag?: string) {
    return <label key={key} className="exe-toggle">
      <span>{title}{tag && <small>{tag}</small>}</span>
      <input type="checkbox" role="switch" aria-label={title} checked={v[key]}
        onChange={e => change({ [key]: e.target.checked })}/>
    </label>;
  }
  function limit(key: LimitKey) {
    const [min, max, title] = executionLimits[key];
    const upper = routed && key === 'steps' ? 16 : max;
    const value = v[key];
    return <label className="exe-limit">{title}
      <input type="number" inputMode="numeric" min={min} max={upper} step={1}
        value={routed && key==='steps' && value!=='' ? Math.min(value,upper) : value}
        placeholder={String(Math.min(Number(initialExecution()[key]),upper))}
        onChange={e => change({ [key]: e.target.value === '' ? '' : routed && key==='steps'
          ? Math.min(e.target.valueAsNumber,upper) : e.target.valueAsNumber })}/>
    </label>;
  }
  function editMember(id: string, patch: Partial<TeamMember>) {
    change({ members: v.members.map(m => m.id === id ? { ...m, ...patch } : m) });
  }

  return <fieldset disabled={disabled} className="exe-settings" aria-label="执行与协作">
    <fieldset className="exe-group">
      <legend>任务执行</legend>
      <div className="exe-strategies">
        {strategies.map(({id: mode, title, tag, hint, icon: Icon}) =>
          <label className="exe-strategy" key={mode} data-active={v.mode === mode}>
            <Icon aria-hidden="true"/>
            <span><strong>{title}</strong><small>{restricted && mode === 'react' ? (runtime === 'pi' ? 'Pi Agent' : 'LlmAgent') : tag}</small><span>{hint}</span></span>
            <input name={id + '-mode'} type="radio" aria-label={title} checked={v.mode === mode}
              disabled={restricted && mode === 'plan'}
              onChange={() => change({mode, ...(routed && mode === 'plan' && v.steps !== '' ? {steps:Math.min(16,v.steps)} : {})})}/>
          </label>)}
      </div>
      {restricted && <p className="exe-note">此底座在当前环境中仅支持单智能体自主执行。</p>}
      {v.mode === 'plan' && <div className="exe-detail">
        {!routed && <div className="exe-note"><ShieldCheck/>按计划推进。调试时，收到工具确认单后可逐项同意或拒绝。</div>}
        <div className="exe-pairs">
          {!routed && toggle('replan', '动态调整计划', 'RePlan')}
          {!routed && toggle('showProgress', '向用户展示进度')}
          {limit('steps')}
          {!routed && v.replan && limit('replans')}
        </div>
      </div>}
    </fieldset>
    {(!existing || existing.allowCollaboration || (teams && (!routed || !!v.leader))) && <fieldset className="exe-group">
      <legend>{existing && !existing.allowCollaboration ? '团队设置' : '协作方式'}</legend>
      {(!existing || existing.allowCollaboration) && <div className="exe-formats">
        {formats.filter(item=>!existing || item.id!=='single').map(({ id: collaboration, title, icon: Icon }) =>
          <label key={collaboration} data-active={v.collaboration === collaboration}>
            <input type="radio" name={id + '-collab'} aria-label={title} checked={v.collaboration === collaboration}
              disabled={(restricted || isolation === 'required') && collaboration !== 'single'}
              onChange={() => switchCollaboration(collaboration)}/>
            <Icon aria-hidden="true"/>{title}
          </label>)}
      </div>}
      {!existing && !manualSupervisor && v.collaboration === 'supervisor' && (supervisorOptions ?? <p className="exe-note">主智能体按需委派任务，并汇总成员的结果。</p>)}
      {((teams && (!existing || !routed || !!v.leader)) || (manualSupervisor && v.collaboration === 'supervisor')) && <div className="exe-detail exe-team">
        {teams && (!routed || !!v.leader) && <div className="exe-leader">
          <span><Network/>团队负责人</span>
          <Select aria-label="团队负责人" disabled={disabled} value={v.leader} onValueChange={leader => change({leader})}>
            <option value="">{existing?.mainName || '主智能体'}</option>
            {v.members.map((m,i) => <option key={m.id} value={m.id} disabled={routed}>{m.name.trim() || '成员 ' + (i + 1)}</option>)}
          </Select>
          <small>分配任务并汇总最终结果</small>
        </div>}
        {existing ? <p className="exe-note">更换负责人将清除原委派授权，请在新负责人的「委派授权」中重新勾选成员。</p> : <>
          <div className="exe-member-head">
            <strong>{teams ? '团队成员' : '子智能体'}</strong>
            <small>{v.members.length} / {maxExtraMembers}</small>
            <Button disabled={disabled || v.members.length >= maxExtraMembers} size="sm" variant="outline"
              onClick={() => change({members: [...v.members, { id:clientUuid(), name:'', role:'', deploymentId:'' }]})}>
              <Plus/>添加{memberLabel}
            </Button>
          </div>
          {teams && !!v.members.length && <p className="exe-note">负责人可委派给其他团队成员。保存后可在编排中调整委派授权。</p>}
          {v.members.map(({id, name, role, deploymentId}, i) => {
            const label = memberLabel + ' ' + (i+1);
            return <div className="exe-member" key={id}>
              <input placeholder={memberLabel+'名称'} aria-label={label+' 名称'} maxLength={80} value={name}
                onChange={e => editMember(id, {name:e.target.value})}/>
              <input placeholder="负责的工作" aria-label={label+' 职责'} maxLength={240} value={role}
                onChange={e => editMember(id, {role:e.target.value})}/>
              <Select aria-label={label+' 模型'} disabled={disabled} value={deploymentId}
                onValueChange={deploymentId => editMember(id, {deploymentId})}>
                <option value="">{routed ? '使用默认模型' : '沿用入口执行模型'}</option>
                {models.map(m => <option key={m.id} value={m.id}>{chatModelLabel(m.name, m.config.model)}</option>)}
                {deploymentId && !models.some(m => m.id === deploymentId) && <option value={deploymentId}>原模型不可用</option>}
              </Select>
              <button type="button" aria-label={'移除'+label} onClick={() => change({
                members:v.members.filter(m => m.id !== id), leader: v.leader === id ? '' : v.leader,
              })}><Trash2/></button>
            </div>;
          })}
        </>}
        {teams && !routed && <div className="exe-pairs">
          {rules.map(([key, title]) => toggle(key, title))}
          {limit('parallelism')}
          {v.discussion && limit('rounds')}
        </div>}
      </div>}
    </fieldset>}
    <Dialog open={pending?.source === v && !disabled} onOpenChange={open => { if (!open) setPending(undefined); }}>
      <DialogContent className="exe-switch-confirm">
        <DialogTitle>切换到{formats.find(f => f.id === pending?.next.collaboration)?.title}？</DialogTitle>
        <DialogDescription>切换后将移除当前草稿中的 {v.members.length} 个成员及其委派设置。</DialogDescription>
        <div className="dialog-actions">
          <Button onClick={() => setPending(undefined)}>取消</Button>
          <Button variant="default" disabled={disabled} onClick={() => {
            if (pending?.source === v) onChange(pending.next);
            setPending(undefined);
          }}>确认切换</Button>
        </div>
      </DialogContent>
    </Dialog>
    {error && <p role="alert">{error}</p>}
  </fieldset>;
}

export function ExecutionLimits({ value: v = initialExecution(), disabled, onChange, runtime, isolation }: Pick<Props, 'value'|'onChange'|'disabled'|'runtime'|'isolation'>) {
  const limits = ['maxIterations', 'timeoutSeconds', 'maxTokens'] as const;
  const independent = !!runtime && runtime !== 'agentscope';
  const tokenUnsupported = independent || !!v.modelRoles;
  return <div className="exe-limits">
    {limits.map(key => key === 'maxTokens' && tokenUnsupported && v[key] === '' ? null : <label key={key}>{executionLimits[key][2]}
      <input type="number" disabled={disabled || (independent && isolation !== 'execution' && key === 'timeoutSeconds' && v[key] === '')}
        min={executionLimits[key][0]} max={executionLimits[key][1]} step={1} inputMode="numeric" placeholder="默认"
        value={v[key]} onChange={e => onChange({...v, [key]:e.target.value === '' ? '' : e.target.valueAsNumber})}/>
    </label>)}
  </div>;
}

export function ExecutionPreview({ name, value: v = initialExecution(), open, onClose, models = [], modelId, resources }: {
  name: string; value?: ExecutionDraft; open: boolean; onClose: () => void;
  models?: Deployment[]; modelId?: string | null;
  resources?: ExecutionDraft['resources'];
}) {
  const lead = v.members.find(m => m.id === v.leader)?.name || '主智能体';
  const modelName = (id: string) => models.find(m => m.id === id)?.config.model ?? '模型不可用';
  const selected = resources ?? v.resources;
  const roles = roleSummary(v.modelRoles,roleChoices(models));
  return <Dialog open={open} onOpenChange={next => { if (!next) onClose(); }}>
    <DialogContent className="exe-preview">
      <header><DialogTitle>配置预览</DialogTitle>
        <Button aria-label="关闭预览" size="icon" variant="ghost" onClick={onClose}><X/></Button></header>
      <DialogDescription>仅在当前页面预览，未保存到工作台，也不会启动任务。</DialogDescription>
      <dl>
        <div><dt>智能体</dt><dd>{name.trim() || '未命名智能体'}</dd></div>
        {v.modelRoles && <>
          <div><dt>决策模型</dt><dd>{roles.decision}</dd></div>
          <div><dt>编排模型</dt><dd>{roles.orchestration}</dd></div>
        </>}
        <div><dt>执行模型</dt><dd>{modelId ? modelName(modelId) : '使用默认模型'}</dd></div>
        <div><dt>任务执行</dt><dd>{v.mode === 'plan' ? '计划执行 · Plan' : '自主执行 · ReAct'}</dd></div>
        {v.mode === 'plan' && v.modelRoles && <div><dt>执行规则</dt><dd>最多 {Math.min(16,v.steps || 16)} 步</dd></div>}
        {v.mode === 'plan' && !v.modelRoles && <>
          <div><dt>执行规则</dt><dd>最多 {v.steps || 20} 步。调试时，收到工具确认单后可逐项同意或拒绝。</dd></div>
          <div><dt>动态调整</dt><dd>{v.replan ? '最多重新规划 ' + (v.replans === '' ? 3 : v.replans) + ' 次' : '关闭'}</dd></div>
          <div><dt>用户进度</dt><dd>{v.showProgress ? '展示' : '隐藏'}</dd></div>
        </>}
        <div><dt>协作方式</dt><dd>{formats.find(f => f.id === v.collaboration)?.title}</dd></div>
        {v.collaboration !== 'single' && <>
          {v.collaboration === 'teams' && !v.modelRoles && <div><dt>负责人</dt><dd>{lead}分配任务并汇总结果</dd></div>}
          <div><dt>协作成员</dt><dd>{v.members.length ? v.members.map(m =>
            <div className="exe-review-member" key={m.id}><b>{m.name}</b> · {m.deploymentId ? modelName(m.deploymentId) : v.modelRoles ? '使用默认模型' : '沿用入口执行模型'}
              {m.role && <small>{m.role}</small>}</div>) : '待添加'}</dd></div>
          {v.collaboration === 'teams' && !v.modelRoles && <div><dt>团队规则</dt><dd>{rules.filter(([k]) => v[k]).map(([,label]) =>
            <span key={label}><Check/>{label}</span>)}最多并行 {v.parallelism || 4} 项任务{v.discussion && '，最多讨论 ' + (v.rounds || 3) + ' 轮'}</dd></div>}
        </>}
        {selected && <div><dt>关联资源</dt><dd>Skills {selected.skill?.length ?? 0} · MCP {selected.mcp?.length ?? 0}</dd></div>}
        {contextSummary(v) && <div><dt>上下文压缩</dt><dd>{contextSummary(v)}</dd></div>}
        {v.maxIterations !== '' && <div><dt>最大轮次</dt><dd>{v.maxIterations}</dd></div>}
        {v.timeoutSeconds !== '' && <div><dt>超时时间</dt><dd>{v.timeoutSeconds} 秒</dd></div>}
        {v.maxTokens !== '' && <div><dt>Token 上限</dt><dd>{v.maxTokens}</dd></div>}
      </dl>
      <div className="dialog-actions"><Button onClick={onClose}>继续编辑</Button></div>
    </DialogContent>
  </Dialog>;
}
