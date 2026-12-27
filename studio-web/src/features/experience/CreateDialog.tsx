import { useEffect, useState } from 'react';
import { LayoutTemplate, X } from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  Field,
  Input,
  Select,
} from '@/shared/ui';
import { HomeThumbnail, homeStyleLabels } from './HomeThumbnail';
import type { AgentChoice, HomeChoice } from './types';

export type CreateExperienceInput = {
  name: string;
  homeId: string;
  applicationId: string;
};

export function CreateExperienceDialog({
  open,
  homes,
  agents,
  agentsPending,
  retryAgents,
  value,
  onChange,
  onHome,
  onSubmit,
  onClose,
  busy,
  error,
  unknown = false,
}: {
  open: boolean;
  homes: HomeChoice[];
  agents: AgentChoice[];
  agentsPending?: boolean;
  retryAgents?: () => void;
  value: CreateExperienceInput;
  onChange: (next: CreateExperienceInput) => void;
  onHome: () => void;
  onSubmit: () => void;
  onClose: () => void;
  busy: boolean;
  error?: string;
  unknown?: boolean;
}) {
  const [discard, setDiscard] = useState(false);
  const [validation, setValidation] = useState('');

  useEffect(() => {
    if (open) setValidation('');
  }, [open]);

  const home = homes.find((item) => item.id === value.homeId);
  const agent = agents.find((item) => item.id === value.applicationId);

  const close = () => {
    if (busy || unknown) return;
    if (value.name || value.homeId || value.applicationId) setDiscard(true);
    else onClose();
  };

  const submit = () => {
    if (!value.name.trim() || !value.homeId || !value.applicationId) {
      setValidation('请填写体验名称，并选择已发布的对话首页与智能体。');
      return;
    }
    setValidation('');
    onSubmit();
  };

  return (
    <>
      <Dialog
        open={open}
        onOpenChange={(next) => {
          if (!next) close();
        }}
      >
        <DialogContent className="ex-dialog ex-create-dialog">
          <header>
            <DialogTitle>新建智能体验</DialogTitle>
            <Button
              variant="ghost"
              size="icon"
              aria-label="关闭新建体验"
              disabled={busy || unknown}
              onClick={close}
            >
              <X />
            </Button>
          </header>
          <DialogDescription className="sr-only">
            创建体验配置，智能体的模型和工具仍在 Agent 操场管理。
          </DialogDescription>

          <div className="ex-create-body">
            <Field label="体验名称" hint="用于工作台列表识别，最多 80 个字符。">
              <Input
                aria-label="体验名称"
                maxLength={80}
                value={value.name}
                disabled={busy || unknown}
                onChange={(event) =>
                  onChange({ ...value, name: event.target.value })
                }
                placeholder="例如：售后服务移动体验"
              />
            </Field>

            <Field
              label="对话首页"
              hint="仅可选择已发布的 AI 对话首页，外观样式与智能体独立管理。"
            >
              <button
                type="button"
                className="ex-home-picker-trigger"
                disabled={busy || unknown}
                onClick={onHome}
              >
                {home ? (
                  <div className="ex-home-picker-trigger-thumb">
                    <HomeThumbnail home={home} compact />
                  </div>
                ) : (
                  <span className="ex-agent-choice-icon" aria-hidden="true">
                    <LayoutTemplate />
                  </span>
                )}
                <span className="ex-home-picker-trigger-copy">
                  <strong>
                    {home ? home.document.name : '请选择已发布首页'}
                  </strong>
                  <small>
                    {home
                      ? `${homeStyleLabels[home.document.style]} · 已发布`
                      : '点击从首页模板库中挑选'}
                  </small>
                </span>
                <span className="ex-home-picker-trigger-action">
                  {home ? '更换' : '选择'}
                </span>
              </button>
            </Field>

            <Field label="绑定智能体">
              <Select
                aria-label="体验智能体"
                value={value.applicationId}
                disabled={busy || unknown || agentsPending || !!retryAgents}
                onValueChange={(applicationId) =>
                  onChange({ ...value, applicationId })
                }
              >
                <option value="">{agentsPending ? '正在读取智能体…' : retryAgents ? '智能体读取失败' : '选择已发布智能体'}</option>
                {agents.map((item) => (
                  <option
                    key={item.id}
                    value={item.id}
                    disabled={!item.available}
                  >
                    {item.name}
                  </option>
                ))}
              </Select>
            </Field>
            {retryAgents && <Button variant="ghost" onClick={retryAgents}>重新读取智能体</Button>}

            {agent && (
              <div className="ex-agent-preview-note">
                {agent.goal || '该智能体暂未填写简介说明。'}
              </div>
            )}

            <ErrorMessage message={validation || error} />

            {unknown && (
              <p role="alert" className="studio-inline-alert">
                创建结果尚未确认，核对时将沿用原提交编号避免重复创建。
              </p>
            )}
          </div>

          <footer>
            <span className="studio-toolbar-spacer" />
            <Button disabled={busy || unknown} onClick={close}>
              取消
            </Button>
            <Button variant="default" disabled={busy} onClick={submit}>
              {busy ? '保存中…' : unknown ? '核对原提交' : '创建体验'}
            </Button>
          </footer>
        </DialogContent>
      </Dialog>

      <Dialog open={discard} onOpenChange={setDiscard}>
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>放弃新建体验？</DialogTitle>
          <DialogDescription>
            当前尚未保存的名称和绑定选择将被丢弃。
          </DialogDescription>
          <div className="dialog-actions">
            <Button onClick={() => setDiscard(false)}>继续编辑</Button>
            <Button
              variant="default"
              onClick={() => {
                setDiscard(false);
                onClose();
              }}
            >
              放弃修改
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </>
  );
}
