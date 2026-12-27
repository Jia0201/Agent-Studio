import {useState} from 'react';
import {Bot, Check, ChevronDown, ImagePlus, Search} from 'lucide-react';
import {AgentAvatar} from '@/features/agents/components/AgentIconPicker';
import {MobileStyleMark} from './MobileStyleMark';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import type {AgentApplicationList} from '@agent-studio/contracts/legacy/agent/applications';
import type {MobileHome} from '@agent-studio/contracts/legacy/agent/mobile-home';
import {api} from '@/shared/api/client';
import type {useIconUpload} from '@/shared/lib/useIconUpload';
import {Button, Field, Input, Popover, PopoverContent, PopoverTrigger, StudioQueryError, Textarea} from '@/shared/ui';
import {directoryScope} from './api/directory';

export const mobileStyles: Record<MobileHome['style'], string> = {
  chatgpt: 'ChatGPT',
  doubao: '豆包',
  gemini: 'Gemini',
  qwen: '千问',
  deepseek: 'DeepSeek',
};

function Toggle({label, checked, onChange}: {
  label: string;
  checked: boolean;
  onChange?: (value: boolean) => void;
}) {
  return (
    <label className="mh-toggle">
      <span>{label}</span>
      <input type="checkbox" role="switch" aria-label={label} checked={checked}
        disabled={!onChange} onChange={event => onChange?.(event.target.checked)} />
    </label>
  );
}

function AgentField({value, onSelect}: {
  value: string | null;
  onSelect: (id: string | null) => void;
}) {
  const client = useQueryClient();
  const [open, setOpen] = useState(false);
  const [search, setSearch] = useState('');
  const applications = useQuery({
    queryKey: ['mobile-home-applications', ...directoryScope(client)],
    queryFn: ({signal}) => api<AgentApplicationList>('/agent-applications?limit=100', {signal}),
    enabled: open || !!value,
    staleTime: 30_000,
  });
  const agents = applications.data?.items ?? [];
  const selected = agents.find(item => item.id === value);
  const keyword = search.trim().toLowerCase();
  const matches = agents.filter(item => item.name.toLowerCase().includes(keyword));
  const choose = (id: string | null) => {
    onSelect(id);
    setOpen(false);
  };
  return (
    <div className="field mh-agent-field">
      <span>默认智能体</span>
      <Popover open={open} onOpenChange={next => { setSearch(''); setOpen(next); }}>
        <PopoverTrigger asChild>
          <button type="button" className="mh-agent-trigger" aria-label="默认智能体">
            <span className="mh-agent-icon">{selected ? <AgentAvatar icon={selected.icon} /> : <Bot />}</span>
            <span>{selected?.name ?? (!value ? '体验时选择' : applications.isPending ? '正在读取…' : '当前智能体不在列表中')}</span>
            <ChevronDown aria-hidden="true" />
          </button>
        </PopoverTrigger>
        <PopoverContent align="start" sideOffset={6} className="mh-agent-picker-popover" aria-label="选择默认智能体"
          onKeyDown={event => {
            if (!['ArrowUp', 'ArrowDown'].includes(event.key)) return;
            const targets = Array.from(event.currentTarget.querySelectorAll<HTMLElement>('input, button:not(:disabled)'));
            const current = targets.indexOf(event.target as HTMLElement);
            const step = event.key === 'ArrowDown' ? 1 : -1;
            targets[(current + step + targets.length) % targets.length]?.focus();
            event.preventDefault();
          }}>
          <label className="mh-agent-search">
            <Search aria-hidden="true" />
            <Input aria-label="搜索智能体" placeholder="搜索智能体" maxLength={120} value={search}
              onChange={event => setSearch(event.target.value)} />
          </label>
          <div className="mh-agent-choices">
            {!keyword && <button type="button" aria-pressed={!value} onClick={() => choose(null)}>
              <span className="mh-agent-icon"><Bot /></span>
              <span>体验时选择</span>
              {!value && <Check aria-hidden="true" />}
            </button>}
            {applications.isPending ? <p role="status">正在读取…</p> : applications.error ? (
              <StudioQueryError error={applications.error} retry={() => applications.refetch()} />
            ) : matches.length ? matches.map(item => (
              <button type="button" key={item.id} aria-pressed={item.id === value} onClick={() => choose(item.id)}>
                <span className="mh-agent-icon"><AgentAvatar icon={item.icon} /></span>
                <span>{item.name}</span>
                {item.id === value && <Check aria-hidden="true" />}
              </button>
            )) : <p role="status">{keyword ? '未找到智能体' : '暂无智能体'}</p>}
          </div>
        </PopoverContent>
      </Popover>
    </div>
  );
}

export function HomeConfiguration({draft, disabled, change, iconUpload, questions, onQuestions}: {
  draft: MobileHome;
  disabled: boolean;
  iconUpload: ReturnType<typeof useIconUpload>;
  change: <K extends keyof MobileHome>(key: K, value: MobileHome[K]) => void;
  questions: string;
  onQuestions: (text: string) => void;
}) {
  return (
    <fieldset className="mh-config-scroll mh-config-fieldset" disabled={disabled} aria-label="首页配置">
      <section className="mh-config-panel">
        <h2>基础设置</h2>
        <div className="mh-field-pair mh-basic-fields">
          <AgentField value={draft.applicationId} onSelect={value => change('applicationId', value)} />
          <Field label="应用显示名称">
            <Input aria-label="首页应用显示名称" maxLength={64} value={draft.name}
              onChange={event => change('name', event.target.value)} />
          </Field>
          <Field label="输入框占位文字">
            <Input value={draft.inputPlaceholder} maxLength={80}
              onChange={event => change('inputPlaceholder', event.target.value)} />
          </Field>
          <div className="field mh-style-field">
            <span>首页风格</span>
            <div className="mh-style-options" role="radiogroup" aria-label="首页风格">
              {(Object.keys(mobileStyles) as MobileHome['style'][]).map(style => (
                <label key={style} className={`mh-phone--${style}`}>
                  <input className="sr-only" type="radio" name="home-style" value={style}
                    checked={draft.style === style} onChange={() => change('style', style)} />
                  <MobileStyleMark style={style} />
                  {mobileStyles[style]}
                </label>
              ))}
            </div>
          </div>
        </div>
      </section>
      <section className="mh-config-panel">
        <div className="mh-welcome-heading">
          <h2>首屏内容</h2>
          <div className="mh-icon-actions">
            <input {...iconUpload.input} aria-label="上传首页图标" />
            <Button type="button" variant="outline" disabled={iconUpload.busy} onClick={iconUpload.choose}>
              <ImagePlus aria-hidden="true" />
              {iconUpload.busy ? '上传中…' : draft.iconAssetId ? '更换图标' : '上传图标'}
            </Button>
            {draft.iconAssetId && (
              <Button type="button" variant="ghost" disabled={iconUpload.busy} onClick={() => {
                iconUpload.clearError();
                change('iconAssetId', undefined);
              }}>恢复默认</Button>
            )}
          </div>
        </div>
        {iconUpload.error && <p className="mh-icon-error" role="alert">{iconUpload.error}</p>}
        <div className="mh-field-pair">
          <Field label="首屏文字">
            <Input value={draft.title} maxLength={64} onChange={event => change('title', event.target.value)} />
          </Field>
          <Field label="补充文字">
            <Input value={draft.description} maxLength={120} placeholder="选填"
              onChange={event => change('description', event.target.value)} />
          </Field>
          <Field label="快捷提问">
            <Textarea rows={2} value={questions} placeholder="每行一条，最多 6 条"
              onChange={event => onQuestions(event.target.value)} />
          </Field>
        </div>
      </section>
      <section className="mh-config-panel mh-input-options" aria-label="输入与会话">
        <Toggle label="会话记录" checked={draft.showHistory} onChange={value => change('showHistory', value)} />
        <Toggle label="会话附件" checked={draft.showAttachments} onChange={value => change('showAttachments', value)} />
        <Toggle label="语音输入" checked={false} />
      </section>
    </fieldset>
  );
}
