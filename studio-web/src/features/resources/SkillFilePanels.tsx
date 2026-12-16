import {AlertTriangle, ArrowRight, ChevronRight, CircleAlert, CircleCheck, LoaderCircle, X} from 'lucide-react';
import type {SkillDiagnostic, SkillDocument, SkillValidation, SkillWorkspaceLimits} from '@agent-studio/contracts/skill-workspace';
import {Button} from '@/shared/ui';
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

const reasons: Record<string, [string,string]> = {
  F401: ['导入的模块未使用', '移除未使用的导入，或确认代码中是否漏掉了相关调用。'],
  F821: ['变量未定义', '检查变量名拼写、定义位置和导入语句。'],
  PYTHON_ENTRY_REQUIRED: ['缺少 Python 入口', '在运行设置里选择当前包中的 .py 文件。'],
  PYTHON_TARGET_REQUIRED: ['未选择 Python 版本', '在 Skill 配置里选择目标版本。'],
  PYTHON_CHECK_UNAVAILABLE: ['Python 检查服务不可用', '请管理员检查 Ruff 配置后再校验。'],
  SANDBOX_RUNTIME_NOT_AVAILABLE: ['脚本沙箱未启用', '请管理员启用脚本沙箱并为当前空间配置执行策略。'],
  SKILL_SCRIPT_NOT_APPROVED: ['脚本包尚未获批', '在运行设置中核对入口和策略，将当前包摘要提交给管理员审批。'],
  SKILL_REQUIRED: ['缺少 SKILL.md', '请在根目录创建 SKILL.md 并填写使用说明。'],
  SKILL_INSTRUCTIONS_REQUIRED: ['Skill 说明不完整', '请补充 SKILL.md 的正文，并检查内容长度。'],
  UTF8_REQUIRED: ['文件编码不符合要求', '请转换为 UTF-8 后再上传。'],
};
const settings = new Set(['PYTHON_ENTRY_REQUIRED','SKILL_SCRIPT_NOT_APPROVED','SANDBOX_RUNTIME_NOT_AVAILABLE']);

export function SkillDiagnostics({validation, checking, files, onClose, onNavigate, onSettings}: {
  validation?: SkillValidation | null;
  checking: boolean;
  files: SkillDocument['files'];
  onClose: () => void;
  onNavigate: (issue: SkillDiagnostic) => void;
  onSettings?: () => void;
}) {
  const issues = validation?.issues ?? [];
  const errors = issues.filter(issue => issue.severity === 'error').length;
  const warnings = issues.length - errors;
  const StateIcon = checking ? LoaderCircle : validation?.valid ? CircleCheck : CircleAlert;
  return <section className="rw-skill-checks" aria-label="Skill 校验结果">
    <header><strong>校验结果</strong>
      <Button variant="ghost" size="icon" aria-label="关闭校验结果" onClick={onClose}><X/></Button>
    </header>
    <div className="rw-check-list">
      <div className="rw-check-state" role="status" data-state={checking ? 'busy' : validation?.valid ? 'success' : 'error'}>
        <StateIcon/><strong>{checking ? '正在校验…' : validation?.valid ? '校验通过' : '校验未通过'}</strong>
        {!checking && !!issues.length && <span>{errors} 个错误 · {warnings} 个警告</span>}
      </div>
      {!checking && !issues.length && <p className="rw-muted">{validation?.valid
        ? '未发现文件问题。静态校验不会运行脚本。' : '未返回具体原因，请重新校验。'}</p>}
      {!checking && issues.map((issue, index) => {
        const warning = issue.severity === 'warning';
        const Icon = warning ? AlertTriangle : CircleAlert;
        const known = Object.hasOwn(reasons, issue.rule) ? reasons[issue.rule] : undefined;
        const canLocate = files.some(file => file.path === issue.path);
        const showSettings = onSettings && settings.has(issue.rule);
        return <details className="rw-check-item" key={index} data-level={issue.severity}>
          <summary>
            <Icon/>
            <span><b>{warning ? '警告' : '未通过'}</b>{known?.[0] ?? issue.rule}
              {issue.path && <small>{issue.path}{canLocate && !showSettings && ' · 第 ' + issue.line + ' 行'}</small>}
            </span>
            <ChevronRight/>
          </summary>
          <div>
            {known && <code>{issue.rule}</code>}
            <p>{issue.message}</p>
            {known && <p className="rw-muted">{known[1]}</p>}
            {showSettings ? <Button size="sm" variant="ghost" onClick={onSettings}>运行设置<ArrowRight/></Button> :
              canLocate && <Button size="sm" variant="ghost" onClick={() => onNavigate(issue)}>定位到文件<ArrowRight/></Button>}
          </div>
        </details>;
      })}
    </div>
  </section>;
}
