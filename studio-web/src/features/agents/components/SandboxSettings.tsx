import { ChevronDown, ShieldCheck } from 'lucide-react';
import { Select } from '@/shared/ui';
import { defaultSandbox, type SandboxPolicy as Policy } from '../creation/draftSettings';
import '../styles/sandbox-settings.css';

const languages = { python: 'Python', node: 'JavaScript (Node.js)', java: 'Java', shell: 'Shell' };
const options = { skills: '执行已绑定的 Skill 脚本', read: '读取附件', write: '生成下载文件', workspace: '跨轮保留工作区' };

export function SandboxSettings({ value = defaultSandbox(), onChange, disabled }: {
  value?: Policy; onChange: (policy: Policy) => void; disabled: boolean;
}) {
  return <details open className="as-builder-option as-builder-limits">
    <summary><ShieldCheck aria-hidden="true"/>沙箱权限<ChevronDown aria-hidden="true" className="as-builder-limits__chevron"/></summary>
    <fieldset className="as-sandbox-settings" disabled={disabled}>
      <div className="as-sandbox-mode">
        <span>自主编程</span>
        <Select aria-label="自主编程" disabled={disabled} value={value.mode}
          onValueChange={mode => onChange({...value, mode: mode as Policy['mode']})}>
          <option value="disabled">禁止执行</option>
          <option value="auto">按需执行</option>
          <option value="confirm">每次确认</option>
          <option value="full">最大权限（限沙箱）</option>
        </Select>
      </div>
      {value.mode === 'auto' && <p>按需执行时，带附件的请求可自动运行，没有附件时需要确认。每轮最多依次执行 6 次，所有语言共用额度。</p>}
      <div>{(Object.keys(languages) as Policy['languages']).map(key =>
        <label key={key}><input type="checkbox" checked={value.languages.includes(key)}
          disabled={value.mode === 'disabled'} onChange={e => onChange({...value, languages: e.target.checked
            ? [...value.languages, key] : value.languages.filter(item => item !== key)})}/>{languages[key]}</label>)}</div>
      <div>{(Object.keys(options) as (keyof typeof options)[]).map(key =>
        <label key={key}><input type="checkbox" checked={value[key]}
          onChange={e => onChange({...value, [key]: e.target.checked})}/>{options[key]}</label>)}</div>
      <p>执行范围受管理员批准的镜像和策略限制。脚本禁网，仅使用预装依赖。工作区保留临时脚本和文件，最后使用满 7 天后清理。</p>
    </fieldset>
  </details>;
}
