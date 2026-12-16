import { useEffect, useState } from 'react';
import {
  Check,
  ChevronLeft,
  ChevronRight,
  LayoutTemplate,
  RefreshCw,
  Search,
  X,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  Input,
} from '@/shared/ui';
import { HomeThumbnail, homeStyleLabels } from './HomeThumbnail';
import type { HomeChoice } from './types';

export function HomePicker({
  open,
  homes,
  selectedId,
  loading,
  error,
  onSelect,
  onClose,
  onManage,
  onRetry,
}: {
  open: boolean;
  homes: HomeChoice[];
  selectedId: string;
  loading: boolean;
  error?: string;
  onSelect: (id: string) => void;
  onClose: () => void;
  onManage: () => void;
  onRetry: () => void;
}) {
  const [search, setSearch] = useState('');
  const [selected, setSelected] = useState(selectedId);
  const [page, setPage] = useState(0);

  useEffect(() => {
    if (open) {
      setSelected(selectedId);
      setSearch('');
      setPage(0);
    }
  }, [open, selectedId]);

  const items = homes.filter((home) =>
    home.document.name.toLowerCase().includes(search.trim().toLowerCase())
  );
  const last = Math.max(0, Math.ceil(items.length / 6) - 1);
  const current = Math.min(page, last);
  const choice = homes.find((home) => home.id === selected);

  return (
    <Dialog
      open={open}
      onOpenChange={(value) => {
        if (!value) onClose();
      }}
    >
      <DialogContent className="ex-dialog ex-home-picker">
        <header>
          <DialogTitle>选择对话首页</DialogTitle>
          <Button
            variant="ghost"
            size="icon"
            aria-label="关闭首页选择"
            onClick={onClose}
          >
            <X />
          </Button>
        </header>
        <DialogDescription className="sr-only">
          选择首页仅修改当前体验配置，原首页模板保持不变。
        </DialogDescription>

        <div className="ex-picker-tools">
          <label className="studio-search-field">
            <Search />
            <Input
              aria-label="搜索首页"
              placeholder="搜索首页名称…"
              value={search}
              onChange={(event) => {
                setSearch(event.target.value);
                setPage(0);
              }}
            />
          </label>
          <span className="studio-toolbar-spacer" />
          <Button variant="ghost" onClick={onManage}>
            <LayoutTemplate />
            管理首页模板
          </Button>
        </div>

        <div className="ex-home-grid">
          {loading ? (
            <div className="ex-state" role="status">
              <span>正在读取首页模板…</span>
            </div>
          ) : error ? (
            <div className="ex-state" role="alert">
              <ErrorMessage message={error} />
              <div className="ex-state-actions">
                <Button onClick={onRetry}>
                  <RefreshCw />
                  重新读取
                </Button>
              </div>
            </div>
          ) : items.length ? (
            items.slice(current * 6, current * 6 + 6).map((home) => (
              <button
                key={home.id}
                className="ex-home-choice"
                type="button"
                aria-label={home.document.name}
                aria-pressed={selected === home.id}
                disabled={!home.available}
                onClick={() => setSelected(home.id)}
              >
                <HomeThumbnail home={home} />
                <div className="ex-home-choice-body">
                  <div className="ex-home-choice-title">
                    <span title={home.document.name}>{home.document.name}</span>
                    {selected === home.id && <Check />}
                  </div>
                  <div className="ex-home-choice-meta">
                    <span>{homeStyleLabels[home.document.style]}</span>
                    <span
                      className={`studio-status ${
                        home.available ? 'studio-status--succeeded' : ''
                      }`}
                    >
                      {home.available ? '已发布' : '尚未发布'}
                    </span>
                  </div>
                </div>
              </button>
            ))
          ) : (
            <div className="ex-state" role="status">
              <span>
                {search ? '没有匹配的首页模板' : '暂无可选择的已发布首页'}
              </span>
              {!search && (
                <div className="ex-state-actions">
                  <Button onClick={onManage}>前往 AI 对话首页</Button>
                </div>
              )}
            </div>
          )}
        </div>

        <footer>
          <div className="ex-pagination">
            <span>共 {items.length} 项</span>
            <Button
              size="icon"
              aria-label="首页上一页"
              disabled={current === 0}
              onClick={() => setPage(current - 1)}
            >
              <ChevronLeft />
            </Button>
            <span>
              {current + 1} / {last + 1}
            </span>
            <Button
              size="icon"
              aria-label="首页下一页"
              disabled={current >= last}
              onClick={() => setPage(current + 1)}
            >
              <ChevronRight />
            </Button>
          </div>
          <span className="studio-toolbar-spacer" />
          <Button onClick={onClose}>取消</Button>
          <Button
            variant="default"
            disabled={!choice?.available}
            onClick={() => {
              onSelect(selected);
              onClose();
            }}
          >
            使用所选首页
          </Button>
        </footer>
      </DialogContent>
    </Dialog>
  );
}
