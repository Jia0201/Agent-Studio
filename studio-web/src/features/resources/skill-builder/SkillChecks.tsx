import {useLayoutEffect, useRef} from 'react';
import {CircleCheck, FlaskConical, Play, RefreshCw, ShieldCheck} from 'lucide-react';
import {Button, Select} from '@/shared/ui';
import {readText} from '../lib/skillFiles';
import type {SkillDocument} from '@agent-studio/contracts/skill-workspace';
import type {SkillBuilder} from './useSkillBuilder';

function jsonExample(doc: SkillDocument) {
  const file = doc.files.find(item => item.path === 'SKILL.md');
  if (!file) return;
  const text = readText(file) ?? '';
  for (const match of text.matchAll(/^```json[ \t]*\r?\n([\s\S]*?)^```[ \t]*\r?$/gim)) {
    try {
      const value = JSON.parse(match[1]);
      if (!value || Array.isArray(value) || typeof value !== 'object') continue;
      const sample = JSON.stringify(value, null, 2);
      if (sample.length <= 65536) return sample;
    } catch { /* Skip non-JSON code examples. */ }
  }
}

export function SkillChecks({b}: {b: SkillBuilder}) {
  const {validation, doc, base, script} = b;
  const output = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    if (b.receipt) output.current?.scrollIntoView?.({block: 'nearest'});
  }, [b.receipt]);
  if (!doc) return null;
  const example = script ? jsonExample(doc) : undefined;
  const problems = validation?.issues ?? [];
  const approval = problems.some(i => i.rule === 'SKILL_SCRIPT_NOT_APPROVED');
  const missingNode = problems.some(i => i.rule === 'SANDBOX_RUNTIME_NOT_AVAILABLE');
  const missingCheck = problems.some(i => i.rule === 'PYTHON_CHECK_UNAVAILABLE');
  const findings = problems.filter(i => !['SANDBOX_RUNTIME_NOT_AVAILABLE', 'SKILL_SCRIPT_NOT_APPROVED',
    'PYTHON_CHECK_UNAVAILABLE'].includes(i.rule));
  const staticFailed = findings.some(i => i.severity === 'error');
  const blockedReason = b.policies.isPending ? '正在读取当前空间的执行策略…' :
    b.policies.isError ? '执行策略读取失败。请刷新后再试。' :
    !b.policyItems.length ? '当前空间没有可用的脚本策略。请管理员启用脚本沙箱、接入禁网节点并配置草稿调试权限。' :
    !doc.entrypoint ? '脚本缺少入口文件，请告诉助手需要运行哪个 Python 文件。' :
    !b.policy ? '请先选择执行策略。标有「可调试草稿」的策略支持直接运行预览。' :
    missingCheck ? '服务端未能完成 Python 检查，请检查 Ruff 0.14.3 配置后重试。' :
    staticFailed ? '请先修复文件检查中的错误，再运行脚本。' :
    !b.previewRun && (!b.saved || approval) ? '当前策略仅支持已审批的脚本包。请管理员为你的账号和该策略配置草稿调试权限（draftGrants），授权后即可反复试跑。' :
    !b.previewRun && (missingNode || !base?.capabilities.scriptExecution) ? '当前环境未启用脚本沙箱。请管理员检查节点连接与平台脚本开关。' :
    !b.canRun ? '当前脚本包信息不完整，请重新检查文件。' : '';
  return <section className="sb-checks" aria-label="Skill 验证">
    {script && <div>
      <div className="sb-test-title">
        <h3><ShieldCheck/>执行策略</h3>
        <Button size="sm" variant="ghost" disabled={b.locked || b.policies.isFetching}
          onClick={() => void b.policies.refetch()}><RefreshCw/>刷新策略</Button>
      </div>
      {!!b.policyItems.length && <Select aria-label="执行策略" disabled={b.locked}
        value={b.policy?.id ?? ''} onValueChange={b.selectPolicy}>
        <option value="" disabled>{doc.policyVersionId ? '原策略不可用' : '选择执行策略'}</option>
        {b.policyItems.map(item => <option key={item.id} value={item.id}>
          {item.name} · {item.timeoutSeconds} 秒{item.draftExecution ? ' · 可调试草稿' : ' · 仅已审批包'}
        </option>)}
      </Select>}
      {b.previewRun && <p>可直接调试当前文件。改动后可再次运行，保存和发布需单独确认。</p>}
      {!b.policyItems.length && <p className="sb-problem" role="status">{blockedReason}</p>}
      {b.policy && <dl><dt>脚本入口</dt><dd>{doc.entrypoint || '未设置'}</dd>
        <dt>策略版本</dt><dd><code>{b.policy.id}</code></dd>
        {b.saved && base?.packageHash && <><dt>包摘要</dt><dd><code>{base.packageHash}</code></dd></>}</dl>}
    </div>}
    <div>
      <h3><CircleCheck/>文件检查</h3>
      <p>{!validation ? (script ? '检查当前文件和 Python 脚本，无需发布。' : b.saved ? '检查已保存的文件和引用。' : '请先确认保存草稿。') :
        staticFailed ? '检查未通过。' : missingCheck ? 'Python 文件尚未完成检查。' : '静态检查通过。'}</p>
      {findings.map((issue,i) => <p key={i} className={issue.severity === 'error' ? 'sb-problem' : ''}>
        {issue.path} · {issue.line} 行　{issue.message}</p>)}
      {approval && <p>发布条件未满足。当前脚本包还需要发布审批。</p>}
      {missingNode && <p>发布条件未满足。平台脚本服务尚未启用。</p>}
      <Button size="sm" onClick={b.validate} disabled={b.locked || (!script && !b.saved)}>
        {validation ? '重新检查' : '检查文件'}
      </Button>
      {staticFailed && <Button size="sm" variant="ghost" disabled={b.locked || !!b.input.trim()} onClick={() => {
        b.setInput(('请修复以下检查问题，保留原有业务规则。\n' +
          findings.map(i => i.path + ' 第' + i.line + '行 ' + i.message).join('\n')).slice(0, 4000));
        b.setMobileView('chat');
      }}>请助手修复</Button>}
    </div>
    {script && <div>
      <div className="sb-test-title">
        <h3><FlaskConical/>沙箱验证</h3>
        {example && <Button size="sm" disabled={b.locked} onClick={() => b.setSample(example)}>填入文档示例</Button>}
      </div>
      <p>输入 JSON 对象作为 STUDIO_INPUT。脚本只在独立禁网节点执行。</p>
      <textarea value={b.sample} aria-label="沙箱输入" spellCheck={false} disabled={b.locked}
        maxLength={65536} onChange={e => b.setSample(e.target.value)}/>
      {b.canRun ? <Button variant="default" disabled={b.locked} onClick={b.run}>
        <Play/>{b.busy === 'run' ? '正在调试…' : '在沙箱运行'}</Button> :
        !!b.policyItems.length && <p className="sb-problem" role="status">暂不能运行 · {blockedReason}</p>}
      {b.receipt && <section className="sb-result" role="status" ref={output}>
        <h3><CircleCheck/>沙箱运行成功</h3>
        <pre>{b.receipt.output || '脚本未输出文字'}</pre>
        <small>请核对实际输出是否符合预期。</small>
        <Button size="sm" variant="ghost" disabled={b.locked || !!b.input.trim()} onClick={() => {
          b.setInput('请根据这次沙箱验证结果检查脚本，说明可改进的步骤。\n输入\n' +
            b.sample.slice(0, 1800) + '\n实际输出\n' + b.receipt!.output.slice(0, 1800));
          b.setMobileView('chat');
        }}>将结果填入对话</Button>
      </section>}
    </div>}
  </section>;
}
