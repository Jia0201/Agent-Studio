import { useMemo, useState } from 'react';
import type { SkillDocument, SkillFile } from '@agent-studio/contracts/skill-workspace';
import { Download } from 'lucide-react';
import { Button } from '@/shared/ui';
import { downloadSkillFile, readText } from '../lib/skillFiles';
import './skill-preview.css';

type PreviewProps = { document: SkillDocument; baseline?: SkillDocument };
type View = '差异' | '原文' | '结果';
type Line = { tag: 'span' | 'ins' | 'del'; text: string };

// Bound both the longest common subsequence table and the number of rendered rows.
function diffLines(before: string, after: string) {
  if (before.length + after.length > 96_000) return null;
  const a = before.split('\n'), b = after.split('\n');
  if (a.length + b.length > 1800 || a.length * b.length > 512_000) return null;
  const lengths = Array.from({ length: a.length + 1 }, () => new Uint16Array(b.length + 1));
  for (let i = a.length - 1; i >= 0; i--) {
    for (let j = b.length - 1; j >= 0; j--) {
      lengths[i][j] = a[i] === b[j] ? lengths[i + 1][j + 1] + 1
        : Math.max(lengths[i + 1][j], lengths[i][j + 1]);
    }
  }

  const lines: Line[] = [];
  let i = 0, j = 0;
  while (i < a.length || j < b.length) {
    if (a[i] === b[j]) {
      lines.push({ tag: 'span', text: a[i++] });
      j++;
    } else if (j === b.length || (i < a.length && lengths[i + 1][j] >= lengths[i][j + 1])) {
      lines.push({ tag: 'del', text: a[i++] });
    } else {
      lines.push({ tag: 'ins', text: b[j++] });
    }
  }
  return lines;
}

function metadata(skill: SkillDocument) {
  return {
    名称: skill.name,
    类型: skill.skillType === 'script' ? '脚本型' : '指令型',
    摘要: skill.description,
    入口: skill.entrypoint,
    Python: skill.pythonTarget,
    执行策略: skill.policyVersionId,
  };
}

function SkillMetadata({ document, baseline }: PreviewProps) {
  const latest = metadata(document);
  const original = baseline && metadata(baseline);
  return <dl className="skill-preview-meta">
    {(Object.keys(latest) as (keyof typeof latest)[]).map(label => {
      const before = original?.[label], after = latest[label];
      if (!before && !after) return null;
      return <div key={label}>
        <dt>{label}</dt>
        <dd>{original && before !== after
          ? <><del>{before || '未设置'}</del> → <ins>{after || '未设置'}</ins></>
          : after}</dd>
      </div>;
    })}
  </dl>;
}

function fileRows({ document, baseline }: PreviewProps) {
  const previous = new Map(baseline?.files.map(file => [file.path, file]));
  const current = new Map(document.files.map(file => [file.path, file]));
  return [...new Set([...current.keys(), ...previous.keys()])].map(path => {
    const before = previous.get(path), after = current.get(path);
    const change = !baseline ? '' : !after ? '删除' : !before ? '新增'
      : before.contentBase64 !== after.contentBase64 ? '修改' : '';
    return { path, before, after, change };
  });
}

function decode(file?: SkillFile) {
  const value = file ? readText(file) : null;
  return value?.includes('\0') ? null : value;
}

function Source({ text }: { text: string | null }) {
  const [limit, setLimit] = useState(32_000);
  if (text === null) return <p>二进制文件或不支持的编码，无法以文本预览。</p>;
  if (text === '') return <p>文件内容为空</p>;
  return <>
    <pre>{text.slice(0, limit)}</pre>
    {limit < text.length && <button type="button" className="skill-preview-more"
      onClick={() => setLimit(limit + 32_000)}>继续显示内容</button>}
  </>;
}

function FilePreview({ before, after, change }: ReturnType<typeof fileRows>[number]) {
  const [view, setView] = useState<View>('差异');
  const comparing = change === '修改';
  const { original, result, lines } = useMemo(() => {
    const original = comparing ? decode(before) : null;
    const result = decode(after ?? before);
    const lines = original !== null && result !== null ? diffLines(original, result) : null;
    return { original, result, lines };
  }, [before, after, comparing]);
  const active = view === '差异' && !lines ? '结果' : view;
  return <>
    {comparing && <div className="skill-preview-views" role="group" aria-label="文件对比方式">
      {(['差异', '原文', '结果'] as const).map(mode => mode === '差异' && !lines ? null :
        <button key={mode} type="button" aria-pressed={active === mode}
          onClick={() => setView(mode)}>{mode}</button>)}
      {!lines && <span>{original === null || result === null
        ? '非文本内容无法逐行对比' : '文件较大，已跳过逐行对比'}</span>}
    </div>}
    <div className="skill-preview-content" key={active} tabIndex={0}>
      {active === '差异' && lines
        ? <pre className="skill-preview-diff">{lines.map(({ tag: Tag, text }, i) =>
          <Tag key={i}>{text.replace(/\r$/, '␍')}</Tag>)}</pre>
        : <Source text={active === '原文' ? original : result} />}
    </div>
  </>;
}

export function SkillPreview({ document, baseline }: PreviewProps) {
  const rows = useMemo(() => fileRows({ document, baseline }), [document, baseline]);
  const changed = rows.filter(row => row.change);
  const [selected, setSelected] = useState('');
  const active = rows.find(row => row.path === selected) ?? changed[0]
    ?? rows.find(row => row.path === 'SKILL.md') ?? rows[0];
  return <section className="skill-preview" aria-label="Skill 文件预览">
    <SkillMetadata document={document} baseline={baseline} />
    {active ? <>
      <div className="skill-preview-files">
        <select aria-label="预览文件" title={active.path} value={active.path}
          onChange={event => setSelected(event.target.value)}>
          {rows.map(({ path, change }) => <option key={path} value={path}>
            {change ? change + ' · ' + path : path}
          </option>)}
        </select>
        <span>{baseline ? `${changed.length} 个文件变更` : `${rows.length} 个文件`}</span>
        {active.after && <Button size="sm" variant="ghost" aria-label={'下载预览文件 ' + active.path}
          title="下载当前预览文件" onClick={() => active.after && downloadSkillFile(active.after)}>
          <Download/>下载
        </Button>}
      </div>
      <FilePreview key={active.path + ':' + active.change} {...active} />
    </> : <p>暂无文件</p>}
  </section>;
}
