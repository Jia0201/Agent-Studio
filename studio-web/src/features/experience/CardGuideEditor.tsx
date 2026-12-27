import { useEffect, useMemo, useState } from 'react';
import { ArrowLeft, Check, Eye, LayoutTemplate, Save, SlidersHorizontal, Sparkles, Undo2, X } from 'lucide-react';
import { a2uiCardGuideSchema, parseA2uiMessages, type A2uiCardDesign, type A2uiCardGuide, type A2uiWorkspaceSettings } from '@agent-studio/contracts/a2ui';
import { Button, ErrorMessage } from '@/shared/ui';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import type { Actor } from '@/shared/api/client';
import { cardDesign, draftPreview, editBoundData, initialCard, parseSample } from './cardDraft';
import { CardTemplates } from './CardTemplates';
import { compileSheet, readSheet } from './ManualCard';
import { CardPreview } from './CardPreview';
import { CardAssistant } from './CardAssistant';
import { CardConfiguration } from './CardConfiguration';
import { useCardConversation, type Draft } from './hooks/useCardConversation';
import './styles/card-designer.css';

function draftFrom({ sampleData, ...guide }: A2uiCardGuide): Draft {
  return { ...guide, sheet: readSheet(guide.a2uiJsonl, guide.name), sample: Object.keys(sampleData).length ? JSON.stringify(sampleData, null, 2) : '' };
}

function EditorFeedback({ error, notice, onClose }: { error: string; notice: string; onClose: () => void }) {
  const [closed, setClosed] = useState(false);
  useEffect(() => {
    if (error) return;
    const timer = window.setTimeout(() => setClosed(true), 3500);
    return () => window.clearTimeout(timer);
  }, [error, notice]);
  if (closed) return null;
  return (
    <div className="cd-feedback">
      {error ? <ErrorMessage message={error} /> : <span role="status" className="cd-notice"><Check />{notice}</span>}
      <button type="button" aria-label="关闭提示" onClick={() => { setClosed(true); onClose(); }}>
        <X aria-hidden="true" />
      </button>
    </div>
  );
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
  const [base] = useState(() => ({draft: draftFrom(initial), revision}));
  const [pane, setPane] = useState<'config' | 'preview' | 'assistant'>(manual ? 'config' : 'assistant');
  const [showTemplates, setShowTemplates] = useState(false);
  const [draft, setDraft] = useState(base.draft);
  const [changes, setChanges] = useState<A2uiCardDesign>({});
  const [undo, setUndo] = useState<{draft: Draft; changes: A2uiCardDesign; label: string}>();
  const [notice, setNotice] = useState('');
  const [warning, setWarning] = useState('');
  const [picked, setPicked] = useState<{id: string}>();
  const [focus, setFocus] = useState<{file: File}>();
  const [saved, setSaved] = useState(false);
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
  function replace(next: Draft, label: string) {
    setUndo({ draft, changes, label });
    setDraft(next);
    setChanges({});
    setPicked(undefined);
    setWarning('');
    setNotice('');
  }
  const chat = useCardConversation({ actor, draft, changes, preview, allowed: theme.allowedComponents,
    sample, busy, invalid: compiled?.invalid || bound.error,
    apply: next => replace(next, '撤回生成'), warn: message => { setWarning(message); setNotice(''); } });
  const { locked, reference, uncertain } = chat;
  const visibleError = warning || bound.error || sample.error || error || reference.error;
  const guard = useNavigationGuard(!saved && Boolean(chat.dirty || Object.keys(changes).length ||
    JSON.stringify(draft) !== JSON.stringify(base.draft)), {
      title: '离开卡片设计？', description: '离开将丢弃本次未保存的卡片内容和对话。',
    });
  useEffect(() => { if (saved) onHref('/cards'); }, [saved, onHref]);
  const patch = (value: Partial<Draft>) => {
    setDraft(old => ({ ...old, ...value }));
    setWarning('');
    setNotice('');
  };

  async function save() {
    if (locked) return;
    if (formError || !sample.data || preview.error || preview.blocked || preview.needsLayout) {
      setPane('config');
      setWarning(formError || preview.error || '请先处理组件或布局问题。');
      return;
    }
    const fields = { name: draft.name, category: draft.category, description: draft.description.trim() || draft.name };
    const parsed = a2uiCardGuideSchema.safeParse({ ...fields, a2uiJsonl: preview.content, sampleData: sample.data });
    if (!parsed.success) {
      setPane('config');
      return setWarning(parsed.error.issues[0].message);
    }
    setWarning('');
    if (await onSave(parsed.data, base.revision)) setSaved(true);
    else setPane('config');
  }

  return (
    <section className="studio-directory a2ui-editor-page">
      {guard}
      {showTemplates && <CardTemplates theme={theme} replacing={!!draft.a2uiJsonl || !!sheet?.rows.some(row => row.label || row.example)}
        onClose={() => setShowTemplates(false)} onSelect={preset => {
          const next = draftFrom(initialCard(preset));
          replace({ ...next, name: draft.name.trim() || next.name }, '撤回模板');
          setPane('config');
          setShowTemplates(false);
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
        {undo && <Button variant="ghost" disabled={locked || uncertain} onClick={() => {
          setDraft(undo.draft); setChanges(undo.changes); setPicked(undefined); setUndo(undefined);
          setWarning(''); setNotice('已恢复之前的内容。');
        }}><Undo2 />{undo.label}</Button>}
        <Button variant="default" loading={busy} loadingLabel="保存中…"
          disabled={locked || uncertain || !hasCard || !!preview.error || preview.blocked || preview.needsLayout || !!sample.error}
          title="先保存为个人草稿，回到卡片库后可发布到当前空间"
          onClick={() => void save()}><Save />{base.revision ? '保存草稿' : '创建卡片'}</Button>
      </div>
      {!locked && (visibleError || notice) && (
        <EditorFeedback key={visibleError || notice} error={visibleError} notice={notice}
          onClose={() => { setWarning(''); setNotice(''); reference.clearError(); }} />
      )}
      <div className="cd-view-toggle cd-mobile-mode" aria-label="编辑区域">
        <button type="button" aria-pressed={pane === 'assistant'} onClick={() => setPane('assistant')}><Sparkles />AI 助手</button>
        <button type="button" aria-pressed={pane === 'preview'} onClick={() => setPane('preview')}><Eye />预览</button>
        <button type="button" aria-pressed={pane === 'config'} onClick={() => setPane('config')}><SlidersHorizontal />配置</button>
      </div>
      <div className="cd-workspace" data-pane={pane}>
        <CardAssistant chat={chat} onHref={onHref} current={Object.keys(changes).length ? undefined : draft}
          onRestore={next => replace(next, '撤回恢复')} showImage={file => { setFocus({file}); setPane('preview'); }} />
        <CardPreview preview={preview} theme={theme} generating={!!chat.pending} focus={focus}
          images={reference.hasImage ? reference.files : draft.context?.images ?? []}
          onPick={id => { setPicked({id}); setPane('config'); }} locked={locked || uncertain} />
        <CardConfiguration draft={draft} preview={preview} boundData={bound.display} invalid={compiled?.invalid}
          sample={compiled ? JSON.stringify(compiled.data, null, 2) : draft.sample} picked={picked}
          primary={theme.primaryColor} allowAction={theme.allowedComponents.includes('Button')}
          locked={locked || uncertain} patch={patch} clearDesign={() => setChanges({})}
          onDesign={value => { setChanges(old => ({ ...old, ...value })); setNotice(''); }} />
      </div>
    </section>
  );
}
