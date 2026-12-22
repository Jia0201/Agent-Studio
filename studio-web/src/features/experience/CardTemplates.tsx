import { useMemo, useState } from 'react';
import { ArrowUpRight, ChevronLeft, ChevronRight, Download, Search, X } from 'lucide-react';
import {
  A2UI_CARD_CATEGORIES, A2UI_CARD_CATEGORY_LABELS, A2UI_DEMO_PRESETS, parseA2uiMessages,
  type A2uiCardGuide, type A2uiDemoPreset, type A2uiWorkspaceSettings,
} from '@agent-studio/contracts/a2ui';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Select } from '@/shared/ui';
import { A2uiSurfaceBlock } from '@/shared/ui/A2uiMessage';
import { initialCard } from './cardDraft';

export function CardThumbnail({ guide, theme, onOpen }: {
  guide: A2uiCardGuide;
  theme: A2uiWorkspaceSettings;
  onOpen: () => void;
}) {
  const messages = useMemo(() => parseA2uiMessages(guide.a2uiJsonl, { strict: true }), [guide.a2uiJsonl]);
  return (
    <div className="a2ui-guide-preview" data-category={guide.category}>
      <div inert><A2uiSurfaceBlock messages={messages} themeSettings={theme} /></div>
      <button type="button" aria-label={`查看 ${guide.name}`} onClick={onOpen} />
    </div>
  );
}

export function CardPager({ page, count, size, onChange, onSize }: {
  page: number;
  count: number;
  size: number;
  onChange: (page: number) => void;
  onSize?: (size: number) => void;
}) {
  const pages = Math.max(1, Math.ceil(count / size));
  return (
    <nav aria-label="分页" className="card-pager">
      <span>共 {count} {onSize ? '张卡片' : '个模板'}</span>
      {onSize && <Select aria-label="每页数量" value={size} onValueChange={value => onSize(Number(value))}>
        {[6, 12, 24].map(n => <option key={n} value={n}>每页 {n} 张</option>)}
      </Select>}
      <Button size="icon" aria-label="上一页" disabled={page <= 1} onClick={() => onChange(page - 1)}><ChevronLeft /></Button>
      <span aria-live="polite">{page} / {pages}</span>
      <Button size="icon" aria-label="下一页" disabled={page >= pages} onClick={() => onChange(page + 1)}><ChevronRight /></Button>
    </nav>
  );
}

export function CardCategorySelect({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  return (
    <Select aria-label="卡片业务分类" value={value} onValueChange={onChange}>
      <option value="all">全部分类</option>
      {A2UI_CARD_CATEGORIES.map(key => <option key={key} value={key}>{A2UI_CARD_CATEGORY_LABELS[key]}</option>)}
    </Select>
  );
}

export function CardTemplates({ theme, onClose, onSelect, onImport, replacing }: {
  theme: A2uiWorkspaceSettings;
  onClose: () => void;
  onSelect: (preset: A2uiDemoPreset) => void;
  replacing?: boolean;
  onImport?: (templates: readonly A2uiDemoPreset[]) => void;
}) {
  const [confirmImport, setConfirmImport] = useState(false);
  const [search, setSearch] = useState('');
  const [category, setCategory] = useState('all');
  const [page, setPage] = useState(1);
  const [selected, setSelected] = useState<A2uiDemoPreset>();
  const templates = A2UI_DEMO_PRESETS.filter(item =>
    (category === 'all' || category === item.category) &&
    (item.title + item.description).toLowerCase().includes(search.trim().toLowerCase()));
  const size = 6;
  return (
    <Dialog open onOpenChange={open => { if (!open) onClose(); }}>
      <DialogContent className="card-modal card-template-modal">
        <header className="card-modal-head">
          <div>
            <DialogTitle>{selected?.title ?? '卡片模板'}</DialogTitle>
            <DialogDescription>{selected?.description ?? '选择模板查看交互效果，使用后可自由修改内容与样式。'}</DialogDescription>
          </div>
          <Button size="icon" variant="ghost" aria-label="关闭模板" onClick={onClose}><X /></Button>
        </header>
        {confirmImport && onImport ? <>
          <div className="card-modal-scroll">
            <h3>将这 {templates.length} 个模板导入为个人草稿？</h3>
            <p>已创建的同名卡片会跳过。草稿不会自动发布。</p>
            <ul className="card-import-list">{templates.map(preset => <li key={preset.id}>{preset.title}</li>)}</ul>
          </div>
          <footer className="card-modal-actions">
            <Button onClick={() => setConfirmImport(false)}>取消</Button>
            <Button variant="default" onClick={() => onImport(templates)}>确认导入</Button>
          </footer>
        </> : selected ? <>
          <div className="card-modal-scroll card-template-stage">
            <div><A2uiSurfaceBlock themeSettings={theme} messages={parseA2uiMessages(selected.jsonl)} /></div>
          </div>
          <footer className="card-modal-actions">
            <Button variant="ghost" onClick={() => setSelected(undefined)}><ChevronLeft />全部模板</Button>
            <span>{replacing ? '将替换当前内容和数据，可撤回。' : '模板中的操作仅供预览。'}</span>
            <Button variant="default" onClick={() => onSelect(selected)}>{replacing ? '替换为此模板' : '使用此模板'}</Button>
          </footer>
        </> : <>
          <div className="a2ui-filter-bar">
            <label className="studio-search-field">
              <Search /><Input type="search" aria-label="搜索模板" placeholder="搜索名称或场景" value={search}
                onChange={event => { setSearch(event.target.value); setPage(1); }} />
            </label>
            <CardCategorySelect value={category} onChange={value => { setCategory(value); setPage(1); }} />
            {onImport && <Button variant="ghost" className="card-import" disabled={!templates.length} onClick={() => setConfirmImport(true)}>
              <Download />批量导入
            </Button>}
          </div>
          <div key={page + ':' + category + ':' + search} className="card-modal-scroll">
            {templates.length ? <div className="a2ui-guide-grid">
              {templates.slice((page - 1) * size, page * size).map(preset => (
                <article className="a2ui-guide-card" key={preset.id}>
                  <CardThumbnail guide={initialCard(preset)} theme={theme} onOpen={() => setSelected(preset)} />
                  <footer className="card-template-caption">
                    <strong>{preset.title}</strong>
                    <Button size="sm" variant="ghost" onClick={() => replacing ? setSelected(preset) : onSelect(preset)}>
                      {replacing ? '查看' : '使用模板'}<ArrowUpRight />
                    </Button>
                  </footer>
                </article>
              ))}
            </div> : <p className="studio-empty-inline">没有符合条件的模板</p>}
          </div>
          <CardPager count={templates.length} size={size} page={page} onChange={setPage} />
        </>}
      </DialogContent>
    </Dialog>
  );
}
