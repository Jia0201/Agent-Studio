import type {SkillWorkspaceLimits} from '@agent-studio/contracts/skill-workspace';
import {HelpTooltip} from '@/shared/ui/HelpTooltip';

function capacity(bytes: number) {
  if (bytes % 1048576 === 0) return bytes / 1048576 + ' MiB';
  if (bytes % 1024 === 0) return bytes / 1024 + ' KiB';
  return bytes + ' B';
}

export function SkillLimits({limits}: {limits?: SkillWorkspaceLimits}) {
  if (!limits) return <p className="rw-muted">文件限制暂不可用</p>;
  return <dl className="rw-skill-limits" aria-label="文件限制">
    <div>
      <dt>Agent 最大支持<HelpTooltip label="Agent 上限" content={
        '指 Agent 或团队编译后的定义文件总大小。单个 Skill 的文件合计不能超过 ' + capacity(limits.maxTotalBytes) + '。'
      }/></dt>
      <dd>{limits.maxDefinitionBytes != null ? capacity(limits.maxDefinitionBytes) : '暂未提供'}</dd>
    </div>
    <div><dt>单个文件最大</dt><dd>{capacity(limits.maxFileBytes)}</dd></div>
    <div><dt>最大文件数量</dt><dd>{limits.maxFiles} 个</dd></div>
  </dl>;
}
