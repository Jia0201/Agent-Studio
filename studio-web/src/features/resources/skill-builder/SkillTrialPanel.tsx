import {useLayoutEffect, useMemo, useRef} from 'react';
import type {SkillDocument} from '@agent-studio/contracts/skill-workspace';
import {FlaskConical, Play, RefreshCw, CircleCheck} from 'lucide-react';
import {Button, Select} from '@/shared/ui';
import {readText} from '../lib/skillFiles';
import type {SkillTrial} from './useSkillTrial';
import './skill-preview.css';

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

type Props = {
  trial: SkillTrial;
  doc: SkillDocument;
  disabled: boolean;
  onReply?: (message: string) => void;
};

export function SkillTrialPanel({trial: t, doc, disabled, onReply}: Props) {
  const output = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    if (t.receipt) output.current?.scrollIntoView?.({block: 'nearest'});
  }, [t.receipt]);
  const locked = disabled || t.busy || !!t.pending;
  const example = useMemo(() => jsonExample(doc), [doc]);
  const problem = t.policies.isPending ? '正在读取当前空间的执行环境…' :
    t.policies.isError ? '执行环境读取失败。请刷新环境列表后再试。' :
    !t.items.length ? '当前空间没有可用的执行环境。环境可用后可刷新重试。' :
    !t.items.some(item => item.draftExecution === true) ? '当前空间没有支持草稿调试的执行环境。' : '';
  return <div>
    <div className="sb-test-title">
      <h3><FlaskConical/>沙箱验证</h3>
      {!!t.files.length && <Button size="sm" variant="ghost" disabled={locked || t.policies.isFetching}
        onClick={() => void t.policies.refetch()}><RefreshCw/>刷新环境</Button>}
    </div>
    {!t.files.length ? <p>当前没有可试跑的 Python 文件。添加 .py 文件后可在这里手动试跑。</p> : <>
      <p>仅在独立禁网沙箱中试跑。以下设置不会保存到 Skill，也不会影响发布或 Agent 的运行决策。</p>
      <div className="sb-trial-options">
        <label>试跑脚本
          <Select aria-label="试跑脚本" value={t.entrypoint} disabled={locked} onValueChange={t.setEntry}>
            <option value="">选择 Python 文件</option>
            {t.files.map(file => <option key={file.path} value={file.path}>{file.path}</option>)}
          </Select>
        </label>
        <label>Python 版本
          <Select aria-label="Python 版本" value={t.target ?? ''} disabled={locked}
            onValueChange={value => t.setTarget((value || undefined) as SkillDocument['pythonTarget'])}>
            <option value="">默认 Python 3.12</option>
            {['py37','py38','py39','py310','py311','py312','py313','py314'].map(version =>
              <option key={version} value={version}>{version.replace('py3','Python 3.')}</option>)}
          </Select>
        </label>
        <label>执行环境
          <Select aria-label="执行环境" value={t.policy?.id ?? ''} disabled={locked || !t.items.length} onValueChange={t.setPolicy}>
            <option value="">选择执行环境</option>
            {t.items.map(item => <option key={item.id} value={item.id} disabled={item.draftExecution !== true}>
              {item.name} · {item.timeoutSeconds} 秒 · {item.draftExecution === true ? '可调试草稿' : '不支持草稿调试'}
            </option>)}
          </Select>
        </label>
      </div>
      {problem && <p className="sb-problem" role="status">{problem}</p>}
      <label>沙箱输入（JSON 对象，脚本中通过 <code>STUDIO_INPUT</code> 读取）
        <textarea value={t.sample} aria-label="沙箱输入" spellCheck={false} disabled={locked}
          maxLength={65536} onChange={event => t.setSample(event.target.value)}/>
      </label>
      <div className="rw-inline-actions">
        {example && <Button size="sm" disabled={locked} onClick={() => t.setSample(example)}>填入文档示例</Button>}
        <Button variant="default" disabled={locked || !t.canRun} onClick={() => void t.run()}>
          <Play/>{t.busy ? '正在调试…' : '在沙箱运行'}
        </Button>
      </div>
    </>}
    {t.error && <p role="alert" className="sb-problem">{t.error}</p>}
    {t.pending && <div role="alert">请勿重复提交。请求编号 {t.pending.key}
      <Button size="sm" disabled={t.busy} onClick={() => void t.run()}>核对结果</Button>
    </div>}
    {t.receipt && <section className="sb-result" role="status" ref={output}>
      <h3><CircleCheck/>沙箱运行成功</h3>
      <pre>{t.receipt.output || '脚本未输出文字'}</pre>
      <small>请核对实际输出是否符合预期。</small>
      {onReply && <Button size="sm" variant="ghost" disabled={locked} onClick={() =>
        onReply('请根据这次沙箱验证结果检查脚本，说明可改进的步骤。\n脚本\n' + t.entrypoint + '\n输入\n' +
          t.sample.slice(0, 1800) + '\n实际输出\n' + t.receipt!.output.slice(0, 1800))}>将结果填入对话</Button>}
    </section>}
  </div>;
}
