import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowRight, Check, LayoutTemplate, PanelsTopLeft, Pencil, Plus, Search, Send, Sparkles, Trash2, X,
} from 'lucide-react';
import {
  A2UI_DEMO_PRESETS, DEFAULT_A2UI_WORKSPACE_SETTINGS, parseA2uiMessages,
  type A2uiCardGuide, type A2uiCardGuideRecord, type A2uiCardListParams, type A2uiDemoPreset,
} from '@agent-studio/contracts/a2ui';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription, ErrorMessage, Input, Select, Tooltip } from '@/shared/ui';
import { A2uiSurfaceBlock } from '@/shared/ui/A2uiMessage';
import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { BatchTransfer } from '@/shared/ui/BatchTransfer';
import { formatDate, type Actor } from '@/shared/api/client';
import {
  a2uiCardsQueryKey, a2uiSettingsQueryKey, createA2uiCard, deleteA2uiCard, fetchA2uiCard,
  fetchA2uiCards, fetchA2uiSettings, publishA2uiCard, updateA2uiCard,
} from '@/shared/api/a2uiApi';
import { clientUuid } from '@/shared/lib/uuid';
import { StudioQueryError } from '@/shared/ui';
import { CardGuideEditor } from './CardGuideEditor';
import { CardCategorySelect, CardTemplates, CardThumbnail } from './CardTemplates';
import { initialCard, cardError, parseCardImport } from './cardDraft';
import { EditorLoading, PreviewCardsLoading } from './ExperienceLoading';
import './styles/cards.css';
import './styles/experience-motion.css';

const saveNoticeKey = [...a2uiCardsQueryKey, 'saved-notice'] as const;
const statuses = { draft: '草稿', published: '已发布', modified: '有新草稿' } as const;
const defaults: A2uiCardListParams = { search: '', category: 'all', status: 'all', pageSize: defaultPageSize, page: 1 };
type Action = { type: 'delete' | 'publish'; record: A2uiCardGuideRecord; requestKey: string };
const transferCard = ({ id, document }: A2uiCardGuideRecord) => ({ id, name: document.name, document });

async function ownsCardNamed(name: string) {
  for (let page = 1; ; page++) {
    const found = await fetchA2uiCards({ ...defaults, page, search: name });
    if (found.items.some(card => card.canEdit && card.document.name === name)) return true;
    if (page * found.pageSize >= found.total || !found.items.length) return false;
  }
}

export function CardsPage({ editor, editId, presetId, manual, actor, onHref }: {
  editor?: boolean;
  editId?: string;
  presetId?: string;
  manual?: boolean;
  actor?: Actor;
  onHref: (href: string) => void;
}) {
  const client = useQueryClient();
  const [params, setParams] = useState(defaults);
  const [search, setSearch] = useState('');
  const [templatesOpen, setTemplatesOpen] = useState(false);
  const [action, setAction] = useState<Action>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const inEditor = editor || !!editId;
  const [notice, setNotice] = useState(() => inEditor ? '' : client.getQueryData<string>(saveNoticeKey) ?? '');
  useEffect(() => {
    if (!inEditor) client.removeQueries({ queryKey: saveNoticeKey });
  }, [client, inEditor]);
  const filter = (patch: Partial<A2uiCardListParams>) => setParams(old => ({ ...old, ...patch, page: 1 }));
  const scroll = useRef<HTMLDivElement>(null);
  const open = (type: Action['type'], record: A2uiCardGuideRecord) => {
    setError('');
    setAction({ type, record, requestKey: clientUuid() });
  };
  const clearFilters = () => { setSearch(''); filter({ ...defaults, pageSize: params.pageSize }); };
  useEffect(() => {
    if (search.trim() === params.search) return;
    const timer = setTimeout(() => filter({ search: search.trim() }), 240);
    return () => clearTimeout(timer);
  }, [search, params.search]);
  const list = useQuery({
    queryKey: [...a2uiCardsQueryKey, 'library', params],
    queryFn: ({ signal }) => fetchA2uiCards(params, signal),
    enabled: !inEditor,
  });
  const detail = useQuery({
    queryKey: [...a2uiCardsQueryKey, 'detail', editId],
    queryFn: () => fetchA2uiCard(editId!),
    enabled: !!editId,
  });
  const settings = useQuery({ queryKey: a2uiSettingsQueryKey, queryFn: fetchA2uiSettings });
  const theme = settings.data?.settings ?? DEFAULT_A2UI_WORKSPACE_SETTINGS;
  const total = list.data?.total ?? 0;
  const items = list.data?.items ?? [];
  useEffect(() => {
    if (list.data && params.page > Math.max(1, Math.ceil(total / params.pageSize))) {
      setParams(old => ({ ...old, page: Math.max(1, Math.ceil(total / old.pageSize)) }));
    }
  }, [list.data, params, total]);
  useEffect(() => { if (scroll.current) scroll.current.scrollTop = 0; }, [params]);

  async function refresh() {
    await Promise.all([
      client.invalidateQueries({ queryKey: a2uiCardsQueryKey }),
      client.invalidateQueries({ queryKey: ['studio-overview', 'totals'] }),
    ]);
  }

  async function mutate(operation: () => Promise<string>) {
    if (busy) return false;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const message = await operation();
      await refresh();
      setAction(undefined);
      setNotice(message);
      return true;
    } catch (cause) {
      setError(cardError(cause));
      return false;
    } finally {
      setBusy(false);
    }
  }

  function saveDraft(doc: A2uiCardGuide, revision?: number) {
    return mutate(async () => {
      if (editId) {
        if (!revision) throw new Error('卡片版本已失效，请刷新后再试。');
        await updateA2uiCard(editId, revision, doc);
      } else {
        await createA2uiCard(doc);
      }
      const message = editId ? '更改已保存为草稿，重新发布后才会生效。' : '已创建个人草稿。点击「发布卡片」即可分享给当前空间。';
      client.setQueryData(saveNoticeKey, message);
      return message;
    });
  }

  async function importTemplates(templates: readonly A2uiDemoPreset[]) {
    setTemplatesOpen(false);
    await mutate(async () => {
      let added = 0;
      try {
        for (const preset of templates) {
          if (await ownsCardNamed(preset.title)) continue;
          await createA2uiCard(initialCard(preset));
          added++;
        }
      } catch (cause) {
        await refresh();
        throw new Error(`已导入 ${added} 份草稿，其余未完成。请先核对列表。${cardError(cause)}`);
      }
      clearFilters();
      return `已导入 ${added} 份个人草稿，跳过 ${templates.length - added} 个同名模板。`;
    });
  }

  function enterCard(item: A2uiCardGuideRecord) {
    if (!busy) onHref('/cards/edit?id=' + encodeURIComponent(item.id));
  }

  async function copyDraft(record: A2uiCardGuideRecord) {
    const saved = await mutate(async () => {
      const name = record.document.name.slice(0, 60) + ' 副本';
      await createA2uiCard({ ...record.document, name });
      clearFilters();
      const message = `已复制为草稿「${name}」。`;
      client.setQueryData(saveNoticeKey, message);
      return message;
    });
    if (saved) onHref('/cards');
  }

  if (settings.isLoadingError || (editId && detail.isLoadingError)) {
    const failed = settings.isLoadingError ? settings : detail;
    return <StudioQueryError error={failed.error} retry={() => failed.refetch()} />;
  }
  if (inEditor) {
    if (settings.isPending || (editId && detail.isPending)) return <EditorLoading label="正在读取卡片…" />;
    if (editId && detail.data && !detail.data.canEdit) {
      const shared = detail.data;
      return (
        <section className="studio-directory" aria-label="查看共享卡片">
          <div className="studio-content-toolbar">
            <Button variant="ghost" disabled={busy} onClick={() => onHref('/cards')}>返回卡片库</Button>
            <strong>{shared.document.name}</strong>
            <span className="studio-toolbar-spacer" />
            <Button variant="default" loading={busy} onClick={() => void copyDraft(shared)}>复制为我的草稿</Button>
          </div>
          <div className="studio-directory-scroll card-shared-view">
            <ErrorMessage message={error} />
            <p>{shared.document.description}</p>
            <A2uiSurfaceBlock messages={parseA2uiMessages(shared.document.a2uiJsonl)} themeSettings={theme} />
          </div>
        </section>
      );
    }
    const preset = A2UI_DEMO_PRESETS.find(item => item.id === presetId);
    return <CardGuideEditor
      key={JSON.stringify([actor?.workspaceId, actor?.userId, editId, presetId, manual])}
      initial={detail.data?.document ?? initialCard(preset)}
      revision={detail.data?.revision} manual={manual} actor={actor} theme={theme}
      onSave={saveDraft} onHref={onHref} busy={busy} error={error}
    />;
  }

  const filtered = params.search || params.status !== 'all' || params.category !== 'all';
  const create = (mode: 'manual' | 'ai') => onHref('/cards/edit?mode=' + mode);
  return (
    <section className="studio-directory a2ui-studio-page" aria-label="卡片库">
      <div className="studio-content-toolbar card-library-toolbar">
        <div className="a2ui-filter-bar">
          <label className="studio-search-field">
            <Search /><Input type="search" aria-label="按卡片名称搜索" placeholder="搜索卡片名称" maxLength={64}
              value={search} onChange={event => setSearch(event.target.value)} />
          </label>
          <CardCategorySelect value={params.category} onChange={category => filter({ category: category as A2uiCardListParams['category'] })} />
          <Select aria-label="发布状态" value={params.status} onValueChange={status => filter({ status: status as A2uiCardListParams['status'] })}>
            <option value="all">全部状态</option>
            {Object.entries(statuses).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
          </Select>
          {filtered && <Button variant="ghost" onClick={clearFilters}>清除筛选</Button>}
        </div>
        <div className="card-library-actions">
          <BatchTransfer kind="card" label="卡片" items={items.map(transferCard)} total={total}
            disabled={busy || settings.isPending || list.isFetching} page={params.page} pageSize={params.pageSize}
            loadPage={async (page, pageSize, signal) =>
              (await fetchA2uiCards({ ...params, page, pageSize }, signal)).items.map(transferCard)}
            exportItem={async item => item.document}
            parseItem={raw => parseCardImport(raw, theme.allowedComponents)}
            importItem={createA2uiCard} onImported={() => {
              setNotice('');
              setError('');
              clearFilters();
              return refresh();
            }} />
          <Button variant="ghost" onClick={() => setTemplatesOpen(true)} disabled={busy}>
            <LayoutTemplate />卡片模板
          </Button>
          <Button onClick={() => create('ai')} disabled={busy}><Sparkles />AI 创建卡片</Button>
          <Button variant="default" onClick={() => create('manual')} disabled={busy}><Plus />新建卡片</Button>
        </div>
      </div>
      <div className="studio-directory-scroll a2ui-studio-scroll" ref={scroll}>
        <ErrorMessage message={action ? undefined : error} />
        {notice && <p className="a2ui-success-banner" role="status"><Check />{notice}</p>}
        {list.isPending ? <PreviewCardsLoading grid="a2ui-guide-grid" label="正在读取卡片…" />
          : list.isError ? <StudioQueryError error={list.error} retry={() => list.refetch()} busy={list.isFetching} />
          : !items.length ? (
            <div className="card-library-empty">
              <span><PanelsTopLeft /></span>
              <h3>{filtered ? '没有找到符合条件的卡片' : '还没有卡片'}</h3>
              <p>{filtered ? '可以换个名称，或清除筛选条件。' : '从空白卡片开始，或选用模板。保存的草稿仅自己可见，发布后当前空间成员可用。'}</p>
              {!filtered && <div>
                <Button disabled={busy} onClick={() => setTemplatesOpen(true)}><LayoutTemplate />浏览模板</Button>
                <Button variant="default" disabled={busy} onClick={() => create('manual')}><Plus />创建第一张卡片</Button>
              </div>}
            </div>
          ) : (
            <div className="a2ui-guide-grid">
              {items.map(item => (
                <article key={item.id} className="a2ui-guide-card" onClick={event => {
                  if (!(event.target as Element).closest('button, a, footer')) enterCard(item);
                }}>
                  <div className="a2ui-guide-cover">
                    <CardThumbnail guide={item.document} theme={theme} onOpen={() => enterCard(item)} />
                    <span className="a2ui-guide-version">v{item.revision}</span>
                  </div>
                  <div className="a2ui-guide-meta">
                    <header>
                      <h2>{item.document.name}</h2>
                      <span className="card-state" data-state={item.status}
                        title={item.status === 'modified' && item.publishedRevision
                          ? `当前发布 v${item.publishedRevision}` : undefined}>{statuses[item.status]}</span>
                    </header>
                    <p title={item.document.description}>{item.document.description}</p>
                    <footer className="directory-card-footer directory-card-footer--timed">
                      <time dateTime={item.updatedAt} title="更新时间">{formatDate(item.updatedAt)}</time>
                      {item.canEdit && (
                        <div className="studio-card-quick-actions" role="group" aria-label={`${item.document.name} 快捷操作`}>
                          <Tooltip content="编辑卡片">
                            <button type="button" className="studio-card-icon-btn" aria-label="编辑卡片"
                              disabled={busy} onClick={() => enterCard(item)}><Pencil /></button>
                          </Tooltip>
                          <Tooltip content="删除卡片">
                            <button type="button" className="studio-card-icon-btn studio-card-icon-btn--danger"
                              aria-label={'删除 ' + item.document.name} disabled={busy}
                              onClick={() => open('delete', item)}><Trash2 /></button>
                          </Tooltip>
                        </div>
                      )}
                      {!item.canEdit ? (
                        <Button className="studio-card-open-btn" variant="ghost" disabled={busy}
                          onClick={() => enterCard(item)}>查看卡片<ArrowRight /></Button>
                      ) : item.status !== 'published' && (
                        <Button className="studio-card-open-btn" variant="ghost" disabled={busy}
                          onClick={() => open('publish', item)}>发布卡片<Send /></Button>
                      )}
                    </footer>
                  </div>
                </article>
              ))}
            </div>
          )}
      </div>
      {list.isSuccess && <DirectoryPagination label="" total={total} page={params.page} pageSize={params.pageSize}
        loading={list.isFetching} onPageSize={pageSize => filter({ pageSize, search: search.trim() })}
        onPage={page => setParams(old => ({ ...old, page }))} />}
      {templatesOpen && <CardTemplates theme={theme} onImport={templates => void importTemplates(templates)} onClose={() => setTemplatesOpen(false)}
        onSelect={preset => { setTemplatesOpen(false); onHref('/cards/edit?preset=' + encodeURIComponent(preset.id)); }} />}
      {action && (
        <Dialog open onOpenChange={open => { if (!open && !busy) { setAction(undefined); setError(''); } }}>
          <DialogContent className="card-action-dialog">
            <header className="card-modal-head">
              <DialogTitle>{(action.type === 'publish' ? '发布' : '删除') + '「' + action.record.document.name + '」？'}</DialogTitle>
              <Button variant="ghost" size="icon" aria-label="关闭" disabled={busy} onClick={() => { setAction(undefined); setError(''); }}><X /></Button>
            </header>
            <DialogDescription>{action.type === 'publish' ? '发布后，当前空间的所有成员都可以查看、复制和使用此版本。请确认样例数据已经脱敏。' :
                action.record.status === 'draft' ? '删除后无法恢复这份草稿。' : '删除后，当前空间的成员将无法再选择这张卡片。'}</DialogDescription>
            {action.type !== 'delete' && <div className="card-action-preview">
              <A2uiSurfaceBlock messages={parseA2uiMessages(action.record.document.a2uiJsonl)} themeSettings={theme} />
            </div>}
            <ErrorMessage message={error} />
            <footer className="dialog-actions">
              <Button disabled={busy} onClick={() => { setAction(undefined); setError(''); }}>取消</Button>
              <Button variant="default" loading={busy} onClick={() => void mutate(async () => {
                  const { id, revision, document } = action.record;
                  if (action.type === 'publish') {
                    await publishA2uiCard(id, revision, action.requestKey);
                    clearFilters();
                    return `「${document.name}」已发布，当前空间成员可以使用。`;
                  }
                  await deleteA2uiCard(id);
                  return `已删除「${document.name}」。`;
                })}>{action.type === 'publish' ? '确认发布' : '确认删除'}</Button>
            </footer>
          </DialogContent>
        </Dialog>
      )}
    </section>
  );
}
