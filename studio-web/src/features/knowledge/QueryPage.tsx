import { useState } from 'react';
import { ArrowLeft, ScanSearch, SlidersHorizontal } from 'lucide-react';
import { Button, Select, Textarea } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { basePath, enhanced, useRequest, type Base, type Processing, type QueryPolicy, type RecallMode } from './api';
import { importDefaults, keyOf, queryVision, ref, resolve } from './UploadProcessing';
import { parseRetrieval, retrievalDraft, RetrievalFields } from './Retrieval';

const rewrite = {normalize:'规范表达',keywords:'关键词提炼',context:'多轮指代补全'};
const expand = {synonyms:'同义表达',aliases:'简称与全称',domain:'领域术语'};
const defaults:QueryPolicy = {rewrite:'normalize',expand:'synonyms',limit:2,vocabulary:''};
const recall = {text:'关键词 BM25', vector:'向量检索', hybrid:'混合检索'};
const methods = {model:'Rerank 精排',rrf:'RRF 重排',weighted:'加权分数融合'};
type Method = keyof typeof methods;

function initialPolicy(processing:Processing, editable:boolean) {
  const p = editable ? importDefaults(processing) ?? processing : processing;
  const mode:RecallMode = p.retrieval?.mode ?? (enhanced(p) ? 'hybrid' : 'text');
  const method:Method = p.rerank ? 'model' : p.retrieval?.fusion ?? 'rrf';
  return {
    revision:p.revision, enabled:enhanced(p), embedding:keyOf(p.embedding),
    rerank:keyOf(p.rerank ?? p.models.find(m => m.rerank)),
    vision:keyOf(editable ? queryVision(p) : undefined),
    mode, method, retrieval:retrievalDraft(p.retrieval),
    model:keyOf(p.generation ?? p.models.find(m => m.chat)),
    queryRewrite:!!p.enrichment?.queryRewrite, queryExpand:!!p.enrichment?.queryExpand,
    queryDecompose:!!p.enrichment?.queryDecompose, semanticConfirm:!!p.enrichment?.semanticConfirm,
    policy:{...defaults,...p.enrichment?.queryPolicy},
  };
}

export function QueryPage({base,processing:p,processingFiles,onClose,refresh}:{
  base:Base; processing:Processing; processingFiles:boolean; onClose:()=>void; refresh:()=>void;
}) {
  const editable = base.canManage && p.canConfigure;
  const [initial] = useState(() => initialPolicy(p,editable));
  const [draft,setDraft] = useState(initial);
  const {enabled,revision,mode,method,queryRewrite,queryExpand,queryDecompose,semanticConfirm,policy} = draft;
  const embedding = resolve(p,draft.embedding,'embedding');
  const vision = resolve(p,draft.vision,'vision');
  const model = resolve(p,draft.model,'chat');
  const generate = enabled && (queryRewrite || queryExpand || queryDecompose || semanticConfirm);
  const rank = enabled && method === 'model';
  const rerank = rank ? resolve(p,draft.rerank,'rerank') : undefined;
  const fusion = !rank && mode === 'hybrid' && method === 'rrf' ? 'rrf' : 'weighted';
  const retrieval = parseRetrieval(draft.retrieval,mode,fusion,rank);
  const multimodal = enabled && (!!vision || !!embedding?.multimodal);
  const elastic = enabled && p.elasticConfigured;
  const save = useRequest<{saved:boolean}>();
  const changed = JSON.stringify(draft) !== JSON.stringify(initial);
  const {requestLeave,guard} = useEditorGuard(changed && !save.unknown);
  const stale = p.revision !== revision;
  const locked = !editable || stale || save.pending || save.unknown;
  const disabled = locked || processingFiles || !retrieval || !!(enabled &&
    (!embedding || (rank && !rerank) || (draft.vision && !vision) || (generate && !model)));
  const back = () => {if (!save.pending) requestLeave(onClose);};
  const needsRebuild = editable && base.documentCount > 0 && (enabled !== enhanced(p) ||
    draft.embedding !== keyOf(p.embedding) || (p.multimodal && draft.vision !== keyOf(p.vision)) || elastic !== p.elastic);

  function patch(value:Partial<typeof initial>) {
    setDraft(old => ({...old,...value}));
  }
  function update(value:Partial<QueryPolicy>) {
    patch({policy:{...policy,...value}});
  }
  function chooseEmbedding(value:string) {
    const selected = resolve(p,value,'embedding');
    const picture = draft.vision || (selected?.multimodal ? '' : keyOf(p.models.find(m => m.vision)));
    patch({embedding:value, enabled:!!selected, vision:picture, mode:!selected ? 'text' : enabled ? mode : 'hybrid',
      ...(!enabled && selected && {retrieval:{...draft.retrieval,semanticWeight:retrievalDraft().semanticWeight}})});
  }
  function picker(key:'model'|'vision'|'rerank', label:string) {
    if (!editable) return null;
    const features = key === 'model' ? 'chat' : key;
    const options = p.models.filter(m => m[features]);
    const value = draft[key];
    const missing = value && !options.some(m => keyOf(m) === value);
    const native = key === 'vision' && embedding?.multimodal;
    return <div className="kb-model"><span>{label}</span>
      <Select aria-label={label} value={value} disabled={locked || (!native && !options.length)}
        onValueChange={choice => patch({[key]:choice})}>
        {native && <option value="">跟随向量模型</option>}
        {!native && !value && <option value="" disabled>暂无可用模型</option>}
        {missing && <option value={value} disabled>该版本已不可用</option>}
        {options.map(m => <option key={keyOf(m)} value={keyOf(m)}>{m.name} · v{m.version}</option>)}
      </Select>
    </div>;
  }
  function toggle(key:'queryRewrite'|'queryExpand'|'queryDecompose'|'semanticConfirm', title:string) {
    return <label className="kb-toggle-query"><input type="checkbox" checked={draft[key]} disabled={locked || !enabled}
      onChange={e => patch({[key]:e.target.checked})}/>{title}</label>;
  }
  async function submit() {
    if (disabled || !retrieval) return;
    const result = await save.submit(basePath(base.id) + '/processing',{
      revision,parentChild:p.parentChild,shareWithTenant:enabled,elastic,multimodal,
      ...(enabled && {embedding:ref(embedding),rerank:ref(rerank),vision:ref(vision)}),
      retrieval:{...retrieval,mode,fusion,rerankMin:rerank ? retrieval.rerankMin : 0,
        semanticWeight:enabled ? retrieval.semanticWeight : 0},
      ...(enabled && model && (generate || draft.model !== initial.model || p.generation) && {generation:ref(model)}),
      enrichment:enabled ? {queryRewrite,queryExpand,queryDecompose,semanticConfirm,
        queryPolicy:{...policy,vocabulary:policy.vocabulary.trim()}} : {},
    });
    if (result?.saved) {refresh(); onClose();}
  }
  return <section className="kb-space kb-query-page">
    <header className="kb-top">
      <Button size="icon" variant="ghost" disabled={save.pending} onClick={back} aria-label="返回"><ArrowLeft/></Button>
      <h2>查询策略</h2><small className="kb-grow">{base.name}</small>
      {editable && <><Button onClick={back} disabled={save.pending}>取消</Button>
        <Button variant="default" type="submit" form="kb-policy" disabled={disabled} loading={save.pending}>保存策略</Button></>}
    </header>
    {stale && <p role="alert">知识库配置已更新，请重新打开查询策略。</p>}
    {processingFiles && editable && <small role="status">文档加工完成后可保存策略。</small>}
    {save.error && <p role="alert">{save.error}</p>}
    {needsRebuild && <small role="status">索引配置有变化，保存后请重建待更新的文档。</small>}
    <div className="kb-query-scroll">
      <form className="kb-policy" id="kb-policy" onSubmit={e => {e.preventDefault();void submit();}}>
        <div className="kb-policy-column">
          <h3><SlidersHorizontal/>检索与排序</h3>
          {editable ? <>
            <div className="kb-pick-model">
              <strong>向量模型</strong>
              <div className="kb-choice-row" role="radiogroup" aria-label="向量模型">
                {p.models.filter(m => m.embedding).map(m => <label key={keyOf(m)} title={m.name}>
                  <input type="radio" name="kb-embedding" value={keyOf(m)} checked={draft.embedding === keyOf(m)}
                    disabled={locked} onChange={() => chooseEmbedding(keyOf(m))}/>
                  <span>{m.name}</span><small>v{m.version}</small>
                </label>)}
                <label><input type="radio" name="kb-embedding" value="" checked={!enabled}
                  disabled={locked} onChange={() => chooseEmbedding('')}/>不使用向量</label>
              </div>
            </div>
            {enabled && !embedding && <p role="alert">请重新选择可用的向量模型。</p>}
            {enabled && picker('vision','图片理解模型')}
            {enabled && draft.vision && !vision && <p role="alert">请重新选择可用的图片理解模型。</p>}
          </> : <small>由库管理员配置</small>}
          <strong>召回方式</strong>
          <div className="kb-choice-row" role="radiogroup" aria-label="召回策略">
            {(Object.keys(recall) as RecallMode[]).map(value => <label key={value}>
              <input type="radio" name="kb-recall" value={value} checked={mode === value}
                disabled={locked || (value === 'vector' && !enabled)} onChange={() => patch({mode:value})}/>
              {recall[value]}
            </label>)}
          </div>
          {(mode === 'hybrid' || enabled) && editable && <>
            <strong>排序方式</strong>
            <div className="kb-choice-row" role="radiogroup" aria-label="排序方式">
              {(Object.keys(methods) as Method[]).map(value => {
                if (value === 'rrf' && mode !== 'hybrid' || value === 'model' && !enabled) return null;
                return <label key={value}>
                  <input type="radio" name="kb-ranking" value={value}
                    checked={value === 'model' ? rank : !rank && fusion === value}
                    disabled={locked || (value === 'model' && !p.models.some(m => m.rerank))}
                    onChange={() => patch({method:value})}/>
                  {value === 'weighted' && mode !== 'hybrid' ? '按召回分排序' : methods[value]}
                </label>;
              })}
            </div>
            {rank && picker('rerank','精排模型')}
            {rank && !rerank && <p role="alert">请重新选择精排模型或排序方式。</p>}
          </>}
          <RetrievalFields draft={draft.retrieval} locked={locked} change={retrieval => patch({retrieval})}
            enabled={enabled} mode={mode} fusion={fusion} rerank={rank}/>
        </div>
        <div className="kb-policy-column kb-strategies">
          <h3><ScanSearch/>查询处理</h3>
          {enabled && picker('model','查询模型')}
          {editable && generate && !model && <p role="alert">请选择可用的查询模型。</p>}
          <section>{toggle('queryRewrite','Query 改写')}
            {queryRewrite && <div className="kb-choice-row" role="radiogroup" aria-label="改写策略">
              {Object.entries(rewrite).map(([key,label]) => <label key={key}>
                <input type="radio" name="rewrite" value={key} disabled={locked || !enabled}
                  checked={key === policy.rewrite} onChange={() => update({rewrite:key as QueryPolicy['rewrite']})}/>{label}
              </label>)}
            </div>}
          </section>
          <section>{toggle('queryExpand','Query 扩写')}
            {queryExpand && <>
              <div className="kb-choice-row" role="radiogroup" aria-label="扩写策略">
                {Object.entries(expand).map(([key,label]) => <label key={key}>
                  <input type="radio" name="expand" value={key} disabled={locked || !enabled}
                    checked={key === policy.expand} onChange={() => update({expand:key as QueryPolicy['expand']})}/>{label}
                </label>)}
              </div>
              <div className="kb-model"><span>最多扩写</span>
                <Select aria-label="最多扩写" value={String(policy.limit)} disabled={locked || !enabled}
                  onValueChange={v => update({limit:Number(v)})}>
                  {[1,2,3].map(n => <option key={n} value={n}>{n} 条</option>)}
                </Select>
              </div>
            </>}
          </section>
          {(queryRewrite || queryExpand) && <section><strong>领域词表</strong>
            <Textarea aria-label="领域词表" rows={4} placeholder="每行一组，例如 服务等级协议 = SLA"
              disabled={locked || !enabled} value={policy.vocabulary} maxLength={500} onChange={e => update({vocabulary:e.target.value})}/>
          </section>}
          <section>{toggle('queryDecompose','复杂问题拆解')}</section>
          <section>{toggle('semanticConfirm','精排后语义确认')}</section>
        </div>
      </form>
    </div>
    {guard}
  </section>;
}
