import {Button} from '@/shared/ui';
import {environmentProblem} from '../lib/skillExecution';
import type {SkillBuilder} from './useSkillBuilder';

export function SkillChecks({b}: {b: SkillBuilder}) {
  const problems = b.validation?.issues ?? [];
  const runtimeIssues = problems.filter(i => environmentProblem(i.rule));
  const missingCheck = problems.some(i => i.rule === 'PYTHON_CHECK_UNAVAILABLE');
  const findings = problems.filter(i => !environmentProblem(i.rule) && i.rule !== 'PYTHON_CHECK_UNAVAILABLE');
  const staticFailed = findings.some(i => i.severity === 'error');
  return <details className="sb-checks">
    <summary className="sb-problem">文件检查未通过</summary>
    {missingCheck && <p>Python 文件尚未完成检查。</p>}
    {findings.map((issue,i) => <p key={i} className={issue.severity === 'error' ? 'sb-problem' : ''}>
      {issue.path} · {issue.line} 行　{issue.message}</p>)}
    {runtimeIssues.map((issue,i) => <p key={i} className={issue.severity === 'error' ? 'sb-problem' : ''}>
      {environmentProblem(issue.rule)?.join('。')}</p>)}
    {staticFailed && <Button size="sm" variant="ghost" disabled={b.shortcutBlocked}
      title={b.materials.length ? '请先发送或移除物料' : '发送检查问题给助手'} onClick={() => {
      b.send(('请修复以下检查问题，保留原有业务规则。\n' +
        findings.map(i => i.path + ' 第' + i.line + '行 ' + i.message).join('\n')).slice(0, 4000));
    }}>请助手修复</Button>}
    <Button size="sm" disabled={b.locked} onClick={b.validate}>重新检查</Button>
  </details>;
}
