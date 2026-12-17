import { Hand, ShieldCheck, Zap } from 'lucide-react';
import { ModePicker } from '@/shared/ui/ModePicker';
import type { ScriptModeControl } from '../hooks/useAgentPython';
import '../styles/script-mode.css';

const scriptModes = {
  auto: { label: '按需执行', icon: ShieldCheck, help: '本轮有附件可自动执行，无附件先确认' },
  confirm: { label: '每次确认', icon: Hand, help: '每次执行前都先征求你的确认' },
  full: { label: '最大权限', icon: Zap, help: '允许在沙箱内自动执行，无需确认' },
};

export function ScriptModePicker({control, disabled}: {control: ScriptModeControl; disabled?: boolean}) {
  return <ModePicker className="as-script-mode" choices={scriptModes} mode={control.mode}
    onChange={control.setMode} disabled={disabled} prefix="权限策略" title="权限策略"
    triggerLabel="权限策略"
    footer="每轮最多执行一次，仅限独立禁网沙箱，无法访问主机。新会话恢复按需执行。"/>;
}
