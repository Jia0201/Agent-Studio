import { useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { RotateCcw, Save, ShieldCheck, X } from 'lucide-react';
import {
  A2UI_BASIC_CATALOG_ENTRIES, A2UI_DEMO_PRESETS, A2UI_REQUIRED_COMPONENTS,
  DEFAULT_A2UI_WORKSPACE_SETTINGS, a2uiWorkspaceSettingsSchema, parseA2uiMessages,
  type A2uiWorkspaceSettings, type A2uiWorkspaceSettingsRecord,
} from '@agent-studio/contracts/a2ui';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription, ErrorMessage, Field, Input, Select } from '@/shared/ui';
import { A2uiSurfaceBlock } from '@/shared/ui/A2uiMessage';
import { a2uiSettingsQueryKey, saveA2uiSettings } from '@/shared/api/a2uiApi';
import { cardError } from './cardDraft';

const BRAND_COLORS = [
  { label: '经典蓝', hex: '#2563eb' },
  { label: '翡翠绿', hex: '#059669' },
  { label: '靛青紫', hex: '#4f46e5' },
  { label: '琥珀橙', hex: '#d97706' },
  { label: '玫瑰红', hex: '#e11d48' },
  { label: '石墨灰', hex: '#334155' },
] as const;

const COMPONENT_CATEGORY_LABELS = {
  layout: '布局容器',
  content: '内容展示',
  input: '交互输入',
} as const;

export function CardThemeDialog({ record, onClose, onSaved }: {
  record: A2uiWorkspaceSettingsRecord;
  onClose: () => void;
  onSaved: () => void;
}) {
  const client = useQueryClient();
  const [base] = useState(record);
  const [themeDraft, setThemeDraft] = useState(base.settings);
  const [themeDirty, setThemeDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [discard, setDiscard] = useState(false);
  const close = () => {
    if (!busy) themeDirty ? setDiscard(true) : onClose();
  };

  const updateTheme = (patch: Partial<A2uiWorkspaceSettings>) => {
    setThemeDraft((current) => ({ ...current, ...patch }));
    setThemeDirty(true);
  };

  const toggleComponent = (name: string) => {
    if ((A2UI_REQUIRED_COMPONENTS as readonly string[]).includes(name)) return;
    const exists = themeDraft.allowedComponents.includes(name);
    const next = exists
      ? themeDraft.allowedComponents.filter((item) => item !== name)
      : [...themeDraft.allowedComponents, name];
    updateTheme({ allowedComponents: next });
  };

  const handleSaveTheme = async () => {
    const parsed = a2uiWorkspaceSettingsSchema.safeParse(themeDraft);
    if (!parsed.success) {
      setError(parsed.error.issues[0].message);
      return;
    }
    setBusy(true);
    setError('');

    try {
      const updated = await saveA2uiSettings(
        parsed.data,
        base.revision
      );
      client.setQueryData(a2uiSettingsQueryKey, updated);
      setThemeDraft(updated.settings);
      setThemeDirty(false);
      onSaved();
    } catch (cause) {
      setError(cardError(cause));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="card-modal card-theme-modal">
        <header className="card-modal-head">
          <div>
            <DialogTitle>主题与组件白名单</DialogTitle>
            <DialogDescription>调整默认外观与可用组件，单独配色的卡片保留自己的颜色。</DialogDescription>
          </div>
          <Button variant="ghost" size="icon" aria-label="关闭主题设置" onClick={close} disabled={busy}><X /></Button>
        </header>
        <div className="card-modal-scroll">
          <div className="a2ui-workbench">
            <div className="a2ui-editor-form">
              <section className="a2ui-panel">
                <h3>空间默认主题</h3>
                <Field label="品牌主色">
                  <div className="a2ui-color-row">
                    {BRAND_COLORS.map((swatch) => (
                      <button
                        key={swatch.hex}
                        type="button"
                        className="a2ui-color-swatch"
                        aria-pressed={
                          themeDraft.primaryColor.toLowerCase() === swatch.hex
                        }
                        onClick={() => updateTheme({ primaryColor: swatch.hex })}
                      >
                        <span style={{ background: swatch.hex }} />
                        {swatch.label}
                      </button>
                    ))}
                    <Input
                      aria-label="自定义十六进制主题色"
                      className="a2ui-hex-input"
                      maxLength={7}
                      value={themeDraft.primaryColor}
                      onChange={(event) =>
                        updateTheme({ primaryColor: event.target.value })
                      }
                    />
                  </div>
                </Field>
                <div className="a2ui-form-row">
                  <Field label="卡片圆角风格">
                    <Select
                      aria-label="卡片圆角风格"
                      value={themeDraft.borderRadius}
                      onValueChange={(value) =>
                        updateTheme({
                          borderRadius: value as A2uiWorkspaceSettings['borderRadius'],
                        })
                      }
                    >
                      <option value="sm">紧凑直角（8px）</option>
                      <option value="md">标准圆角（12px）</option>
                      <option value="lg">柔和圆角（16px）</option>
                    </Select>
                  </Field>
                  <Field label="信息排版密度">
                    <Select
                      aria-label="信息排版密度"
                      value={themeDraft.density}
                      onValueChange={(value) =>
                        updateTheme({
                          density: value as A2uiWorkspaceSettings['density'],
                        })
                      }
                    >
                      <option value="comfortable">舒适（推荐）</option>
                      <option value="compact">紧凑（高密度业务数据）</option>
                    </Select>
                  </Field>
                </div>
              </section>

              <section className="a2ui-panel">
                <header className="a2ui-panel__head">
                  <div>
                    <h3>
                      <ShieldCheck aria-hidden="true" />
                      允许使用的组件（{themeDraft.allowedComponents.length} / {A2UI_BASIC_CATALOG_ENTRIES.length}）
                    </h3>
                    <small>
                      生成与保存卡片时会检查这些组件。修改配置后，请检查旧卡片的兼容性。
                    </small>
                  </div>
                </header>
                {(['layout', 'content', 'input'] as const).map((group) => (
                  <div key={group} className="a2ui-whitelist-group">
                    <h4>{COMPONENT_CATEGORY_LABELS[group]}</h4>
                    <div className="a2ui-whitelist-grid">
                      {A2UI_BASIC_CATALOG_ENTRIES.filter(
                        (entry) => entry.category === group
                      ).map((entry) => {
                        const locked = (
                          A2UI_REQUIRED_COMPONENTS as readonly string[]
                        ).includes(entry.name);
                        const enabled = themeDraft.allowedComponents.includes(
                          entry.name
                        );
                        return (
                          <label
                            key={entry.name}
                            className={`a2ui-whitelist-item${enabled ? ' is-on' : ''}`}
                          >
                            <input
                              type="checkbox"
                              checked={enabled}
                              disabled={locked}
                              onChange={() => toggleComponent(entry.name)}
                            />
                            <div>
                              <strong>
                                <code>{entry.name}</code> · {entry.label}
                                {locked && <em>核心必选</em>}
                              </strong>
                              <small>{entry.summary}</small>
                            </div>
                          </label>
                        );
                      })}
                    </div>
                  </div>
                ))}
              </section>
            </div>

            <aside className="a2ui-workbench-preview">
              <div className="studio-preview-chrome">
                <span />
                <span />
                <span />
              </div>
              <header>
                <strong>主题实时效果预览</strong>
                <span className="studio-status">
                  {themeDirty ? '待保存草稿' : '当前生效主题'}
                </span>
              </header>
              <div className="a2ui-preview-canvas">
                <A2uiSurfaceBlock
                  messages={parseA2uiMessages(A2UI_DEMO_PRESETS[0].jsonl)}
                  themeSettings={themeDraft}
                />
              </div>
            </aside>
          </div>
        </div>
        <footer className="card-modal-actions">
          <ErrorMessage message={error} />
          {discard ? <>
            <span>有未保存的设置，确定放弃吗？</span>
            <Button onClick={() => setDiscard(false)}>继续编辑</Button>
            <Button onClick={onClose}>放弃更改</Button>
          </> : <>
            <Button variant="ghost" disabled={busy} onClick={() => {
              setThemeDraft(DEFAULT_A2UI_WORKSPACE_SETTINGS);
              setThemeDirty(true);
            }}><RotateCcw />恢复默认</Button>
            <Button variant="default" loading={busy} loadingLabel="保存中…" disabled={busy || !themeDirty}
              onClick={() => void handleSaveTheme()}><Save />保存设置</Button>
          </>}
        </footer>
      </DialogContent>
    </Dialog>
  );
}
