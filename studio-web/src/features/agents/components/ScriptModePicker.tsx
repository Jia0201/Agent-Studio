import { HelpTooltip, Select } from '@/shared/ui';
import type { ScriptMode, ScriptModeControl } from '../hooks/useAgentPython';
import '../styles/script-mode.css';

const options: ReadonlyArray<{value: ScriptMode; label: string}> = [
  {value: 'auto', label: '按需执行'},
  {value: 'confirm', label: '每次确认'},
  {value: 'full', label: '最大权限'},
];

export function ScriptModePicker({control, disabled}: {control: ScriptModeControl; disabled?: boolean}) {
  return <div className="as-script-mode" data-mode={control.mode}>
    <span>Python</span>
    <Select aria-label="Python 脚本权限" value={control.mode} disabled={disabled}
      onValueChange={next => {
        const option = options.find(item => item.value === next);
        if (option) control.setMode(option.value);
      }}>
      {options.map(({value, label}) => <option key={value} value={value}>{label}</option>)}
    </Select>
    <HelpTooltip label="Python 脚本权限"
      content="每次执行都使用一次性独立禁网沙箱，每轮最多一次。默认按需执行，本轮有附件时可自动运行，无附件时先确认。每次确认会在执行前询问。最大权限允许自动运行，不授予联网或主机权限。"/>
  </div>;
}
