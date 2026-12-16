import { useState, type FormEvent } from 'react';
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

const CAPABILITIES = [
  '普通调用',
  '流式事件',
  '取消运行',
  '调用级用量',
  '上下文快照',
  '资源溯源',
] as const;

export function ExternalAgentDialog({
  open,
  onOpenChange,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const [name, setName] = useState('');
  const [url, setUrl] = useState('');
  const [goal, setGoal] = useState('');
  const [error, setError] = useState('');

  const handleClose = () => {
    setError('');
    onOpenChange(false);
  };

  const handleSubmit = (event: FormEvent) => {
    event.preventDefault();
    setError('');
    if (!name.trim()) {
      setError('请填写连接名称。');
      return;
    }
    if (!/^https?:\/\/.+/.test(url.trim())) {
      setError('请填写有效的 HTTP 或 HTTPS 服务地址。');
      return;
    }
    if (!goal.trim()) {
      setError('请填写业务目标。');
      return;
    }
    setError('外部接入服务尚未开放，当前输入已保留，尚未保存连接。');
  };

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="as-external-modal">
        <header className="as-external-modal__head">
          <div className="as-external-modal__title">
            <span className="as-external-modal__icon" aria-hidden="true">
              <Link2 />
            </span>
            <div>
              <DialogTitle>接入外部 Agent</DialogTitle>
              <DialogDescription>
                一屏配置外部业务系统入口与能力核验边界，无需多步跳转。
              </DialogDescription>
            </div>
          </div>
          <Button
            size="icon"
            variant="ghost"
            aria-label="关闭接入外部 Agent"
            onClick={handleClose}
          >
            <X />
          </Button>
        </header>

        <form
          className="as-external-modal__form"
          onSubmit={handleSubmit}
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
                  maxLength={80}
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
                    placeholder="https://api.example.com/agent"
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
                  <span>状态：尚未发起</span>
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
                  基础调用与增强观测分别核验，只展示外部系统实际返回的信息。当前接入服务尚未开放，本弹窗不会向输入地址发起请求，也不收集密钥。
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
            <Button variant="outline" onClick={handleClose}>
              取消
            </Button>
            <Button type="submit" variant="default">
              保存连接
            </Button>
          </footer>
        </form>
      </DialogContent>
    </Dialog>
  );
}
