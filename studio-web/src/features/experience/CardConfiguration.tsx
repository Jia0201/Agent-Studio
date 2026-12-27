import { ChevronDown, Code2, Database, LayoutGrid, Rows3, SlidersHorizontal } from 'lucide-react';
import type { A2uiCardDesign } from '@agent-studio/contracts/a2ui';
import { ErrorMessage, Field, Input, Textarea } from '@/shared/ui';
import { arrangeCard, draftPreview, editVisualData } from './cardDraft';
import { VisualDataFields } from './VisualDataFields';
import { CardStyleEditor } from './CardStyleEditor';
import { DesignControls } from './CardDesignControls';
import { blankSheet, ManualFields } from './ManualCard';
import type { Draft } from './hooks/useCardConversation';

export function CardConfiguration({ draft, preview, sample, boundData, invalid, primary, allowAction,
  locked, picked, patch, onDesign, clearDesign }: {
  draft: Draft; preview: ReturnType<typeof draftPreview>; sample: string; boundData?: string; invalid?: string;
  primary: string; allowAction: boolean; locked: boolean; picked?: {id: string};
  patch: (patch: Partial<Draft>) => void; onDesign: (patch: A2uiCardDesign) => void; clearDesign: () => void;
}) {
  const hasCard = !!preview.content.trim();
  const sheet = draft.sheet;
  const info = <>
    <Field label="卡片名称"><Input aria-label="卡片名称" maxLength={64} value={draft.name}
      onChange={e => patch({ name: e.target.value })} placeholder="请输入卡片名称" /></Field>
    <Field label="适用场景">
      <Textarea aria-label="适用场景" className="cd-scenario" placeholder="何时使用这张卡片（可选）" value={draft.description} maxLength={500} rows={1}
        onChange={e => patch({ description: e.target.value })} />
    </Field>
  </>;
  return <section className="cd-config" aria-label="卡片自定义配置">
    <header className="cd-panel-head"><strong><SlidersHorizontal />自定义配置</strong></header>
    <div className="cd-settings">
      <fieldset disabled={locked} className="cd-info" inert={locked}>
        {info}
        {(sheet || !hasCard) ? <ManualFields sheet={sheet ?? blankSheet()} design={preview.design}
          allowAction={allowAction} onChange={value => patch({ sheet: value })} />
          : boundData !== undefined && <details className="cd-disclosure">
            <summary><Database />卡片数据 <small>JSON</small><ChevronDown /></summary>
            <Textarea aria-label="卡片数据 JSON" rows={6} className="a2ui-code-input" spellCheck={false}
              value={boundData} onChange={event => patch({ dataText: event.target.value })} />
          </details>}
        {hasCard && !preview.error && <CardStyleEditor design={preview.design} messages={preview.messages} picked={picked}
          onArrange={sheet || preview.needsLayout ? undefined :
            (id, change) => patch({ a2uiJsonl: arrangeCard(draft.a2uiJsonl, id, change) })}
          onChange={styles => onDesign({ styles })} />}
        <details className="cd-disclosure cd-presets">
          <summary><LayoutGrid />配色与布局<ChevronDown /></summary>
          <div>
            <DesignControls design={preview.design} primary={primary}
              onChange={onDesign} />
          </div>
        </details>
        {hasCard && preview.needsLayout && <span className="cd-layout-note">此布局需调整组件结构。可用 AI 助手生成，或选回原布局继续手动编辑。</span>}
        {hasCard && !sheet && preview.design.visual && !preview.error && (
          <details className="cd-disclosure cd-copy">
            <summary><Rows3 />卡头文案<ChevronDown /></summary>
            {([['label', '标题', 24], ['value', '重点内容', 40], ['detail', '补充说明', 60]] as const).map(([key, label, max]) => (
              <Field label={label} key={key}>
                <Input aria-label={label} maxLength={max} value={preview.data?.[key] ?? ''}
                  onChange={e => patch({ a2uiJsonl: editVisualData(draft.a2uiJsonl, { [key]: e.target.value }) })} />
              </Field>
            ))}
          </details>
        )}
        {hasCard && !sheet && !preview.error && <VisualDataFields kind={preview.design.visual} data={preview.data}
          onChange={values => patch({ a2uiJsonl: editVisualData(draft.a2uiJsonl, values) })} />}
        {hasCard && !sheet && preview.visualHint && <span className="cd-layout-note">{preview.visualHint}</span>}
        {!sheet && <details className="cd-disclosure">
          <summary><Database />数据样例 <small>{draft.sample.trim() ? 'JSON' : '可选'}</small><ChevronDown /></summary>
          <p>生成时会将样例发给所选模型，发布时空间成员可见。请先脱敏。修改样例后需重新生成才能更新卡片内容。</p>
          <Textarea aria-label="业务样例 JSON" className="a2ui-code-input" rows={5}
            value={draft.sample} placeholder='{"sales": 12800, "growth": "12%"}'
            spellCheck={false} onChange={e => patch({ sample: e.target.value })} />
        </details>}
        {sheet?.rows.some(row => row.label) && <ErrorMessage message={invalid} />}
        {preview.blocked && <p role="alert">有组件未在当前空间启用，请让助手调整或修改源码。</p>}
        <details className="cd-disclosure">
          <summary><Code2 />A2UI 源码 <small>{preview.messages.length} 条消息</small><ChevronDown /></summary>
          <Textarea aria-label="A2UI JSONL 编辑器" rows={8} className="a2ui-code-input"
            value={preview.content} spellCheck={false} maxLength={65536}
            onChange={e => { patch({ a2uiJsonl: e.target.value, sheet: undefined, dataText: undefined, sample }); clearDesign(); }} />
        </details>
      </fieldset>
    </div>
  </section>;
}
