import type { ReactNode } from 'react';
import { ChevronLeft } from 'lucide-react';
import { NameText } from '../../NameText';
import { Tooltip } from '../../../workbench-ui';
import type { FeatureAction } from './types';

export type AgentSection = { id: string; label: string; disabled?: boolean };

export function AgentWorkspaceShell({ title, eyebrow, sections, activeSection, onSectionChange, actions = [], leading, toolbar, status, inspector, children }: {
  title: string; toolbar?:ReactNode; status?:ReactNode;
  eyebrow?: string;
  sections?: AgentSection[];
  activeSection?: string;
  onSectionChange?: (id: string) => void;
  actions?: FeatureAction[];
  leading?: ReactNode;
  inspector?: ReactNode;
  children: ReactNode;
}) {
  return <section className={`agent-studio-feature${sections ? ' agent-studio-feature--tabs' : ''}`}>
    <header className="as-header">
      <div className="as-header__identity">{leading}{eyebrow && <span>{eyebrow}</span>}<h1><NameText name={title}/></h1>{status}</div>
      <div className="as-header__actions">{toolbar}{actions.map(action => <Tooltip key={action.label} content={action.label}><button type="button" aria-label={action.label} className={`as-button as-button--${action.kind ?? 'secondary'}`} onClick={action.onClick} disabled={action.disabled}>{action.icon}{action.label}</button></Tooltip>)}</div>
    </header>
    {sections && <nav className="as-tabs" aria-label={`${title}功能`}>
      {sections.map(section => <button key={section.id} type="button" aria-current={section.id === activeSection ? 'page' : undefined} disabled={section.disabled} onClick={() => onSectionChange?.(section.id)}>{section.label}</button>)}
    </nav>}
    <div className={`as-workspace${inspector ? ' as-workspace--inspector' : ''}`}>
      <main className="as-workspace__main">{children}</main>
      {inspector && <aside className="as-inspector" aria-label="详情检查器"><div className="as-inspector__mobile-label"><ChevronLeft aria-hidden="true"/>详情</div>{inspector}</aside>}
    </div>
  </section>;
}
