import {useLayoutEffect, useRef, useState} from 'react';
import {FileCode2, FileText, LoaderCircle} from 'lucide-react';
import {Select} from '@/shared/ui';
import type {SkillBuilder} from './useSkillBuilder';

type LiveTurn = NonNullable<SkillBuilder['live']>;

function LiveText({content}: {content:string}) {
  const pane = useRef<HTMLDivElement>(null);
  const follow = useRef(true);
  useLayoutEffect(() => {
    const el = pane.current;
    if (el && follow.current) el.scrollTop = el.scrollHeight;
  }, [content]);
  return <div className="skill-preview-content sb-live-content" tabIndex={0} ref={pane} onScroll={event => {
    const el = event.currentTarget;
    follow.current = el.scrollHeight - el.clientHeight - el.scrollTop < 24;
  }}>
    <pre dir="auto">{content}</pre>
  </div>;
}

export function LiveSkillPreview({live, original, onOriginal}: {
  live:LiveTurn; original:boolean; onOriginal?:(show:boolean) => void;
}) {
  const [selected, select] = useState('');
  const {preview} = live;
  const files = preview?.files ?? [];
  const active = files.find(file => file.path === selected) ?? files.at(-1);
  const metadata: [string,string | undefined][] = [
    ['名称',preview?.name], ['摘要',preview?.description],
    ['需求',active ? undefined : live.input], ['物料',active ? undefined : live.materials.join('、')],
  ];
  return <>
    <header className="sb-live-heading ab-editor-head">
      {onOriginal ? <div className="ab-tabs">
        <button aria-pressed={!original} onClick={() => onOriginal(false)}><FileCode2/>实时预览</button>
        <button aria-pressed={original} onClick={() => onOriginal(true)}><FileText/>原文件</button>
      </div> : <strong><FileCode2/>实时预览</strong>}
      <small><LoaderCircle className="sb-spin"/>{live.records.some(r => r.step === 'reply') ? '正在核对结果' :
        active ? '正在接收文件内容' : preview ? '正在生成预览' : '等待文件'}</small>
    </header>
    {!original && <section className="skill-preview sb-live-preview" aria-label="生成中的 Skill" aria-busy="true">
      {metadata.some(([,value]) => value) && <dl className="skill-preview-meta">
        {metadata.map(([label,value]) => value && <div key={label}
          className="skill-preview-wide">
          <dt>{label}</dt><dd>{value}</dd>
        </div>)}
      </dl>}
      {active ? <>
        <div className="skill-preview-files">
          <div className="skill-preview-picker" title={active.path}>
            <Select aria-label="查看生成中的文件" value={active.path} onValueChange={select}>
              {files.map(file => <option key={file.path} value={file.path}>{file.path}</option>)}
            </Select>
          </div>
          <span>{files.length} 个文件</span>
          {selected && <button type="button" className="sb-follow" onClick={() => select('')}>跟随生成</button>}
          <span className="sb-receiving" data-complete={active.complete}>{active.complete ? '内容已接收' : '接收中'}</span>
        </div>
        <LiveText key={active.path} content={active.content}/>
      </> : <div className="sb-live-placeholder">
        <FileText aria-hidden="true"/>
        <strong>等待文件内容</strong>
        <span>收到文件后，将在这里实时显示。</span>
      </div>}
      <div className="sb-live-note">内容仍可能变化，校验通过后可下载文件或保存草稿。</div>
    </section>}
  </>;
}
