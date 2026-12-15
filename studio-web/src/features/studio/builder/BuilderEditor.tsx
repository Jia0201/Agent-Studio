import { useState } from 'react';
import { BookOpenText, Brain, Check, ChevronRight, Copy, FileCode2, Plug, TextAlignStart } from 'lucide-react';
import { useQuery } from '@tanstack/react-query';
import { api, errorText, type Deployment } from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { Button, Input, Select, Tooltip } from '@/shared/ui';
import { PromptFieldButton } from '@/features/prompts/PromptFieldButton';
import { ExecutionLimits, ExecutionSettings } from '@/features/agents/creation/ExecutionSettings';
import type { useAgentResources } from '@/features/agents/components/ResourceBinding';
import { resourceFields, resourceId, type Draft } from './session';

const tabs = { config: 'Agent 配置', skill: 'Skills', mcp: 'MCP', knowledge: '知识库', memory: '记忆' };
const resources = ['skill', 'mcp', 'memory'] as const;
const icons = { skill: FileCode2, mcp: Plug, memory: Brain };
type Tab = keyof typeof tabs;

export function BuilderEditor({ draft, onEdit, models, availableIds, query, locked, onKnowledge }: {
  draft: Draft; onEdit: (value: Draft) => void; models: Deployment[]; availableIds?: string[];
  query: ReturnType<typeof useAgentResources>; locked: boolean; onKnowledge: () => void;
}) {
  const [tab, setTab] = useState<Tab>('config');
  const [copied, setCopied] = useState('');
  const deployments = useQuery({queryKey:['deployments'],queryFn:({signal})=>api<Deployment[]>('/deployments',{signal})});
  const choices = (deployments.data ?? models).filter(m => m.config.capabilities.operations.includes('chat') && (!availableIds || availableIds.includes(m.id)));
  const patch = (change: Partial<Draft>) => onEdit({ ...draft, ...change });
  const catalog = query.data ?? [];
  const count = (key: Tab) => key === 'config' || key === 'knowledge' ? 0 : draft[resourceFields[key]].length;
  function resourcePanel(kind: typeof resources[number]) {
    const field = resourceFields[kind];
    const selected = draft[field];
    const rows = catalog.filter(r => r.type === kind);
    const missing = selected.filter(id => !rows.some(r => resourceId(r) === id));
    const Icon = icons[kind];
    const description = {
      skill: '选择 Agent 可以使用的技能版本。',
      mcp: '选择要关联的 MCP 连接。编辑草稿不会调用工具。',
      memory: '选择可供此 Agent 使用的记忆资源。',
    };
    return <section className="ab-catalog">
      <h3><Icon/>{tabs[kind]}<span>已关联 {selected.length} 项</span></h3>
      <p>{description[kind]}</p>
      {query.isPending ? <p role="status">正在读取资源…</p> : query.isError ?
        <p role="alert">{errorText(query.error)} <Button size="sm" onClick={() => void query.refetch()}>重试</Button></p>
        : !rows.length && <div className="ab-empty">当前空间暂无可用资源</div>}
      {rows.map(r => {
        const id = resourceId(r), checked = selected.includes(id);
        return <label key={id}><Icon/><span>{r.name}<small>版本 {r.currentRevision}</small></span>
          <input type="checkbox" checked={checked} disabled={locked || (!checked && selected.length >= (kind === 'memory' ? 8 : 32))}
            onChange={() => patch({ [field]: checked ? selected.filter(v => v !== id) : [...selected, id] })}/>
        </label>;
      })}
      {!query.isPending && !query.isError && !!missing.length && <p role="alert">有 {missing.length} 个引用已不可用。
        <Button disabled={locked} onClick={() => patch({ [field]: selected.filter(id => !missing.includes(id)) })}>移除不可用引用</Button>
      </p>}
    </section>;
  }
  return <section className="ab-panel ab-editor" aria-label="Agent 创建配置">
    <nav className="ab-tabs" aria-label="配置分类">
      {(Object.keys(tabs) as Tab[]).map(key => <button key={key} aria-pressed={tab === key} onClick={() => setTab(key)}>
        {tabs[key]}{count(key) > 0 && <small>{count(key)}</small>}
      </button>)}
    </nav>
    <div className="ab-editor-body" key={tab}>
      {tab === 'config' ? <>
        <div className="ab-fields">
          <label>Agent 名称<Input aria-label="Agent 名称" placeholder="填写 Agent 名称" maxLength={80}
            disabled={locked} value={draft.name} onChange={e => patch({ name:e.target.value })}/></label>
          <div><span>模型连接</span>
            <Select aria-label="首页 Agent 模型连接" disabled={locked} value={draft.deploymentId ?? ''}
              onValueChange={value => patch({deploymentId:value || null})}>
              <option value="">{deployments.isPending ? '正在读取模型…' : choices.length ? '选择对话模型' : '暂无可用对话模型'}</option>
              {choices.map(m => <option key={m.id} value={m.id}>{chatModelLabel(m.name, m.config.model)}</option>)}
              {draft.deploymentId && !choices.some(m => m.id === draft.deploymentId) && <option value={draft.deploymentId}>原模型暂不可用</option>}
            </Select>
          </div>
        </div>
        {deployments.isError && <p role="alert">{errorText(deployments.error)} <button onClick={() => void deployments.refetch()}>重试</button></p>}
        <div className="ab-prompt-label">
          <TextAlignStart/><label htmlFor="builder-prompt">系统提示词</label>
          <span>{draft.systemPrompt.length} / 32000</span>
          <PromptFieldButton operation="agent" value={draft.systemPrompt} onChange={systemPrompt => patch({systemPrompt})} disabled={locked} targetId="builder-prompt"/>
          <Tooltip content={copied || '复制提示词'}>
            <button className="ab-icon" aria-label={copied || '复制提示词'} disabled={!draft.systemPrompt} onClick={async () => {
              try { await navigator.clipboard.writeText(draft.systemPrompt); setCopied('已复制'); }
              catch { setCopied('请手动复制'); }
              setTimeout(() => setCopied(''), 1700);
            }}>{copied === '已复制' ? <Check/> : <Copy/>}</button>
          </Tooltip>
        </div>
        <textarea id="builder-prompt" className="ab-prompt" aria-label="Agent 系统提示词" maxLength={32000}
          disabled={locked} placeholder="描述角色、业务目标和工作要求" value={draft.systemPrompt}
          onChange={e => patch({ systemPrompt:e.target.value })}/>
        <ExecutionSettings value={draft.execution} onChange={execution => patch({ execution })}
          models={choices} disabled={locked}/>
        <details className="ab-execution-more">
          <summary>执行限制</summary>
          <ExecutionLimits disabled={locked} value={draft.execution} onChange={execution => patch({execution})}/>
        </details>
        <div className="ab-shortcuts">
          {resources.map(kind => {
            const Icon = icons[kind];
            const names = catalog.filter(r => r.type === kind && draft[resourceFields[kind]].includes(resourceId(r))).map(r => r.name);
            return <button key={kind} onClick={() => setTab(kind)}>
              <span><Icon/>{tabs[kind]}<ChevronRight/></span>
              <small>{count(kind) ? names.join('、') || '已关联 ' + count(kind) + ' 项' : '选择' + ({skill:'技能', mcp:'工具连接', memory:'记忆资源'})[kind]}</small>
            </button>;
          })}
        </div>
      </> : tab === 'knowledge' ? <div className="ab-catalog">
        <h3><BookOpenText/>知识库</h3>
        <p>当前草稿暂不支持直接绑定知识库。可前往知识服务查看空间内的知识库。</p>
        <Button onClick={onKnowledge}>查看知识服务<ChevronRight/></Button>
      </div> : resourcePanel(tab)}
    </div>
  </section>;
}
