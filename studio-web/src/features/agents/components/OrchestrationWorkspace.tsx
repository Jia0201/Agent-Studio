import { useEffect, useRef, useState } from 'react';
import { Activity, Cpu, GitBranch, List, Minus, Plus, SlidersHorizontal } from 'lucide-react';
import type { AgentMemberSummary, DataState } from '@/features/agents/types';
import { AgentDataState, AgentSkeleton } from './AgentState';
import { AgentAvatar } from './AgentIconPicker';
import { NameText } from '@/shared/ui/NameText';
import { Tooltip } from '@/shared/ui';
import type { AgentDraftDefinition } from '@/features/agents/types';
import type { Deployment } from '@/shared/api/client';
import { orchestrationLayout, teamTemplateLabels, type TeamTemplate } from '@/features/agents/lib/orchestrationLayout';

export function AgentOrchestrationWorkspace({ state, members, selectedMemberKey, onSelectMember, templateKey = 'single', draftStatus, onConfigureMember, onTrace, mode:controlledMode, onModeChange, compactToolbar=false, showInspector=true, definition, resourceLabels={} }: {
  deployments?: Deployment[];
  resourceLabels?:Record<string,string>;mode?:'graph'|'list'; onModeChange?:(mode:'graph'|'list')=>void; compactToolbar?:boolean; showInspector?:boolean; definition?:AgentDraftDefinition;
  state: DataState;
  members: AgentMemberSummary[];
  selectedMemberKey?: string;
  onSelectMember: (memberKey: string) => void;
  templateKey?: TeamTemplate;
  draftStatus?: string;
  onConfigureMember?: () => void;
  onTrace?: () => void;
}) {
  const [localMode, setLocalMode] = useState<'graph' | 'list'>('graph');
  const mode=controlledMode??localMode;const setMode=(value:'graph'|'list')=>{setLocalMode(value);onModeChange?.(value);};
  const [zoom, setZoom] = useState(100);
  const [availableWidth, setAvailableWidth] = useState(0);
  const viewport = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const element = viewport.current;
    if (!element) return;
    const observer = new ResizeObserver(entries => setAvailableWidth(entries[0].contentRect.width));
    observer.observe(element);
    return () => observer.disconnect();
  }, [mode, state]);
  if (state === 'loading') return <AgentSkeleton rows={5}/>;
  if (state === 'error') return <AgentDataState state="error" title="编排加载失败" description="配置仍保留在服务端，当前页面未能读取成员投影。"/>;
  if (state === 'conflict') return <AgentDataState state="conflict" title="配置保存冲突" description="当前修改未覆盖服务端版本，请重新加载后继续。"/>;
  if (state === 'empty' || members.length === 0) return <AgentDataState state="empty" title="还没有成员" description="添加成员并配置模型后，即可保存和发布智能体。"/>;
  const layout = orchestrationLayout(members, templateKey);
  const scale = Math.max(.8, Math.min(1, (availableWidth || layout.width) / layout.width)) * zoom / 100;
  const selected = members.find(member => member.key === selectedMemberKey) ?? members[0];
  const selectedTools = definition?.members.find(member => member.key === selected.key)?.customToolVersionIds ?? [];
  const teams = definition?.execution?.collaboration === 'teams';
  const strategy = definition?.execution && (definition.execution.mode === 'plan' ? 'Plan' : 'ReAct');
  const relationLabel = templateKey === 'supervisor' ? '允许委派关系' : templateKey === 'parallel' ? '并行汇总关系' : templateKey === 'sequential' ? '顺序执行关系' : '成员配置';
  return <div className="as-orchestration-workspace">
    {!compactToolbar&&<div className="as-toolbar as-orchestration-toolbar">
      <div className="as-segment" role="group" aria-label="编排查看方式">
        <button type="button" aria-pressed={mode === 'graph'} className={mode === 'graph' ? 'is-active' : ''} onClick={() => setMode('graph')}><GitBranch/>关系画布</button>
        <button type="button" aria-pressed={mode === 'list'} className={mode === 'list' ? 'is-active' : ''} onClick={() => setMode('list')}><List/>成员列表</button>
      </div>
      <span className="as-status">{teamTemplateLabels[templateKey]}</span><span className="as-muted">{members.length} 个成员</span><span className="as-toolbar__count">{draftStatus}</span>
      {onTrace && <button type="button" className="as-button as-orchestration-runs" onClick={onTrace}><Activity/>查看运行</button>}
    </div>}
    <div className={`as-orchestration${showInspector?'':' as-orchestration--canvas-only'}`}>
      <section className="as-orchestration__canvas" aria-label="成员编排预览">
        <header className="as-pane-title"><strong>{mode === 'graph' ? relationLabel : '协作成员'}</strong>{strategy && <span className="as-status">{strategy}{teams ? ' · AI Teams' : ''}</span>}<span className="as-toolbar__count"/>{compactToolbar&&<div className="as-preview-views" role="group" aria-label="预览视图"><Tooltip content="关系画布"><button type="button" className="as-icon-button" aria-label="关系画布" aria-pressed={mode==='graph'} onClick={()=>setMode('graph')}><GitBranch/></button></Tooltip><Tooltip content="成员列表"><button type="button" className="as-icon-button" aria-label="成员列表" aria-pressed={mode==='list'} onClick={()=>setMode('list')}><List/></button></Tooltip></div>}{!compactToolbar && onConfigureMember && <button type="button" className="as-button" onClick={onConfigureMember}><SlidersHorizontal/>成员配置</button>}</header>
        {mode === 'graph' ? <div className="as-flow-viewport" ref={viewport} tabIndex={0} aria-label="关系画布，可滚动查看全部成员">
          <div className="as-flow-size" style={{ width: layout.width * scale, height: layout.height * scale }}>
            <div className="as-flow-plane" style={{ width: layout.width, height: layout.height, transform: `scale(${scale})` }}>
              <svg className="as-flow-connectors" width={layout.width} height={layout.height} aria-hidden="true">{layout.edges.map(edge => <g key={`${edge.source}:${edge.target}`}><path className="as-flow-edge" d={edge.path}/><circle cx={edge.x1} cy={edge.y1} r={3}/><circle cx={edge.x2} cy={edge.y2} r={3}/></g>)}</svg>
              {layout.nodes.map(({ member, x, y }) => <button type="button" key={member.key} aria-pressed={member.key === selected.key} className={`as-flow-node${member.key === selected.key ? ' is-active' : ''}`} onClick={() => onSelectMember(member.key)} style={{ left: x, top: y, width: layout.nodeWidth, height: layout.nodeHeight }}>
                <span className="as-flow-node__heading"><span className="as-member-avatar"><AgentAvatar icon={member.icon}/></span><strong><NameText name={member.name}/></strong></span>
                <span className="as-flow-node__role">{templateKey === 'supervisor' && member.key === members[0].key ? (teams ? '团队负责人 · 分配任务与汇总' : '入口 Agent · 按需委派与汇总') : member.role}</span>
                <span className="as-flow-node__model"><Cpu/>{member.modelLabel || '模型待配置'}</span><span className="as-flow-node__resources">{member.skillCount} Skills <span>·</span> {member.mcpCount} MCP{member.toolCount ? ' · '+member.toolCount+' 工具' : ''}</span>
              </button>)}
            </div>
          </div>
          <ul className="sr-only" aria-label="已配置执行关系">{layout.edges.map(edge => <li key={`${edge.source}:${edge.target}`}>{edge.label} · {relationLabel}</li>)}</ul>
        </div> : <div className="as-team-member-list">{members.map(member => <button type="button" key={member.key} aria-pressed={member.key === selected.key} className={member.key === selected.key ? 'is-active' : ''} onClick={() => onSelectMember(member.key)}>
          <span className="as-member-avatar"><AgentAvatar icon={member.icon}/></span><span><strong><NameText name={member.name}/></strong><small>{member.role}</small></span><span className="as-team-member-model">{member.modelLabel || '模型待配置'}<small>{member.skillCount} Skills · {member.mcpCount} MCP{member.toolCount ? ' · '+member.toolCount+' 工具' : ''}</small></span>
        </button>)}</div>}
        <footer className="as-flow-footer"><span className="as-flow-legend">虚线为配置关系，不代表实际调用轨迹</span>{mode === 'graph' && <div className="as-flow-zoom"><button type="button" className="as-icon-button" aria-label="缩小画布" disabled={zoom <= 60} onClick={() => setZoom(value => value - 10)}><Minus/></button><button type="button" className="as-button" aria-label="重置画布缩放" onClick={() => setZoom(100)}>{zoom}%</button><button type="button" className="as-icon-button" aria-label="放大画布" disabled={zoom >= 150} onClick={() => setZoom(value => value + 10)}><Plus/></button></div>}</footer>
      </section>
      {showInspector&&<aside className="as-orchestration-inspector" aria-label="选中成员详情">
        <section className="as-panel as-inspector-card"><p className="as-muted">选中成员</p><header><span className="as-member-avatar"><AgentAvatar icon={selected.icon}/></span><div><strong><NameText name={selected.name}/></strong><span>{selected.role}</span></div></header>
          <dl>
            <div><dt>执行模型</dt><dd>{selected.modelLabel || '待配置'}</dd></div>
            <div><dt>Skills</dt><dd>{selected.skillCount} 个</dd></div>
            <div><dt>工具</dt><dd>{selectedTools.length} 个</dd></div>
            <div><dt>MCP 连接</dt><dd>{selected.mcpCount} 个</dd></div>
          </dl>
          {templateKey === 'supervisor' && <div className="as-member-targets"><strong>允许委派</strong>{selected.allowTargets?.length ? <ul>{selected.allowTargets.map(key => <li key={key}><NameText name={members.find(member => member.key === key)?.name ?? key}/></li>)}</ul> : <p>当前成员未授权委派目标。</p>}</div>}
          {!compactToolbar && onConfigureMember && <button type="button" className="as-button as-configure-member" onClick={onConfigureMember}><SlidersHorizontal/>编辑成员配置</button>}
        </section>
        {definition&&<section className="as-panel as-inspector-card as-preview-configuration"><h4>{selected.key===definition.members[0]?.key?'主智能体描述':'成员描述'}</h4><p className="as-preview-prompt">{definition.members.find(member=>member.key===selected.key)?.systemPrompt||'未配置'}</p><h4>Skills</h4>{definition.members.find(member=>member.key===selected.key)?.skillVersionIds.length?<ul>{definition.members.find(member=>member.key===selected.key)?.skillVersionIds.map(id=><li key={id}><span>{resourceLabels[id]??'已绑定资源（名称未返回）'}</span></li>)}</ul>:<p className="as-muted">未绑定</p>}<h4>工具</h4>{selectedTools.length ? <ul>{selectedTools.map(id => <li key={id}>{resourceLabels[id] ?? '已绑定历史版本'}</li>)}</ul> : <p className="as-muted">未绑定</p>}<h4>MCP</h4>{definition.members.find(member=>member.key===selected.key)?.mcpConnectionIds.length?<ul>{definition.members.find(member=>member.key===selected.key)?.mcpConnectionIds.map(id=><li key={id}><span>{resourceLabels[id]??'已绑定资源（名称未返回）'}</span></li>)}</ul>:<p className="as-muted">未绑定</p>}</section>}

      </aside>}
    </div>
  </div>;
}
