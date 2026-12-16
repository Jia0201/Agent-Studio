import { useEffect, useMemo, useState } from 'react';
import {
  Cpu,
  Pencil,
  Plus,
  Search,
  Star,
  Trash2,
  Wifi,
} from 'lucide-react';
import {
  operationLabels,
  type Operation,
} from '@agent-studio/contracts/legacy/index';
import {
  WorkbenchTopbar,
  type WorkbenchTopbarProps,
} from '@/layout/WorkbenchTopbar';
import {
  api,
  del,
  errorText,
  post,
  type Actor,
  type Deployment,
} from '@/shared/api/client';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  Empty,
  ErrorMessage,
  Input,
} from '@/shared/ui';
import { AddModelDialog } from './components/AddModelDialog';
import { EditModelDialog } from './components/EditModelDialog';
import { useModelDefault } from './components/ModelDefaultControls';
import { type Catalog } from './types';
import './components/models.css';

export type ConfigurationProps = {
  topbar: WorkbenchTopbarProps;
  actor: Actor;
  deployments: Deployment[];
  refresh: () => Promise<void>;
  notify: (message: string) => void;
};

const FILTER_OPTIONS: { id: '' | Operation; label: string }[] = [
  { id: '', label: '全部' },
  { id: 'chat', label: '语言' },
  { id: 'image', label: '图像' },
  { id: 'image-edit', label: '图像编辑' },
  { id: 'video', label: '视频' },
  { id: 'tts', label: '语音' },
  { id: 'decision', label: '决策' },
];

export function Configuration(props: ConfigurationProps) {
  const preference = useModelDefault(props.actor, props.notify);
  const [search, setSearch] = useState('');
  const [capability, setCapability] = useState<'' | Operation>('');
  const [catalog, setCatalog] = useState<Catalog>();
  const [catalogError, setCatalogError] = useState('');
  const [addOpen, setAddOpen] = useState(false);
  const [editing, setEditing] = useState<Deployment>();
  const [deleting, setDeleting] = useState<Deployment>();
  const [deleteError, setDeleteError] = useState('');
  const [deletingBusy, setDeletingBusy] = useState(false);
  const [testingId, setTestingId] = useState<string>();

  useEffect(() => {
    let active = true;
    void api<Catalog>('/provider-catalog')
      .then((value) => {
        if (active) {
          setCatalog(value);
          setCatalogError('');
        }
      })
      .catch((error) => {
        if (active) setCatalogError(errorText(error));
      });
    return () => {
      active = false;
    };
  }, []);

  const refreshModels = () =>
    Promise.all([props.refresh(), preference.refresh()]);

  const models = useMemo(() => {
    const q = search.trim().toLowerCase();
    return props.deployments.filter((item) => {
      const matchesQuery =
        !q ||
        `${item.name} ${item.config.model} ${item.sourceName ?? ''} ${item.baseUrl ?? ''}`
          .toLowerCase()
          .includes(q);
      const matchesCap =
        !capability ||
        item.config.capabilities.operations.includes(capability) ||
        (capability === 'tts' &&
          item.config.capabilities.operations.includes('asr'));
      return matchesQuery && matchesCap;
    });
  }, [props.deployments, search, capability]);

  const handleSaved = async (message: string) => {
    await refreshModels();
    props.notify(message);
  };

  const handleTest = async (deployment: Deployment) => {
    setTestingId(deployment.id);
    try {
      const result = await post<{ ok: boolean; message: string }>(
        `/deployments/${deployment.id}/test`
      );
      props.notify(result.message);
    } catch (error) {
      props.notify(errorText(error));
    } finally {
      setTestingId(undefined);
    }
  };

  const handleDelete = async () => {
    if (!deleting) return;
    setDeletingBusy(true);
    setDeleteError('');
    try {
      await del(`/deployments/${deleting.id}`);
      const removedName = deleting.name;
      setDeleting(undefined);
      await refreshModels();
      props.notify(`模型「${removedName}」已删除`);
    } catch (error) {
      setDeleteError(errorText(error));
    } finally {
      setDeletingBusy(false);
    }
  };

  return (
    <section className="models-page">
      <WorkbenchTopbar
        {...props.topbar}
        modes={<span className="topbar-mode-label">模型管理</span>}
      >
        <Button variant="default" onClick={() => setAddOpen(true)}>
          <Plus />
          新增模型
        </Button>
      </WorkbenchTopbar>

      <div className="models-scroll">
        <div className="models-container">
          <div className="models-toolbar">
            <div className="search-field models-search">
              <Search />
              <Input
                aria-label="搜索模型"
                placeholder="搜索模型名称或模型 ID…"
                value={search}
                onChange={(event) => setSearch(event.target.value)}
              />
            </div>
            <div className="models-filter-pills" role="group" aria-label="能力筛选">
              {FILTER_OPTIONS.map((option) => (
                <button
                  key={option.id || 'all'}
                  type="button"
                  className={`models-filter-pill ${capability === option.id ? 'active' : ''}`}
                  aria-pressed={capability === option.id}
                  onClick={() => setCapability(option.id)}
                >
                  {option.label}
                </button>
              ))}
            </div>
            <span className="models-count">共 {models.length} 个模型</span>
          </div>

          <ErrorMessage message={preference.errorMessage} />

          {models.length > 0 ? (
            <div className="models-grid">
              {models.map((deployment) => {
                const isDefault = preference.current?.id === deployment.id;
                const isAvailable = deployment.available ?? true;
                const canSetDefault =
                  preference.available(deployment.id) && !isDefault;

                return (
                  <article
                    key={deployment.id}
                    className={`model-card ${isDefault ? 'model-card--default' : ''}`}
                    data-model-id={deployment.id}
                  >
                    <header className="model-card-header">
                      <div className="model-card-identity">
                        <span className="model-card-icon" aria-hidden="true">
                          <Cpu />
                        </span>
                        <div className="model-card-titles">
                          <div className="model-card-name-row">
                            <strong className="model-card-name">
                              {deployment.name}
                            </strong>
                            {isDefault && (
                              <span className="model-default-badge">
                                <Star aria-hidden="true" />
                                我的默认
                              </span>
                            )}
                          </div>
                          <span className="model-card-id">
                            {deployment.config.model}
                          </span>
                        </div>
                      </div>
                      <span
                        className={`model-status-dot ${isAvailable ? 'model-status-dot--ok' : 'model-status-dot--off'}`}
                      >
                        {isAvailable ? '可用' : '不可用'}
                      </span>
                    </header>

                    <div className="model-card-tags-row">
                      <div className="model-card-tags">
                        {deployment.config.capabilities.operations.map((op) => (
                          <span className="model-tag" key={op}>
                            {operationLabels[op]}
                          </span>
                        ))}
                        {deployment.config.capabilities.vision && (
                          <span className="model-tag">视觉</span>
                        )}
                      </div>
                      <Button
                        variant="ghost"
                        className="model-test-btn"
                        disabled={testingId === deployment.id || !isAvailable}
                        onClick={() => void handleTest(deployment)}
                      >
                        <Wifi />
                        {testingId === deployment.id ? '测试中…' : '测试'}
                      </Button>
                    </div>

                    <footer className="model-card-footer">
                      <div className="model-card-footer-left">
                        {isDefault ? (
                          <Button
                            variant="ghost"
                            className="model-btn-default-active"
                            aria-label="取消默认"
                            disabled={preference.disabled}
                            onClick={() => preference.choose(null)}
                          >
                            <Star fill="currentColor" />
                            取消默认
                          </Button>
                        ) : (
                          canSetDefault && (
                            <Button
                              variant="ghost"
                              aria-label="设为我的默认模型"
                              disabled={preference.disabled}
                              onClick={() => preference.choose(deployment.id)}
                            >
                              <Star />
                              默认
                            </Button>
                          )
                        )}
                      </div>
                      <div className="model-card-footer-right">
                        <Button
                          variant="ghost"
                          onClick={() => setEditing(deployment)}
                        >
                          <Pencil />
                          编辑
                        </Button>
                        <Button
                          variant="ghost"
                          className="model-btn-danger"
                          onClick={() => {
                            setDeleteError('');
                            setDeleting(deployment);
                          }}
                        >
                          <Trash2 />
                          删除
                        </Button>
                      </div>
                    </footer>
                  </article>
                );
              })}
            </div>
          ) : (
            <Empty
              title={
                search || capability
                  ? '没有找到符合条件的模型'
                  : '还没有配置任何模型'
              }
            >
              {search || capability ? (
                <Button
                  onClick={() => {
                    setSearch('');
                    setCapability('');
                  }}
                >
                  清除筛选
                </Button>
              ) : (
                <Button variant="default" onClick={() => setAddOpen(true)}>
                  <Plus />
                  新增模型
                </Button>
              )}
            </Empty>
          )}
        </div>
      </div>

      <AddModelDialog
        open={addOpen}
        onOpenChange={setAddOpen}
        catalog={catalog}
        catalogError={catalogError}
        actor={props.actor}
        onSaved={handleSaved}
      />

      <EditModelDialog
        deployment={editing}
        open={Boolean(editing)}
        onOpenChange={(open) => {
          if (!open) setEditing(undefined);
        }}
        actor={props.actor}
        onSaved={handleSaved}
      />

      <Dialog
        open={Boolean(deleting)}
        onOpenChange={(open) => {
          if (!open && !deletingBusy) setDeleting(undefined);
        }}
      >
        <DialogContent className="delete-model-dialog">
          <DialogTitle>删除模型「{deleting?.name}」？</DialogTitle>
          <DialogDescription>
            删除后该模型将无法用于新对话和新建智能体；若已设为默认模型将自动取消。历史运行记录不受影响。
          </DialogDescription>
          <ErrorMessage message={deleteError} />
          <footer className="delete-model-dialog-footer">
            <Button
              disabled={deletingBusy}
              onClick={() => setDeleting(undefined)}
            >
              取消
            </Button>
            <Button
              className="prompt-danger"
              loading={deletingBusy}
              loadingLabel="删除中…"
              disabled={deletingBusy}
              onClick={() => void handleDelete()}
            >
              确认删除
            </Button>
          </footer>
        </DialogContent>
      </Dialog>
    </section>
  );
}
