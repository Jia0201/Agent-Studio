import {CircleAlert, CircleCheck, Files} from 'lucide-react';
import {Button} from '@/shared/ui';
import {environmentProblem} from '../lib/skillExecution';
import type {SkillBuilder} from './useSkillBuilder';
import {SkillTrialPanel} from './SkillTrialPanel';

export function SkillChecks({b}: {b: SkillBuilder}) {
  const {validation, doc} = b;
  if (!doc) return null;
  const problems = validation?.issues ?? [];
  const runtimeIssues = problems.filter(i => environmentProblem(i.rule));
  const missingCheck = problems.some(i => i.rule === 'PYTHON_CHECK_UNAVAILABLE');
  const findings = problems.filter(i => !environmentProblem(i.rule) && i.rule !== 'PYTHON_CHECK_UNAVAILABLE');
  const staticFailed = findings.some(i => i.severity === 'error');
  const passed = validation && !missingCheck && !staticFailed && validation.valid;
  return <section className="sb-checks" aria-label="Skill 验证">
    <div>
      <div className="sb-test-title">
        <h3><Files/>文件检查</h3>
        <Button size="sm" onClick={b.validate} disabled={b.locked}>
          {validation ? '重新检查' : '检查文件'}
        </Button>
      </div>
      <p className={validation ? (passed ? 'sb-check-ok' : 'sb-problem') : undefined}>
        {validation && (passed ? <CircleCheck/> : <CircleAlert/>)}
        {!validation ? '检查当前文件和引用，无需运行脚本。' :
        missingCheck ? 'Python 文件尚未完成检查。' : staticFailed || !validation.valid ? '检查未通过。' : '静态检查通过。'}</p>
      {findings.map((issue,i) => <p key={i} className={issue.severity === 'error' ? 'sb-problem' : ''}>
        {issue.path} · {issue.line} 行　{issue.message}</p>)}
      {runtimeIssues.map((issue,i) => <p key={i} className={issue.severity === 'error' ? 'sb-problem' : ''}>
        {environmentProblem(issue.rule)?.join('。')}</p>)}
      {staticFailed && <Button size="sm" variant="ghost" disabled={b.locked || !!b.input.trim()} onClick={() => {
        b.setInput(('请修复以下检查问题，保留原有业务规则。\n' +
          findings.map(i => i.path + ' 第' + i.line + '行 ' + i.message).join('\n')).slice(0, 4000));
        b.setMobileView('chat');
      }}>请助手修复</Button>}
    </div>
    <SkillTrialPanel trial={b.trial} doc={doc} disabled={b.locked} onReply={b.input.trim() ? undefined : message => {
      b.setInput(message);
      b.setMobileView('chat');
    }}/>
  </section>;
}
