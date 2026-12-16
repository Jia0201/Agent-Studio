import { useEffect, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { ChevronLeft, ChevronRight, Download, FileText, Terminal, X } from 'lucide-react';
import { api } from '@/shared/api/client';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, Select, Textarea } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { docPath, locationLabel, message, useRequest, useScopeKey, type Catalog, type Original } from './api';
import '@/shared/styles/settings.css';
import './knowledge.css';

export type Target = {baseId: string; documentId: string; revision: string; name: string; index?: number};
type Props = {target: Target; catalog?: Catalog; onClose: () => void};

export function Reader({target, catalog, onClose}: Props) {
  const {baseId, documentId, revision, index} = target;
  const [active, select] = useState(index ?? 0);
  const [analyze, show] = useState(false);
  const [question, setQuestion] = useState('');
  const [skillVersion, setSkillVersion] = useState('');
  const [count, setCount] = useState(1);
  const analysis = useRequest<{output: string; operationId: string}>();
  const running = analysis.pending;
  const {requestLeave, guard} = useEditorGuard(running || (!!question.trim() && !analysis.data));
  const close = () => { if (!running) requestLeave(onClose); };
  const source = useQuery({
    queryKey: [...useScopeKey(), 'document', baseId, documentId, revision],
    queryFn: ({signal}) => api<Original>(docPath(baseId,documentId), {signal}),
    retry: false, gcTime: 0, refetchOnMount: 'always',
  });
  const raw = source.isSuccess && !source.isFetching && source.data.document.revision === revision &&
    source.data.document.id === documentId ? source.data : undefined;
  const chunks = raw?.chunks ?? [];
  const hit = chunks.find(c => c.index === active);
  const page = Math.floor(active / 20);
  const current = useRef<HTMLElement>(null);
  useEffect(() => {
    if (hit) current.current?.scrollIntoView?.({block: 'center'});
  }, [hit]);
  const scripts = catalog?.scripts ?? [];
  const versionKey = (s: Catalog['scripts'][number]) => s.id + ':' + s.revision;
  const script = scripts.find(s => versionKey(s) === skillVersion);
  const available = Math.min(10, chunks.length - active);
  const frozen = running || analysis.unknown;
  function pick(n: number) {
    if (n < 0 || n >= chunks.length || running || n === active) return;
    select(n);
    setCount(Math.min(count, chunks.length - n));
    analysis.reset();
  }
  return <>
    <Dialog open onOpenChange={open => {if (!open) close();}}>
      <DialogContent className="kb-modal kb-reader">
        <header>
          <FileText/>
          <div><DialogTitle>{target.name}</DialogTitle>
            <DialogDescription>版本 {revision}{raw && ' · 共 ' + chunks.length + ' 个片段'}{index != null && ' · 命中片段 ' + (index + 1)}</DialogDescription>
          </div>
          <Button size="icon" variant="ghost" disabled={running} onClick={close} aria-label="关闭原文"><X/></Button>
        </header>
        {source.isPending || source.isFetching ? <p role="status">正在读取原文…</p> :
          source.isError ? <p role="alert">{message(source.error)} <Button onClick={() => void source.refetch()}>重新读取</Button></p> :
          !raw || !hit ? <p role="alert">原文版本或引用位置已不可用。</p> :
          <>
            <div className="kb-controls">
              <Button aria-label="上一片段" size="icon" disabled={!active || running} onClick={() => pick(active - 1)}><ChevronLeft/></Button>
              <Select aria-label="跳转片段" value={String(active)} disabled={running} onValueChange={v => pick(Number(v))}>
                {chunks.map(c => <option key={c.index} value={c.index}>{c.index + 1} · {(c.heading || locationLabel(c)).slice(0,36)}</option>)}
              </Select>
              <Button aria-label="下一片段" size="icon" disabled={active === chunks.length - 1 || running} onClick={() => pick(active + 1)}><ChevronRight/></Button>
              <span className="kb-grow"/>
              {catalog && <Button aria-pressed={analyze} onClick={() => show(!analyze)} disabled={running}><Terminal/>沙箱分析</Button>}
              <Button asChild><a href={'/api' + docPath(baseId, documentId) + '/original'} download={target.name}><Download/>下载原件</a></Button>
            </div>
            <div className="kb-scroll" aria-label="文档原文">
              {chunks.slice(page * 20, page * 20 + 20).map(c => <article key={c.index}
                ref={c.index === active ? current : null} data-active={c.index === active} data-match={c.index === index}>
                <button type="button" disabled={running} onClick={() => pick(c.index)}>
                  #{c.index + 1} · {locationLabel(c)} {c.index === index && ' · 引用位置'} {c.heading && ' · ' + c.heading}
                </button>
                <p>{c.text}</p>
              </article>)}
            </div>
            {analyze && catalog && <section className="kb-analysis">
              {!catalog.sandboxEnabled ? <p role="status">当前环境未启用沙箱分析。</p> :
                !scripts.length ? <p role="status">暂无已获批准的脚本，请先在 Skills 中准备分析脚本并完成审批。</p> :
                <form onSubmit={e => {
                  e.preventDefault();
                  if (script && !frozen && count <= available && count > 0)
                    void analysis.submit(docPath(baseId, documentId) + '/analyze',
                      {skillId: script.id, revision: script.revision, startIndex: active, count, question: question.trim()});
                }}>
                  <div className="kb-controls">
                    <Select aria-label="分析脚本" disabled={frozen} value={script ? skillVersion : ''}
                      onValueChange={v => { setSkillVersion(v); analysis.reset(); }}>
                      <option value="">选择已审批脚本</option>
                      {scripts.map(s => <option key={s.id} value={versionKey(s)}>{s.name} · v{s.revision}</option>)}
                    </Select>
                    <label>从 #{active + 1} 起，读取
                      <Input type="number" aria-label="读取片段数" min={1} max={available} required disabled={frozen}
                        value={count || ''} onChange={e => { setCount(Number(e.target.value)); analysis.reset(); }}/> 个片段
                    </label>
                    <Button type="submit" variant="default" disabled={frozen || !script} loading={running} loadingLabel="分析中…">运行脚本</Button>
                  </div>
                  {skillVersion && !script && <p role="alert">所选脚本已变更，请重新选择脚本版本。</p>}
                  <Textarea aria-label="分析问题" disabled={frozen} placeholder="填写分析问题（可选）" rows={2} value={question}
                    onChange={e => { setQuestion(e.target.value); analysis.reset(); }} maxLength={1000}/>
                </form>}
              {analysis.error && <p role="alert">{analysis.error}</p>}
              {analysis.data && <div role="status"><strong>分析结果</strong><pre>{analysis.data.output || '脚本未返回文本'}</pre></div>}
            </section>}
          </>}
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}
