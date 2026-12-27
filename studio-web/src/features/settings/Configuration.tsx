import { useEffect, useRef, useState } from 'react';
import {
  Pencil,
  Plus,
  Search,
  Star,
  Trash2,
  Wifi,
} from 'lucide-react';
import { operationLabels } from '@agent-studio/contracts/legacy/index';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { modelFilters, useModelDirectory } from './useModelDirectory';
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
  StudioQueryError,
  Input,
} from '@/shared/ui';
import { AddModelDialog } from './components/AddModelDialog';
import { EditModelDialog } from './components/EditModelDialog';
import { ModelBrandIcon } from './components/ModelBrandIcon';
import { ModelCardTitle } from './components/ModelCardTitle';
import { modelBrand } from './modelBrand';
import { useModelDefault } from './components/ModelDefaultControls';
import { type Catalog } from './types';
import './components/models.css';

export type ConfigurationProps = {
  actor: Actor;
  refresh: () => Promise<void>;
  notify: (message: string) => void;
};

export function Configuration(props: ConfigurationProps) {
  const preference = useModelDefault(props.actor, props.notify);
  const directory = useModelDirectory(props.actor);
  const { input: search, capability, page, pageSize, list } = directory;
  const models = list.data?.items ?? [];
  const scroll = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (scroll.current) scroll.current.scrollTop = 0;
  }, [page, pageSize, capability, directory.search]);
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
    <section className="models-page" aria-label="模型管理">
      <div className="models-toolbar">
        <div className="search-field models-search">
          <Search />
          <Input
            aria-label="搜索模型"
            maxLength={120}
            placeholder="搜索模型名称或模型 ID…"
            value={search}
            onChange={(event) => directory.setInput(event.target.value)}
          />
        </div>
        <div className="models-filter-pills" role="group" aria-label="能力筛选">
          {modelFilters.map((option) => (
            <button
              key={option.id || 'all'}
              type="button"
              className={`models-filter-pill ${capability === option.id ? 'active' : ''}`}
              aria-pressed={capability === option.id}
              onClick={() => directory.setCapability(option.id)}
            >
              {option.label}
            </button>
          ))}
        </div>
        <Button variant="default" onClick={() => setAddOpen(true)}>
          <Plus />
          新增模型
        </Button>
      </div>
      <div className="models-scroll" ref={scroll}>
        <div className="models-container">
          {!list.isError && <ErrorMessage message={preference.errorMessage} />}
          {list.isError ? (
            <StudioQueryError error={list.error} retry={() => list.refetch()} busy={list.isFetching} />
          ) : list.isPending || directory.correctingPage ? (
            <div className="studio-skeleton-grid" aria-label="正在加载模型" role="status">
              {[0, 1, 2, 3].map(index => <div key={index} />)}
            </div>
          ) : models.length > 0 ? (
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
                        <ModelBrandIcon brand={modelBrand(deployment)} />
                        <ModelCardTitle name={deployment.name} model={deployment.config.model} />
                      </div>
                      <div className="model-card-status">
                        <span
                          className={`model-status-dot ${isAvailable ? 'model-status-dot--ok' : 'model-status-dot--off'}`}
                        >
                          {isAvailable ? '可用' : '不可用'}
                        </span>
                        {isDefault && (
                          <span className="model-default-badge">
                            <Star aria-hidden="true" />
                            我的默认
                          </span>
                        )}
                      </div>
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
                <Button onClick={directory.clear}>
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

      {list.isSuccess && !directory.correctingPage && (
        <DirectoryPagination
          label="模型"
          total={list.data.total}
          page={page}
          pageSize={pageSize}
          onPage={directory.onPage}
          onPageSize={directory.onPageSize}
          loading={list.isFetching}
        />
      )}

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
