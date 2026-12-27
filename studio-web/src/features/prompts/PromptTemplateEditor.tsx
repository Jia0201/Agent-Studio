import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, Copy, Eye, Pencil } from 'lucide-react';
import { promptTemplateSchema } from '@agent-studio/contracts/legacy/prompts';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { api, post, patch, errorText, formatDate, type Actor } from '@/shared/api/client';
import { canEditPrompt, promptHref, type PromptMode, type PromptTemplate, type PromptVersion } from '@/shared/lib/promptTypes';
import { ActionStatus, Button, ErrorMessage, Field, Input, StudioQueryError, Textarea } from '@/shared/ui';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import './prompt-editor.css';

const sections = ['基本信息', '提示词内容', '版本记录'] as const;
const draftSchema = promptTemplateSchema.pick({ name: true, description: true, content: true });
type Section = typeof sections[number];
type PageProps = { mode: PromptMode; id: string; actor: Actor; onHref: (href: string) => void };

export function PromptTemplateEditor(props: PageProps) {
  const { mode, id, actor, onHref } = props;
  const needsDetail = mode !== 'new';
  const validId = /^[A-Za-z0-9_-]{1,128}$/.test(id);
  const detail = useQuery({
    queryKey: ['prompt-detail', actor.userId, actor.workspaceId, id],
    enabled: needsDetail && validId,
    staleTime: 0,
    gcTime: 0,
    queryFn: ({ signal }) => api<PromptTemplate>('/prompt-templates/' + encodeURIComponent(id), { signal }),
  });

  if (needsDetail && (!validId || !detail.data)) {
    return <section className="prompt-page" aria-label="提示词详情">
      <header className="prompt-page-heading">
        <Button variant="ghost" onClick={() => onHref('/prompts')}><ArrowLeft/>返回列表</Button>
      </header>
      <div className="prompt-page-status">
        {!validId ? <ErrorMessage message="未找到提示词，请返回列表重新选择。"/>
          : detail.isError ? <StudioQueryError error={detail.error} busy={detail.isFetching} retry={detail.refetch}/>
          : <ActionStatus active label="正在读取提示词详情…"/>}
      </div>
    </section>;
  }
  return <PromptDocument {...props} template={needsDetail ? detail.data : undefined}/>;
}

function PromptDocument({ template, actor, mode, onHref }: PageProps & { template?: PromptTemplate }) {
  const client = useQueryClient();
  // Keep the version that the draft was based on, even if the detail query refreshes.
  const [source] = useState(template);
  const copy = mode === 'copy';
  const editable = !!source && canEditPrompt(source, actor);
  const readOnly = mode === 'detail' || (mode === 'edit' && !editable);
  const updating = mode === 'edit' && editable;
  const [initial] = useState(() => ({
    name: copy ? (source?.name ?? '').slice(0, 116).replace(/[\uD800-\uDBFF]$/, '') + '（副本）' : source?.name ?? '',
    description: source?.description ?? '',
    content: source?.content ?? '',
  }));
  const [draft, setDraft] = useState(initial);
  const [tab, setTab] = useState<Section>(readOnly ? '提示词内容' : '基本信息');
  const [preview, setPreview] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const savePending = useRef(false);
  const [saved, setSaved] = useState(false);
  const changed = draft.name !== initial.name || draft.description !== initial.description || draft.content !== initial.content;
  const guard = useNavigationGuard(!readOnly && !saved && changed);
  useEffect(() => { if (saved) onHref('/prompts'); }, [saved, onHref]);
  useEffect(() => {
    if (!notice) return;
    const timeout = window.setTimeout(() => setNotice(''), 1800);
    return () => window.clearTimeout(timeout);
  }, [notice]);

  const copyText = async (text: string) => {
    setError('');
    try {
      await navigator.clipboard.writeText(text);
      setNotice('已复制');
    } catch {
      setError('复制失败，请选择文本手动复制。');
    }
  };

  const save = async () => {
    if (readOnly || savePending.current || saved) return;
    setError('');
    const body = draftSchema.safeParse(draft);
    if (!body.success || !draft.content.trim()) {
      if (!draft.name.trim() || draft.name.length > 120 || draft.description.length > 500) {
        setTab('基本信息');
        setError(!draft.name.trim() ? '请输入提示词名称。' : '名称最多 120 字，描述最多 500 字。');
      } else {
        setTab('提示词内容');
        setPreview(false);
        setError(!draft.content.trim() ? '请输入提示词内容。' : '提示词内容不能超过 50 KB。');
      }
      return;
    }
    savePending.current = true;
    setBusy(true);
    try {
      if (updating && source) {
        await patch('/prompt-templates/' + encodeURIComponent(source.id), {
          ...body.data, expectedVersion: source.currentVersion,
        });
        void client.invalidateQueries({ queryKey: ['prompt-versions', source.id] });
      } else {
        await post('/prompt-templates', body.data);
      }
      void client.invalidateQueries({ queryKey: ['prompt-templates'] });
      setSaved(true);
    } catch (err) {
      savePending.current = false;
      setError(errorText(err));
      setBusy(false);
    }
  };

  return <section className="prompt-page" aria-label={readOnly ? '提示词详情' : updating ? '编辑提示词' : '新建提示词'}>
    <header className="prompt-page-heading">
      <Button variant="ghost" disabled={busy} onClick={() => onHref('/prompts')}><ArrowLeft/>返回列表</Button>
      <h1>{draft.name.trim() || (updating ? '编辑提示词' : '新建提示词')}</h1>
      {readOnly && source ? <>
        <Button onClick={() => onHref(promptHref('copy', source.id))}><Copy/>复制提示词</Button>
        {editable && <Button variant="default" onClick={() => onHref(promptHref('edit', source.id))}><Pencil/>编辑</Button>}
      </> : <Button variant="default" loading={busy} loadingLabel="保存中…" disabled={updating && !changed} onClick={save}>保存</Button>}
    </header>
    <nav className="prompt-page-tabs" aria-label="提示词编辑导航">
      {sections.map(section => <Button key={section} variant="ghost" aria-current={section === tab ? 'page' : undefined}
        onClick={() => setTab(section)}>{section}</Button>)}
      {notice && <span role="status">{notice}</span>}
    </nav>
    <ErrorMessage message={error}/>
    <div key={tab} className="prompt-page-section">
      {tab === '基本信息' && <div className="prompt-page-fields">
        <Field label="提示词名称">
          <Input aria-label="提示词名称" placeholder="输入提示词名称" maxLength={120} value={draft.name}
            readOnly={readOnly || busy} onChange={event => setDraft({ ...draft, name: event.target.value })}/>
        </Field>
        <Field label="描述">
          <Textarea aria-label="描述" placeholder="添加描述（可选）" rows={5} maxLength={500} value={draft.description}
            readOnly={readOnly || busy} onChange={event => setDraft({ ...draft, description: event.target.value })}/>
        </Field>
      </div>}
      {tab === '提示词内容' && <div className="prompt-writing">
        <div className="prompt-writing-actions">
          <span>{draft.content.length} 字符</span>
          <Button size="sm" variant="ghost" aria-pressed={preview} onClick={() => setPreview(!preview)}>
            <Eye/>{preview ? '查看原文' : '预览'}
          </Button>
          <Button size="sm" variant="ghost" disabled={!draft.content} onClick={() => copyText(draft.content)}><Copy/>复制内容</Button>
        </div>
        {preview ? <div className="prompt-preview"><MarkdownMessage text={draft.content}/></div>
          : <Textarea aria-label="提示词内容" className="prompt-content-editor" value={draft.content}
            placeholder="在这里编写提示词…" readOnly={readOnly || busy}
            onChange={event => setDraft({ ...draft, content: event.target.value })}/>}
        {!readOnly && <small>最多 50 KB。请勿保存 API Key、密码等敏感信息。</small>}
      </div>}
      {tab === '版本记录' && (source && !copy
        ? <PromptVersions id={source.id} actor={actor} copyText={copyText}/>
        : <p className="prompt-page-status">保存提示词后生成版本记录。</p>)}
    </div>
    {guard}
  </section>;
}

function PromptVersions({ id, actor, copyText }: { id: string; actor: Actor; copyText: (text: string) => void }) {
  const [version, setVersion] = useState<number>();
  const versions = useQuery({
    queryKey: ['prompt-versions', id, actor.userId, actor.workspaceId],
    queryFn: ({ signal }) => api<{items: PromptVersion[]}>('/prompt-templates/' + encodeURIComponent(id) + '/versions', { signal }),
  });
  if (versions.isError) return <StudioQueryError error={versions.error} busy={versions.isFetching} retry={versions.refetch}/>;
  if (versions.isPending) return <ActionStatus active label="正在读取历史版本…"/>;
  const selected = versions.data.items.find(item => item.version === version) ?? versions.data.items[0];
  if (!selected) return <p className="prompt-page-status">暂无版本记录</p>;
  return <div className="prompt-versions">
    <nav aria-label="历史版本">
      {versions.data.items.map(item => <Button key={item.version} variant="ghost"
        aria-current={selected.version === item.version ? 'true' : undefined} onClick={() => setVersion(item.version)}>
        版本 {item.version}<small>{formatDate(item.createdAt)}</small>
      </Button>)}
    </nav>
    <article>
      <div className="prompt-writing-actions">
        <h2>{selected.name} · 版本 {selected.version}</h2>
        <Button variant="ghost" size="sm" onClick={() => copyText(selected.content)}><Copy/>复制此版本</Button>
      </div>
      <pre className="prompt-preview">{selected.content}</pre>
    </article>
  </div>;
}
