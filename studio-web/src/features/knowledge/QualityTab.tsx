import { useEffect, useRef, useState } from 'react';
import { Play, X } from 'lucide-react';
import { Button, Select, Textarea } from '@/shared/ui';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { basePath, defaultRetrieval, processingIssue, useRequest, type Base, type Doc, type Processing, type Result } from './api';

/** A document receives credit once, at the rank of its first matching chunk among unique documents. */
export function qualityMetrics(hits:string[], expected:string[], k:number) {
  const ranked = [...new Set(hits)].slice(0,k);
  const relevant = new Set(expected);
  const ranks = ranked.flatMap((id,i) => relevant.has(id) ? [i+1] : []);
  const gain = (rank:number) => 1 / Math.log2(rank + 1);
  let best = 0;
  for (let rank = 1; rank <= Math.min(k,relevant.size); rank++) best += gain(rank);
  return {
    ranked, recall:relevant.size ? ranks.length / relevant.size : 0,
    mrr:ranks.length ? 1 / ranks[0] : 0,
    ndcg:best ? ranks.reduce((sum,rank) => sum + gain(rank),0) / best : 0,
  };
}

type Score = ReturnType<typeof qualityMetrics> & {question:string;tookMs:number;warnings:string[]};
const docName = (doc:Doc) => (doc.folder ? doc.folder + '/' : '') + doc.name;
export function QualityTab({base,documents,processing}:{base:Base; documents:Doc[]; processing?:Processing}) {
  const [text, setText] = useState('');
  const [expected, setExpected] = useState<Map<string,string[]>>(new Map());
  const [limit, setLimit] = useState(processing?.retrieval?.topK ?? defaultRetrieval.topK);
  const [scores, setScores] = useState<Score[]>([]);
  const [busy, setBusy] = useState(false);
  const [runVersion, setVersion] = useState('');
  const request = useRequest<Result>();
  const guard = useNavigationGuard(busy || !!text);
  const version = JSON.stringify([processing?.revision, documents.map(doc => doc.id + ':' + doc.revision).sort()]);
  const latest = useRef(version);
  useEffect(() => {latest.current = version; return () => {latest.current = '';};}, [version]);
  const questions = text.split(/\r?\n/).map(q => q.trim()).filter(Boolean);
  const docs = new Map(documents.map(doc => [doc.id,doc]));
  const stale = !!runVersion && runVersion !== version;
  const error = questions.some(q => q.length > 500) ? '每个问题最多 500 个字符。' :
    questions.length !== new Set(questions).size ? '请移除重复的问题。' : '';
  const ready = !busy && !error && !!questions.length && questions.every(q => {
    const ids = expected.get(q);
    return !!ids?.length && ids.every(id => docs.has(id));
  });
  const clear = () => {setScores([]); setVersion(''); request.reset();};
  function update(question:string, ids:string[]) {
    setExpected(new Map(expected).set(question, ids));
    clear();
  }
  async function run() {
    if (!ready) return;
    clear();
    setBusy(true);
    setVersion(version);
    try {
      for (const question of questions) {
        if (version !== latest.current) break;
        const result = await request.submit(basePath(base.id) + '/search', {query:question,mode:'hybrid',limit}, 'search');
        if (!result || version !== latest.current) break;
        const hits = result.hits.filter(hit => docs.get(hit.documentId)?.revision === hit.revision).map(hit => hit.documentId);
        const score = qualityMetrics(hits,expected.get(question) ?? [],limit);
        setScores(items => [...items,{...score,question,tookMs:result.tookMs,warnings:result.warnings ?? []}]);
      }
    } finally {setBusy(false);}
  }
  const average = (key:'recall'|'mrr'|'ndcg') => (scores.reduce((total,score) => total + score[key],0) / scores.length).toFixed(3);
  return <div className="kb-search kb-quality">
    <div className="kb-query">
      <h3>评测问题</h3>
      <Textarea aria-label="评测问题" placeholder="每行输入一个问题" rows={5}
        value={text} disabled={busy} onChange={event => {setText(event.target.value); clear();}}/>
      {error && <p role="alert">{error}</p>}
      <div className="kb-model">返回条数
        <Select aria-label="评测返回条数" disabled={busy} value={limit} onValueChange={v => {setLimit(Number(v)); clear();}}>
          {Array.from({length:20},(_,i) => <option key={i} value={i+1}>{'前 ' + (i+1) + ' 条'}</option>)}
        </Select>
      </div>
      <small>每题选择一份或多份预期文档。逐题调用本库的混合检索，可能产生模型用量。</small>
      {questions.map((q,i) => {
        const ids = expected.get(q) ?? [];
        return <div className="kb-expect" key={i}>
          <p>{i+1}. {q}</p>
          <Select aria-label={'预期文档 ' + (i+1)} disabled={busy || !docs.size} value=""
            onValueChange={id => {if (id && !ids.includes(id)) update(q,[...ids,id]);}}>
            <option value="">添加预期文档</option>
            {documents.map(doc => <option key={doc.id} value={doc.id} disabled={ids.includes(doc.id)}>{docName(doc)}</option>)}
          </Select>
          {ids.map(id => <Button variant="ghost" disabled={busy} key={id} onClick={() => update(q,ids.filter(v => v !== id))}>
            {docs.has(id) ? docName(docs.get(id)!) : '文档已失效'}<X/>
          </Button>)}
        </div>;
      })}
      <Button variant="default" disabled={!ready} loading={busy} loadingLabel={'评测中 ' + scores.length + ' / ' + questions.length}
        onClick={run}><Play/>开始评测</Button>
      {busy && <Button variant="ghost" onClick={request.cancelRead}>停止评测</Button>}
    </div>
    <section className="kb-results" aria-label="评测结果" aria-busy={busy}>
      <h3>评测结果</h3>
      <small>前 {limit} 个片段按文档去重，保留首次出现的顺序。按题计算召回率、首个相关文档排名的倒数和归一化折损累计增益，再求平均。</small>
      {!documents.length && <p>请先导入文档。</p>}
      {request.error && <p role="alert">{request.error} 已停止后续问题，仅统计完成的查询。</p>}
      {stale && <p role="alert">文档或配置已更新，请核对预期文档后重新评测。</p>}
      {!!scores.length && !stale && <>
        <div className="kb-controls kb-note" role="status">
          <span>已完成 {scores.length} / {questions.length}</span>
          <b>Recall@{limit} {average('recall')}</b><b>MRR {average('mrr')}</b><b>NDCG@{limit} {average('ndcg')}</b>
        </div>
        {scores.map((row,i) => <article className="kb-hit" key={i}>
          <strong>{i+1}. {row.question}</strong>
          <small className="kb-scores">召回率 {row.recall.toFixed(3)} · 倒数排名 {row.mrr.toFixed(3)} · NDCG {row.ndcg.toFixed(3)} · {row.tookMs} ms</small>
          {!!row.warnings.length && <div className="kb-warning">{row.warnings.map((w,n) => <p key={n}>{processingIssue(w)}</p>)}</div>}
          {row.ranked.length ? <ol>{row.ranked.map(id => <li key={id}>{docName(docs.get(id)!)}
            {expected.get(row.question)?.includes(id) && <b> · 命中</b>}</li>)}</ol> : <p>没有命中文档</p>}
        </article>)}
      </>}
    </section>
    {guard}
  </div>;
}
