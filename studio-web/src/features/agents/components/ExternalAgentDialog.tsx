import { useEffect, useRef, useState, type FormEvent } from 'react';
import {
  AlertCircle,
  Globe,
  Info,
  Link2,
  ShieldCheck,
  X,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  Input,
} from '@/shared/ui';
import type { ExternalAgentConnectionRecord as Connection } from '@agent-studio/contracts/external-agent-connections';
import { ApiError } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { submissionMayHaveBeenAccepted } from '@/shared/ui/SubmissionFeedback';
import { invalidDraft, saveConnection } from '../lib/externalConnections';

const CAPABILITIES = [
  '普通调用',
  '流式事件',
  '取消运行',
  '调用级用量',
  '上下文快照',
  '资源溯源',
] as const;

export function ExternalAgentDialog({
  draft,
  onClose,
  onSaved,
  refreshList,
}: {
  draft?: Connection;
  onClose: () => void;
  onSaved: (value: Connection) => void;
  refreshList: () => void;
}) {
  const initial = draft?.configuration;
  const [name, setName] = useState(initial?.name ?? '');
  const [url, setUrl] = useState(initial?.url ?? '');
  const [goal, setGoal] = useState(initial?.goal ?? '');
  const [error, setError] = useState('');
  const [discard, setDiscard] = useState(false);
  const [saving, setSaving] = useState(false);
  const [uncertainKey, setUncertainKey] = useState('');
  const [conflict, setConflict] = useState(false);
  const request = useRef<AbortController | null>(null);
  const dirty = name !== (initial?.name ?? '') || url !== (initial?.url ?? '') || goal !== (initial?.goal ?? '');

  useEffect(() => () => request.current?.abort(), []);
  useEffect(() => {
    if (!dirty) return;
    const warn = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  const handleClose = () => {
    if (request.current) return;
    if (dirty) setDiscard(true);
    else onClose();
  };

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault();
    if (request.current || conflict || discard || (!dirty && draft)) return;
    const configuration = {
      name: name.trim(), url: url.trim(), goal: goal.trim(),
      observationMode: initial?.observationMode ?? 'basic',
      credentialAlias: initial?.credentialAlias ?? '',
      timeoutSeconds: initial?.timeoutSeconds ?? 30,
    };
    const problem = invalidDraft(configuration);
    if (problem) {
      setError(problem);
      return;
    }
    const controller = new AbortController();
    request.current = controller;
    const key = uncertainKey || clientUuid();
    setError('');
    setSaving(true);
    try {
      const value = await saveConnection(draft, configuration, key, controller.signal);
      if (!controller.signal.aborted) onSaved(value);
    } catch (cause) {
      if (controller.signal.aborted) return;
      if (submissionMayHaveBeenAccepted(cause)) {
        setUncertainKey(key);
        setError('保存结果未知。可按原请求重试，或关闭后在「外部接入」中核对。');
        refreshList();
      } else if (cause instanceof ApiError && cause.status === 409) {
        setConflict(true);
        setError('保存冲突，请保留需要的内容，关闭后重新打开最新草稿。');
        refreshList();
      } else {
        setUncertainKey('');
        setError(cause instanceof ApiError && cause.status === 403
          ? '当前账号无权保存此连接。'
          : '暂时无法保存，请检查连接名称、业务目标和服务地址。请使用获准的 HTTPS 地址。');
      }
    } finally {
      request.current = null;
      if (!controller.signal.aborted) setSaving(false);
    }
  };

  return (
    <Dialog open onOpenChange={open => { if (!open) handleClose(); }}>
      <DialogContent presentation="sheet" className="as-external-modal">
        <header className="as-external-modal__head">
          <div className="as-external-modal__title">
            <span className="as-external-modal__icon" aria-hidden="true">
              <Link2 />
            </span>
            <div>
              <DialogTitle>{draft ? '编辑连接草稿' : '接入外部 Agent'}</DialogTitle>
              <DialogDescription>
                保存后可在 Agent 操场的「外部接入」中查看和编辑。
              </DialogDescription>
            </div>
          </div>
          <Button
            size="icon"
            variant="ghost"
            aria-label="关闭接入外部 Agent"
            disabled={saving}
            onClick={handleClose}
          >
            <X />
          </Button>
        </header>

        <form
          className="as-external-modal__form"
          onSubmit={handleSubmit}
          onChange={() => { if (!conflict && !uncertainKey) setError(''); }}
          noValidate
        >
          <div className="as-external-modal__body">
            <div className="as-external-grid">
              <label className="as-external-field">
                <span>
                  连接名称 <i>*</i>
                </span>
                <Input
                  id="external-name"
                  placeholder="例如：客服工单路由 Agent"
                  maxLength={120}
                  disabled={saving || !!uncertainKey}
                  value={name}
                  onChange={(event) => setName(event.target.value)}
                />
              </label>

              <label className="as-external-field">
                <span>
                  服务地址 <i>*</i>
                </span>
                <div className="as-external-url-input">
                  <Globe aria-hidden="true" />
                  <Input
                    id="external-url"
                    type="url"
                    maxLength={2048}
                    placeholder="https://api.example.com/agent"
                    disabled={saving || !!uncertainKey}
                    value={url}
                    onChange={(event) => setUrl(event.target.value)}
                  />
                </div>
              </label>
            </div>

            <label className="as-external-field">
              <span>
                业务目标 <i>*</i>
              </span>
              <textarea
                id="external-goal"
                className="as-external-textarea"
                rows={3}
                maxLength={500}
                placeholder="简述该外部智能体负责的业务场景、输入输出范围与使用说明"
                disabled={saving || !!uncertainKey}
                value={goal}
                onChange={(event) => setGoal(event.target.value)}
              />
            </label>

            <section
              className="as-external-section"
              aria-label="能力核验与接入边界"
            >
              <div className="as-external-section__head">
                <strong>
                  <ShieldCheck aria-hidden="true" />
                  <span>能力核验与接入边界</span>
                </strong>
                <span className="as-external-meta-tags">
                  <span>来源：外部接入</span>
                  <span>身份：独立连接</span>
                  <span>状态：{draft ? '草稿 · 修订 ' + draft.revision : '尚未发起'}</span>
                </span>
              </div>

              <div className="as-external-cap-grid">
                {CAPABILITIES.map((label) => (
                  <div className="as-external-cap-item" key={label}>
                    <span>{label}</span>
                    <small>未验证</small>
                  </div>
                ))}
              </div>

              <p className="as-external-hint">
                <Info aria-hidden="true" />
                <span>
                  此处仅保存个人连接草稿，不会访问服务地址或启用调用。请勿填写密钥。
                </span>
              </p>
            </section>

            {error && (
              <div className="as-external-error" role="alert">
                <AlertCircle aria-hidden="true" />
                <span>{error}</span>
              </div>
            )}
          </div>

          <footer className="as-external-modal__footer">
            <Button variant="outline" disabled={saving} onClick={handleClose}>
              取消
            </Button>
            <Button type="submit" variant="default" loading={saving} loadingLabel="保存中…"
              disabled={conflict || (!!draft && !dirty)}>
              {uncertainKey ? '按原请求重试' : '保存草稿'}
            </Button>
          </footer>
        </form>
      </DialogContent>
      <Dialog open={discard} onOpenChange={setDiscard}>
        <DialogContent>
          <DialogTitle>关闭连接草稿？</DialogTitle>
          <DialogDescription>
            {uncertainKey ? '保存结果未知，请关闭后在「外部接入」中核对。' : '当前修改尚未保存，关闭后将丢失本次修改。'}
          </DialogDescription>
          <div className="as-inline-actions">
            <Button variant="outline" onClick={() => setDiscard(false)}>继续编辑</Button>
            <Button onClick={onClose}>{uncertainKey ? '关闭并核对' : '放弃修改'}</Button>
          </div>
        </DialogContent>
      </Dialog>
    </Dialog>
  );
}
