import { useEffect, useState } from 'react';
import { Check, Copy, X } from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  Field,
  Textarea,
} from '@/shared/ui';
import type {
  AccessMode,
  ExperienceCapabilities,
  ExperienceDetail,
  PublishSettings,
} from './types';

export function parseEmbedOrigins(value: string) {
  const output: string[] = [];
  for (const raw of value
    .split(/[\n,]/)
    .map((item) => item.trim())
    .filter(Boolean)) {
    let url: URL;
    try {
      url = new URL(raw);
    } catch {
      throw new Error('请输入完整的网站来源，例如 https://example.com');
    }
    if (
      !['http:', 'https:'].includes(url.protocol) ||
      url.username ||
      url.password ||
      url.pathname !== '/' ||
      url.search ||
      url.hash ||
      url.hostname.includes('*') ||
      (url.protocol === 'http:' &&
        !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)) ||
      url.port === '0'
    ) {
      throw new Error(
        '嵌入来源只能包含协议、域名和端口，不能使用通配符或路径'
      );
    }
    if (!output.includes(url.origin)) output.push(url.origin);
  }
  if (output.length > 32) throw new Error('最多配置 32 个嵌入来源');
  return output;
}

export function PublishDialog({
  open,
  detail,
  capabilities,
  busy,
  error,
  notice,
  unknown = false,
  dirty,
  onClose,
  onPublish,
  onOffline,
}: {
  open: boolean;
  detail: ExperienceDetail;
  capabilities: ExperienceCapabilities;
  busy: boolean;
  error?: string;
  notice?: string;
  unknown?: boolean;
  dirty: boolean;
  onClose: () => void;
  onPublish: (settings: PublishSettings) => void;
  onOffline?: () => void;
}) {
  const published = detail.publication;
  const [accessMode, setAccessMode] = useState<AccessMode>(
    published?.accessMode ?? 'public'
  );
  const [origins, setOrigins] = useState(
    (published?.embedOrigins ?? []).join('\n')
  );
  const [method, setMethod] = useState<'link' | 'iframe' | 'floating'>('link');
  const [validation, setValidation] = useState('');
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (open) {
      setAccessMode(published?.accessMode ?? 'public');
      setOrigins((published?.embedOrigins ?? []).join('\n'));
      setValidation('');
      setCopied(false);
    }
  }, [open, published?.version]);

  const supported =
    accessMode === 'public'
      ? capabilities.publicVisitor
      : capabilities.customerIdentity;
  const code =
    method === 'link'
      ? published?.url
      : method === 'iframe'
        ? published?.iframeCode
        : published?.floatingCode;

  const publish = () => {
    setValidation('');
    try {
      onPublish({ accessMode, embedOrigins: parseEmbedOrigins(origins) });
    } catch (cause) {
      setValidation((cause as Error).message);
    }
  };

  const copy = async () => {
    if (!code) return;
    try {
      await navigator.clipboard.writeText(code);
      setCopied(true);
    } catch {
      setValidation('复制失败，请手动选择并复制。');
    }
  };

  const statusLabel =
    detail.experience.status === 'published'
      ? `已发布 v${published?.version ?? detail.experience.publishedVersion ?? '—'}`
      : detail.experience.status === 'offline'
        ? '已下线'
        : '尚未发布';

  const accessChoices = [
    {
      value: 'public' as const,
      label: '公开访客',
      description: '外部访客可直接通过链接或嵌入入口发起对话。',
      enabled: capabilities.publicVisitor,
    },
    {
      value: 'customer' as const,
      label: '接入方登录用户',
      description: '由接入方后端验证身份并换取一次性票据后进入对话。',
      enabled: capabilities.customerIdentity,
    },
  ];

  return (
    <Dialog
      open={open}
      onOpenChange={(value) => {
        if (!value && !busy) onClose();
      }}
    >
      <DialogContent className="ex-dialog ex-publish-dialog">
        <header>
          <DialogTitle>发布与嵌入</DialogTitle>
          <Button
            variant="ghost"
            size="icon"
            aria-label="关闭发布与嵌入"
            disabled={busy}
            onClick={onClose}
          >
            <X />
          </Button>
        </header>
        <DialogDescription className="sr-only">
          发布固定首页和智能体版本，为外部用户设置访问方式及嵌入许可。
        </DialogDescription>

        <div className="ex-publish-scroll">
          <section className="ex-publish-section">
            <h3>发布版本快照</h3>
            <dl className="ex-publish-facts">
              <div className="ex-publish-fact-card">
                <dt>当前状态</dt>
                <dd>{statusLabel}</dd>
              </div>
              <div className="ex-publish-fact-card">
                <dt>首页固定版本</dt>
                <dd className="ex-mono">
                  {published?.homeVersionId ?? '发布时自动固定'}
                </dd>
              </div>
              <div className="ex-publish-fact-card">
                <dt>智能体固定版本</dt>
                <dd className="ex-mono">
                  {published?.applicationVersionId ?? '发布时自动固定'}
                </dd>
              </div>
            </dl>
            {dirty && (
              <p className="studio-inline-alert" role="status">
                当前草稿存在未保存修改，请先保存体验配置再执行发布。
              </p>
            )}
          </section>

          <section className="ex-publish-section">
            <h3>访问方式</h3>
            <div className="ex-access-options">
              {accessChoices.map((choice) => {
                const selected = accessMode === choice.value;
                return (
                  <label
                    key={choice.value}
                    className={`ex-access-card${selected ? ' is-selected' : ''}${
                      !choice.enabled ? ' is-disabled' : ''
                    }`}
                  >
                    <input
                      type="radio"
                      name="experience-access"
                      value={choice.value}
                      checked={selected}
                      disabled={!choice.enabled || busy || unknown}
                      onChange={() => setAccessMode(choice.value)}
                    />
                    <span className="ex-access-card-copy">
                      <strong>
                        {choice.label}
                        {!choice.enabled && (
                          <span className="studio-status">尚未开放</span>
                        )}
                      </strong>
                      <small>{choice.description}</small>
                    </span>
                  </label>
                );
              })}
            </div>
            {accessMode === 'customer' && (
              <p className="ex-muted">
                需由客户后端验证用户身份并交换一次性票据，复制嵌入代码不代表身份接入已完成。
              </p>
            )}
          </section>

          <section className="ex-publish-section">
            <h3>嵌入许可</h3>
            <Field
              label="允许嵌入的网站来源"
              hint="每行填写一个完整来源（协议 + 域名 + 端口），例如 https://example.com，最多 32 个。"
            >
              <Textarea
                aria-label="允许嵌入的网站来源"
                value={origins}
                onChange={(event) => setOrigins(event.target.value)}
                disabled={busy || unknown}
                rows={3}
                placeholder="https://example.com"
              />
            </Field>
          </section>

          <section className="ex-publish-section">
            <div className="ex-embed-header">
              <h3>接入方式</h3>
              <div
                className="ex-embed-tabs"
                role="tablist"
                aria-label="接入方式"
              >
                {(
                  [
                    ['link', '独立链接'],
                    ['iframe', '页面嵌入'],
                    ['floating', '悬浮入口'],
                  ] as const
                ).map(([value, label]) => (
                  <button
                    key={value}
                    type="button"
                    role="tab"
                    aria-selected={method === value}
                    disabled={value === 'floating' && !capabilities.floating}
                    onClick={() => {
                      setMethod(value);
                      setCopied(false);
                    }}
                  >
                    {label}
                  </button>
                ))}
              </div>
            </div>

            <p className="ex-muted">
              {method === 'link'
                ? '在手机或桌面浏览器中直接打开同一体验地址。'
                : method === 'iframe'
                  ? '将同一 H5 嵌入指定页面容器，宿主站点需配置在上方嵌入许可范围内。'
                  : '在目标页面通过悬浮按钮展开同一 H5 体验。'}
            </p>

            {published && code ? (
              <>
                <div className="ex-code-panel">
                  <div className="ex-code-label">
                    <span>
                      {method === 'link' ? '当前对外地址' : '当前发布的接入代码'}
                    </span>
                    <Button
                      disabled={detail.experience.status !== 'published'}
                      onClick={() => void copy()}
                    >
                      {copied ? <Check /> : <Copy />}
                      {copied ? '已复制' : '复制'}
                    </Button>
                  </div>
                  <Textarea
                    aria-label={method === 'link' ? '对外体验地址' : '嵌入代码'}
                    readOnly
                    value={code}
                    rows={method === 'link' ? 2 : 5}
                  />
                </div>
                {detail.experience.status === 'offline' && (
                  <p className="studio-inline-alert" role="status">
                    体验当前已下线，对外入口不可访问；重新发布后将恢复服务。
                  </p>
                )}
              </>
            ) : (
              <div className="ex-unpublished">
                {published
                  ? '当前接入方式尚未返回可用信息。'
                  : '首次发布成功后，将在此生成对外体验链接与嵌入代码。'}
              </div>
            )}
          </section>

          <ErrorMessage message={validation || error} />
          {notice && (
            <p className="ex-muted" role="status">
              {notice}
            </p>
          )}
          {unknown && (
            <p role="alert" className="studio-inline-alert">
              发布结果尚未确认。请核对原提交，不要创建新的发布请求。
            </p>
          )}
        </div>

        <footer>
          {onOffline && detail.experience.status === 'published' && (
            <Button
              className="ex-danger-btn"
              disabled={busy || unknown}
              onClick={onOffline}
            >
              下线体验
            </Button>
          )}
          <span className="studio-toolbar-spacer" />
          <Button disabled={busy} onClick={onClose}>
            关闭
          </Button>
          <Button
            variant="default"
            disabled={busy || dirty || !capabilities.publish || !supported}
            onClick={publish}
          >
            {busy
              ? '发布中…'
              : unknown
                ? '核对原发布'
                : published
                  ? '更新发布'
                  : '发布体验'}
          </Button>
        </footer>
      </DialogContent>
    </Dialog>
  );
}
