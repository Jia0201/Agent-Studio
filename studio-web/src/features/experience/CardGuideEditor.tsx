import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  ArrowLeft, LayoutTemplate, Pencil, Check, ChevronDown, Code2, Columns2, Database,
  LayoutGrid, Monitor, MousePointerClick, Rows3, Save, Smartphone, Sparkles, Undo2, WandSparkles,
} from 'lucide-react';
import {
  A2UI_CARD_CATEGORIES, A2UI_CARD_CATEGORY_LABELS, A2UI_DEMO_PRESETS,
  a2uiCardGuideSchema, a2uiGenerateCardRequestSchema, formatA2uiUserAction, parseA2uiMessages,
  type A2uiCardCategory, type A2uiCardDesign, type A2uiCardGuide,
  type A2uiGenerateCardRequest, type A2uiWorkspaceSettings,
} from '@agent-studio/contracts/a2ui';
import { cardArtwork } from '@agent-studio/contracts/a2ui-visual';
import { Button, ErrorMessage, Field, Input, Select, Textarea } from '@/shared/ui';
import { A2uiSurfaceBlock } from '@/shared/ui/A2uiMessage';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { chatModelLabel, modelDefaultQuery } from '@/shared/api/modelDefault';
import { generateA2uiCard, readA2uiCardGeneration } from '@/shared/api/a2uiApi';
import { ApiError, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { cardError, cardDesign, draftPreview, editBoundData, editVisualData, initialCard, parseSample } from './cardDraft';
import { VisualDataFields } from './VisualDataFields';
import { CardTemplates } from './CardTemplates';
import { blankSheet, compileSheet, ManualFields, readSheet, type Sheet } from './ManualCard';
import './styles/card-designer.css';

const palettes = [
  ['海蓝', '#2456c9', '#19b3ae'],
  ['松绿', '#087963', '#7fb85c'],
  ['紫藤', '#6745ac', '#dd7493'],
  ['暖橙', '#c3501b', '#efa635'],
  ['墨色', '#263349', '#8996ab'],
] as const;
const visuals = [
  ['delivery', '配送', '#2563eb', '#2da8ef'],
  ['receipt', '凭证', '#087963', '#38b790'],
  ['trend', '趋势', '#6745ac', '#ea795d'],
  ['spotlight', '聚焦', '#4338a8', '#da7983'],
  ['calendar', '日程', '#4661d3', '#5caff8'],
  ['ticket', '票券', '#c65328', '#ffbb62'],
  ['profile', '名片', '#8655c9', '#ec9bdf'],
  ['progress', '进度', '#1b7988', '#36a2cb'],
  ['bars', '柱图', '#3b55a5', '#0cabc2'],
  ['notice', '提醒', '#ba5c14', '#ffbe52'],
  ['plain', '简洁', '#526072', '#9cabc5'],
] as const;
const layouts = [
  [undefined, '自动', WandSparkles],
  ['stack', '纵向', Rows3],
  ['split', '双栏', Columns2],
  ['metrics', '多指标', LayoutGrid],
] as const;
const ratios = [30, 40, 50, 60, 70] as const;

function DesignControls({ design, primary, onChange }: {
  design: A2uiCardDesign;
  primary: string;
  onChange: (patch: A2uiCardDesign) => void;
}) {
  const color = design.primaryColor ?? primary;
  const accent = design.accentColor ?? color;
  return (
    <>
      <div className="cd-section-heading">
        <strong>卡片配色</strong>
        <button type="button" onClick={() => onChange({ primaryColor: undefined, accentColor: undefined })}>
          跟随空间
        </button>
      </div>
      <div className="cd-colors">
        <div className="cd-palette" aria-label="推荐配色">
          {palettes.map(([label, main, second]) => (
            <button type="button" key={label} title={label} aria-label={label}
              aria-pressed={color === main && accent === second}
              style={{ background: `linear-gradient(135deg, ${main} 60%, ${second} 60%)` }}
              onClick={() => onChange({ primaryColor: main, accentColor: second })} />
          ))}
        </div>
        <div className="cd-custom-colors">
          {([['primaryColor', '主色', color], ['accentColor', '辅色', accent]] as const).map(([key, label, value]) => (
            <label key={key} title={value}>
              <input type="color" aria-label={label} value={value} onChange={e => onChange({ [key]: e.target.value })} />
              {label}
            </label>
          ))}
        </div>
      </div>
      <div className="cd-section-heading">
        <strong>视觉样式</strong>
        <button type="button" aria-pressed={!design.visual} onClick={() => onChange({ visual: undefined })}>
          {!design.visual && <Check />}助手选择
        </button>
      </div>
      <div className="cd-visuals">
        {visuals.map(([kind, label, base, second]) => (
          <button key={kind} type="button" aria-pressed={kind === design.visual} onClick={() => onChange({ visual: kind })}>
            <span data-kind={kind} aria-hidden="true"
              style={kind === 'trend' || kind === 'plain' || kind === 'progress' || kind === 'bars' ? undefined : { backgroundImage: cardArtwork(kind, base, second) }}>
              {kind === 'bars' && <svg width="48" height="32" viewBox="0 0 48 32" fill="#829cf5">
                <rect x="3" y="15" width="8" height="15" rx="2"/><rect x="14" y="5" width="8" height="25" rx="2"/>
                <rect x="25" y="11" width="8" height="19" rx="2"/><rect x="36" y="2" width="8" height="28" rx="2" fill="#6be3da"/>
              </svg>}
              {kind === 'progress' && <svg width="52" height="26" viewBox="0 0 52 26" fill="#168776">
                <rect x="2" y="5" width="48" height="6" rx="3" fill="#bdded5"/><rect x="2" y="5" width="33" height="6" rx="3"/>
                {[5,19,33,47].map(x => <circle key={x} cx={x} cy="19" r="3" opacity={x > 33 ? .2 : 1} />)}
              </svg>}
              {kind === 'trend' && <svg width="56" height="30" viewBox="0 0 56 30">
                <path d="M0 24C9 25 9 9 19 15S31 16 36 10S45 16 56 3V30H0Z" fill="#ffb799" opacity=".28"/>
                <path d="M0 24C9 25 9 9 19 15S31 16 36 10S45 16 56 3" fill="none" stroke="#ffb799" strokeWidth="2"/>
              </svg>}
            </span>
            {label}
          </button>
        ))}
      </div>
      <strong>数据布局</strong>
      <div className="cd-layouts">
        {layouts.map(([layout, label, Icon]) => (
          <button type="button" key={label} aria-pressed={layout === design.layout}
            onClick={() => onChange({ layout, leftPercent: layout === 'split' ? design.leftPercent ?? 50 : undefined })}>
            <Icon />{label}
          </button>
        ))}
      </div>
      {design.layout === 'split' && (
        <div className="cd-ratios" aria-label="左右数据比例">
          <span>左右比例</span>
          {ratios.map(leftPercent => (
            <button key={leftPercent} type="button" aria-pressed={leftPercent === (design.leftPercent ?? 50)}
              onClick={() => onChange({ layout: 'split', leftPercent })}>
              {leftPercent / 10}∶{(100 - leftPercent) / 10}
            </button>
          ))}
        </div>
      )}
    </>
  );
}

function Preview({ preview, theme, generating, onTemplates }: {
  preview: ReturnType<typeof draftPreview>;
  theme: A2uiWorkspaceSettings;
  generating: boolean;
  onTemplates: () => void;
}) {
  const [narrow, setNarrow] = useState(false);
  const [events, setEvents] = useState<string[]>([]);
  useEffect(() => setEvents([]), [preview.content]);
  const { messages, error, design, needsLayout } = preview;
  const example = useMemo(() => {
    if (messages.length || error) return;
    const preset = A2UI_DEMO_PRESETS.find(p =>
      design.visual && cardDesign(parseA2uiMessages(p.jsonl)).visual === design.visual
    ) ?? A2UI_DEMO_PRESETS[design.layout === 'metrics' ? 2 : 0];
    const overrides = Object.fromEntries(Object.entries(design).filter(([, value]) => value !== undefined));
    return draftPreview(preset.jsonl, overrides, theme.allowedComponents);
  }, [messages, error, design, theme.allowedComponents]);
  return (
    <aside className="cd-preview">
      <header>
        <strong>实时预览</strong>
        <div className="cd-view-toggle">
          <button type="button" aria-label="宽屏预览" aria-pressed={!narrow} onClick={() => setNarrow(false)}><Monitor />宽屏</button>
          <button type="button" aria-label="窄屏预览" aria-pressed={narrow} onClick={() => setNarrow(true)}><Smartphone />窄屏</button>
        </div>
      </header>
      <div className="cd-stage" data-narrow={narrow}>
        {generating && <span role="status" className="cd-generating">助手正在设计卡片…</span>}
        {error ? <ErrorMessage message={error} /> : messages.length ? (
          <div className="cd-surface">
            <A2uiSurfaceBlock messages={messages} themeSettings={theme}
              onAction={action => setEvents(old => [formatA2uiUserAction(action), ...old.slice(0, 7)])} />
            {needsLayout && <p>当前预览保留原有结构，生成后会应用新布局。</p>}
          </div>
        ) : (
          <div className="cd-blank">
            <div className="cd-demo-heading"><span>样式示例</span>生成后将替换为你的卡片</div>
            {example && !example.blocked ? (
              <div inert className="cd-sample-card">
                <A2uiSurfaceBlock themeSettings={theme} messages={example.messages} />
              </div>
            ) : <strong>描述你想要的卡片</strong>}
            <Button className="cd-use-template" disabled={generating} onClick={onTemplates}><LayoutTemplate />从模板开始</Button>
          </div>
        )}
      </div>
      <details className="cd-log" open={events.length > 0}>
        <summary><MousePointerClick />交互记录 <small>{events.length}</small><ChevronDown /></summary>
        {!events.length ? <p>在预览中点击按钮，查看会发给智能体的内容。这里只做模拟。</p> : (
          <div>
            <button type="button" onClick={() => setEvents([])}>清空记录</button>
            {events.map((event, i) => <pre key={i}>{event}</pre>)}
          </div>
        )}
      </details>
    </aside>
  );
}

type Draft = Omit<A2uiCardGuide, 'sampleData'> & { sample: string; sheet?: Sheet; dataText?: string };
function draftFrom({ sampleData, ...guide }: A2uiCardGuide): Draft {
  return { ...guide, sheet: readSheet(guide.a2uiJsonl, guide.name), sample: Object.keys(sampleData).length ? JSON.stringify(sampleData, null, 2) : '' };
}

export function CardGuideEditor({ actor, initial, manual, revision, theme, onSave, onHref, busy, error }: {
  actor?: Actor;
  initial: A2uiCardGuide;
  manual?: boolean;
  revision?: number;
  theme: A2uiWorkspaceSettings;
  onSave: (doc: A2uiCardGuide, revision?: number) => Promise<boolean>;
  onHref: (href: string) => void;
  busy: boolean;
  error: string;
}) {
  const [base] = useState(() => {
    const draft = draftFrom(initial);
    if (manual && !initial.a2uiJsonl) draft.sheet = blankSheet();
    return { draft, revision };
  });
  const [isManual, setManual] = useState(Boolean(manual || base.draft.sheet));
  const [showTemplates, setShowTemplates] = useState(false);
  const [draft, setDraft] = useState(base.draft);
  const [changes, setChanges] = useState<A2uiCardDesign>({});
  const [instruction, setInstruction] = useState('');
  const [undo, setUndo] = useState<{draft: Draft; changes: A2uiCardDesign; instruction: string; manual: boolean; template?: boolean}>();
  const [notice, setNotice] = useState('');
  const [warning, setWarning] = useState('');
  const [mobilePreview, setMobilePreview] = useState(false);
  const [saved, setSaved] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [selection, setSelection] = useState('');
  const request = useRef<AbortController | null>(null);
  const [uncertain, setUncertain] = useState<{key: string; body: A2uiGenerateCardRequest}>();
  const modelQuery = modelDefaultQuery(actor);
  const models = useQuery({ ...modelQuery, enabled: !isManual && !!actor });
  const choices = models.data?.models ?? [];
  const selected = selection || models.data?.deploymentId || (choices.length === 1 ? choices[0].id : '');
  const available = choices.some(item => item.id === selected);
  const sheet = draft.sheet;
  const compiled = useMemo(() => sheet ? compileSheet(sheet, draft.name, {
    ...cardDesign(parseA2uiMessages(draft.a2uiJsonl)), ...changes,
  }) : undefined, [sheet, draft.name, draft.a2uiJsonl, changes]);
  const bound = useMemo(() => editBoundData(draft.a2uiJsonl, draft.dataText), [draft.a2uiJsonl, draft.dataText]);
  const source = compiled?.jsonl ?? bound.jsonl;
  const preview = useMemo(() => draftPreview(source, compiled ? {} : changes, theme.allowedComponents),
    [source, compiled, changes, theme.allowedComponents]);
  const sample = useMemo(() => compiled ? { data: compiled.data, error: '' } : parseSample(draft.sample), [draft.sample, compiled]);
  const hasCard = Boolean(source.trim());
  const formError = compiled?.invalid || bound.error || sample.error;
  const visibleError = warning || bound.error || sample.error || error;
  const locked = busy || generating;
  const guard = useNavigationGuard(!saved && Boolean(generating || instruction || Object.keys(changes).length ||
    JSON.stringify(draft) !== JSON.stringify(base.draft)), {
      title: '离开卡片设计？', description: '离开将丢弃本次未保存的卡片内容和修改要求。',
    });
  useEffect(() => { if (saved) onHref('/cards'); }, [saved, onHref]);
  useEffect(() => () => request.current?.abort(), []);
  const patch = (value: Partial<Draft>) => {
    setDraft(old => ({ ...old, ...value }));
    setWarning('');
    setNotice('');
  };

  async function generate() {
    if (request.current || locked) return;
    if (!draft.description.trim() && !draft.name.trim()) return setWarning('请描述卡片的使用场景和要展示的数据。');
    if (formError || preview.error) return setWarning('请先修正样例或卡片源码。');
    const parsed = a2uiGenerateCardRequestSchema.safeParse({
      deploymentId: selected, category: draft.category, name: draft.name.trim() || undefined,
      scenario: draft.description.trim() || draft.name, sampleData: compiled || draft.sample.trim() ? sample.data : undefined,
      currentJsonl: hasCard ? preview.content : undefined,
      instruction: hasCard ? instruction.trim() || undefined : undefined,
      design: Object.keys(changes).length ? changes : undefined,
    });
    if (!parsed.success) return setWarning('请检查模型、设计要求和数据样例。');
    if (uncertain && JSON.stringify(parsed.data) !== JSON.stringify(uncertain.body))
      return setWarning('上次生成结果尚未确认，请先恢复上次输入核对，或明确放弃核对。');
    const key = uncertain?.key ?? clientUuid();
    const controller = new AbortController();
    request.current = controller;
    setGenerating(true);
    setWarning('');
    setNotice('');
    try {
      const result = uncertain
        ? await readA2uiCardGeneration(key, controller.signal)
        : await generateA2uiCard(parsed.data, key, controller.signal);
      if (controller.signal.aborted) return;
      setUncertain(undefined);
      const jsonl = result?.a2uiJsonl;
      if (typeof jsonl !== 'string' || !jsonl.trim() || jsonl.length > 65536)
        return setWarning('助手返回的卡片内容无效，已保留原稿。');
      const next = draftPreview(jsonl, {}, theme.allowedComponents);
      if (next.error || next.blocked)
        return setWarning((next.error || '卡片包含未启用的组件。') + ' 已保留原稿。');
      setUndo({ draft, changes, instruction, manual: isManual });
      const subject = draft.description.trim().split(/[，。！？、\n]/)[0];
      const name = draft.name.trim() || (subject || draft.description.trim()).slice(0, 24);
      setDraft({ ...draft, a2uiJsonl: jsonl, name, dataText: undefined, sheet: undefined,
        sample: compiled ? JSON.stringify(compiled.data, null, 2) : draft.sample });
      setMobilePreview(true);
      setInstruction('');
      setChanges({});
      setNotice(hasCard ? '已更新预览，可继续调整。' : '已生成草稿，可继续调整。');
    } catch (cause) {
      if (controller.signal.aborted) return;
      if (uncertain && cause instanceof ApiError && cause.code === 'A2UI_GENERATION_NOT_FOUND') {
        setWarning('暂未查到回执。请稍后再次核对，系统不会自动重新生成。');
      } else if (!(cause instanceof ApiError) || cause.code === 'BUILDER_DELIVERY_RESULT_UNKNOWN' || (!cause.code && cause.status >= 500)) {
        setUncertain({ key, body: parsed.data });
        setWarning('生成结果尚未确认。可使用原请求核对，系统不会自动重新生成。');
      } else {
        setUncertain(undefined);
        setWarning(cardError(cause));
      }
    } finally {
      request.current = null;
      setGenerating(false);
    }
  }

  async function save() {
    if (locked) return;
    if (formError || !sample.data || preview.error || preview.blocked || preview.needsLayout) {
      setMobilePreview(false);
      setWarning(formError || preview.error || '请先处理组件或布局问题。');
      return;
    }
    const fields = { name: draft.name, category: draft.category, description: draft.description.trim() || draft.name };
    const parsed = a2uiCardGuideSchema.safeParse({ ...fields, a2uiJsonl: preview.content, sampleData: sample.data });
    if (!parsed.success) {
      setMobilePreview(false);
      return setWarning(parsed.error.issues[0].message);
    }
    setWarning('');
    if (await onSave(parsed.data, base.revision)) setSaved(true);
    else setMobilePreview(false);
  }

  const info = <>
    <div className="a2ui-form-row">
      <Field label="卡片名称"><Input aria-label="卡片名称" maxLength={64} value={draft.name}
        onChange={e => patch({ name: e.target.value })} placeholder="请输入卡片名称" /></Field>
      <Field label="业务分类"><Select aria-label="业务分类" value={draft.category} disabled={locked}
        onValueChange={value => patch({ category: value as A2uiCardCategory })}>
        {A2UI_CARD_CATEGORIES.map(key => <option key={key} value={key}>{A2UI_CARD_CATEGORY_LABELS[key]}</option>)}
      </Select></Field>
    </div>
    {hasCard && <Field label="适用场景">
      <Textarea aria-label="适用场景" placeholder="可选，说明在什么场景下使用" value={draft.description} maxLength={500} rows={2}
        onChange={e => patch({ description: e.target.value })} />
    </Field>}
  </>;
  function switchMode(next: boolean) {
    if (next && !hasCard) patch({ sheet: blankSheet() });
    if (!next && sheet && !draft.a2uiJsonl && !sheet.rows.some(row => row.label || row.example) && !sheet.action) {
      patch({ sheet: undefined });
    }
    setManual(next);
  }
  return (
    <section className="studio-directory a2ui-editor-page">
      {guard}
      {showTemplates && <CardTemplates theme={theme} replacing={!!draft.a2uiJsonl || !!sheet?.rows.some(row => row.label || row.example)}
        onClose={() => setShowTemplates(false)} onSelect={preset => {
          setUndo({ draft, changes, instruction, manual: isManual, template: true });
          const next = draftFrom(initialCard(preset));
          setDraft({ ...next, name: draft.name.trim() || next.name });
          setChanges({});
          setInstruction(instruction || (!hasCard ? draft.description : ''));
          setMobilePreview(false);
          setShowTemplates(false);
          setWarning('');
          setNotice('已应用模板，可继续修改。');
        }} />}
      <div className="studio-content-toolbar cd-toolbar">
        <Button variant="ghost" onClick={() => onHref('/cards')} disabled={busy}><ArrowLeft />卡片库</Button>
        <strong>{base.revision ? '编辑卡片' : '新建卡片'}</strong>
        {base.revision && <small>v{base.revision}</small>}
        <span className="studio-toolbar-spacer" />
        <Button variant="ghost" disabled={locked || !!uncertain} onClick={() => setShowTemplates(true)}>
          <LayoutTemplate />选择模板
        </Button>
        {undo && <Button variant="ghost" disabled={locked} onClick={() => {
          setDraft(undo.draft); setChanges(undo.changes); setInstruction(undo.instruction);
          setManual(undo.manual); setUndo(undefined); setWarning(''); setUncertain(undefined); setNotice('已恢复之前的内容。');
        }}><Undo2 />{undo.template ? '撤回模板' : '撤回生成'}</Button>}
        <Button variant="default" loading={busy} loadingLabel="保存中…"
          disabled={locked || !hasCard || !!preview.error || preview.blocked || preview.needsLayout || !!sample.error}
          title="先保存为个人草稿，回到卡片库后可发布到当前空间"
          onClick={() => void save()}><Save />{base.revision ? '保存草稿' : '创建卡片'}</Button>
      </div>
      {visibleError && <div className="cd-save-error"><ErrorMessage message={visibleError} /></div>}
      <div className="cd-view-toggle cd-mobile-mode">
        <button type="button" aria-pressed={!mobilePreview} onClick={() => setMobilePreview(false)}>编辑</button>
        <button type="button" aria-pressed={mobilePreview} onClick={() => setMobilePreview(true)}>预览</button>
      </div>
      <div className="cd-workspace" data-preview={mobilePreview}>
        <fieldset disabled={locked} className="cd-settings">
          <div className="cd-assistant">
            <div className="cd-view-toggle cd-method">
              <button aria-pressed={isManual} onClick={() => switchMode(true)}><Pencil />手动编辑</button>
              <button aria-pressed={!isManual} onClick={() => switchMode(false)}><Sparkles />AI 助手</button>
            </div>
            <span className="cd-draft-note">保存为个人草稿后，可在卡片库发布到当前空间。</span>
            {isManual ? <>
              {info}
              {sheet ? <ManualFields sheet={sheet} design={preview.design} allowAction={theme.allowedComponents.includes('Button')}
                onChange={value => patch({ sheet: value })} />
                : bound.display !== undefined && <Field label="卡片数据 · JSON">
                  <Textarea aria-label="卡片数据 JSON" rows={6} className="a2ui-code-input" spellCheck={false}
                    value={bound.display} onChange={event => patch({ dataText: event.target.value })} />
                </Field>}
            </> : <>
            <div className="cd-assistant-head">
              <strong><Sparkles />卡片设计助手</strong>
              <Select aria-label="选择生成模型" value={available ? selected : ''} disabled={locked || !choices.length}
                onValueChange={setSelection}>
                <option value="" disabled>{models.isPending ? '读取模型中…' : models.isError ? '模型加载失败' :
                  choices.length ? '选择模型' : '暂无可用模型'}</option>
                {choices.map(item => <option key={item.id} value={item.id}>{chatModelLabel(item.name, item.model)}</option>)}
              </Select>
            </div>
            {models.isError ? (
              <p role="alert">读取模型列表失败。<button onClick={() => void models.refetch()}>重新加载</button></p>
            ) : models.isSuccess && !choices.length && (
              <p>暂时没有可用的对话模型。<button onClick={() => onHref('/models')}>前往模型管理</button></p>
            )}
            <Textarea className="cd-prompt" aria-label={hasCard ? '修改要求' : '卡片需求'} rows={3}
              placeholder={hasCard ? '例如，保留原有按钮，左栏突出金额，右栏显示预计送达时间。' :
                '例如，做一张靛紫色的销售简报，突出今日成交额，画出近七天走势，底部加「查看明细」按钮。'}
              maxLength={hasCard ? 1500 : 500} value={hasCard ? instruction : draft.description}
              onChange={e => hasCard ? setInstruction(e.target.value) : patch({ description: e.target.value })} />
            </>}
            <DesignControls design={preview.design} primary={theme.primaryColor}
              onChange={value => { setChanges(old => ({ ...old, ...value })); setNotice(''); }} />
            {hasCard && preview.needsLayout && <span className="cd-layout-note">此布局需调整组件结构。可用 AI 助手生成，或选回原布局继续手动编辑。</span>}
            {hasCard && !sheet && preview.design.visual && !preview.error && (
              <details className="cd-disclosure cd-copy">
                <summary><Rows3 />卡头文案 <small>可直接修改</small><ChevronDown /></summary>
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
            {!visibleError && sheet?.rows.some(row => row.label) && <ErrorMessage message={compiled?.invalid} />}
            {preview.blocked && <p role="alert">有组件未在当前空间启用，请让助手调整或修改源码。</p>}
            {uncertain && <button onClick={() => { setUncertain(undefined); setWarning(''); }}>放弃核对上次请求</button>}
            {!isManual && <Button variant="default" className="cd-generate" loading={generating} loadingLabel="设计中…"
              disabled={locked || !available || !!formError || !!preview.error} onClick={() => void generate()}>
              <Sparkles />{uncertain ? '核对生成结果' : hasCard ? '按要求调整' : '一键生成卡片'}
            </Button>}
            {notice && <span role="status" className="cd-notice"><Check />{notice}</span>}
          </div>
          <div className="cd-info">
            {!isManual && info}
            <details className="cd-disclosure">
              <summary><Code2 />A2UI 源码 <small>{preview.messages.length} 条消息</small><ChevronDown /></summary>
              <Textarea aria-label="A2UI JSONL 编辑器" rows={8} className="a2ui-code-input"
                value={preview.content} spellCheck={false} maxLength={65536}
                onChange={e => { patch({ a2uiJsonl: e.target.value, sheet: undefined, dataText: undefined, sample: compiled ? JSON.stringify(compiled.data, null, 2) : draft.sample }); setChanges({}); }} />
            </details>
          </div>
        </fieldset>
        <Preview preview={preview} theme={theme} generating={generating}
          onTemplates={() => setShowTemplates(true)} />
      </div>
    </section>
  );
}
