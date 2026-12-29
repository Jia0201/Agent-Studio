import { useEffect, useRef } from 'react';
import { RotateCcw, SlidersHorizontal, X } from 'lucide-react';
import { Button, Select } from '@/shared/ui';
import { enhanced, type Detail, type Fusion, type Processing, type RecallMode, type Retrieval } from './api';
import { QueryOverview, RetrievalFields, parseRetrieval, retrievalDraft } from './Retrieval';
import { keyOf, queryModel, ref, resolve } from './UploadProcessing';

type Policy = {
  revision:string; mode:RecallMode; fusion:Fusion; fields:ReturnType<typeof retrievalDraft>;
};
type Range = {folder:string; documentIds:string[]};
const queryFlags = {queryRewrite:'Query 改写',queryExpand:'Query 扩写',queryDecompose:'复杂问题拆解',semanticConfirm:'精排后语义确认'};
function queryDefaults(p:Processing) {
  return {
    revision:p.revision,model:keyOf(p.generation ?? (!p.queryConfigured ? queryModel(p) : undefined)),
    queryRewrite:!!p.enrichment?.queryRewrite,queryExpand:!!p.enrichment?.queryExpand,
    queryDecompose:!!p.enrichment?.queryDecompose,semanticConfirm:!!p.enrichment?.semanticConfirm,
  };
}
type QueryDraft = ReturnType<typeof queryDefaults>;
export type Trial = {policy?:Policy; range?:Range; query?:QueryDraft};

function defaults(processing:Processing):Policy {
  return {
    revision:processing.revision,
    mode:processing.retrieval?.mode ?? 'hybrid',
    fusion:processing.retrieval?.fusion ?? 'rrf',
    fields:retrievalDraft(processing.retrieval),
  };
}

// The scope belongs to a single test. Only the versioned policy and query controls can be saved.
export function trialSettings({processing,documents}:Detail, trial:Trial = {}) {
  const enabled = enhanced(processing);
  const rerank = enabled && !!(processing?.modelRerank || processing?.rerank);
  const policy = trial.policy ?? (processing && defaults(processing));
  const mode = policy?.mode ?? 'text';
  const fusion:Fusion = !rerank && mode === 'hybrid' && policy?.fusion === 'rrf' ? 'rrf' : 'weighted';
  const fields = policy && parseRetrieval(policy.fields,mode,fusion,rerank);
  const retrieval:Retrieval | undefined = fields && {
    ...fields,mode,fusion,rerankMin:rerank ? fields.rerankMin : 0,semanticWeight:enabled ? fields.semanticWeight : 0,
  };
  const {folder,documentIds} = trial.range ?? {folder:'',documentIds:[]};
  const available = documents.filter(d => !folder || d.folder === folder || d.folder.startsWith(folder + '/'));
  const expired = (!!folder && !available.length) || (documentIds.length > 0 &&
    documentIds.some(id => !available.some(doc => doc.id === id)));
  const query = trial.query ?? (processing && queryDefaults(processing));
  const stale = [trial.policy,trial.query].some(draft => draft && draft.revision !== processing?.revision);
  const chat = resolve(processing,query?.model ?? '','chat');
  const inherited = processing?.queryConfigured && !query?.model;
  const modelRequired = query && Object.keys(queryFlags).some(k=>query[k as keyof typeof queryFlags]);
  const invalidQuery = trial.query && (!processing?.queryTrialSupported || !enabled || (modelRequired && !chat && !inherited));
  const issue = stale ? '查询策略已更新，请重置试算参数。' : expired ? '文档或目录已变化，请重新选择范围。'
    : invalidQuery ? '请重新选择可用的查询模型。'
    : trial.policy && !retrieval ? '请检查试算参数。' : '';
  const override = processing && (trial.policy || trial.query) && !issue ? {
    profileRevision:processing.revision,...(trial.policy && {retrieval}),
    ...(trial.query && {queryProcessing:{
      queryRewrite:trial.query.queryRewrite,queryExpand:trial.query.queryExpand,
      queryDecompose:trial.query.queryDecompose,semanticConfirm:trial.query.semanticConfirm,
      ...(chat && keyOf(chat)!==keyOf(processing.generation) && {generation:ref(chat)}),
    }}),
  } : undefined;
  return {
    policy,enabled,rerank,fusion,issue,override,folder,available,documentIds,query,
    request:{...override,...(folder && {folder}),...(documentIds.length > 0 && {documentIds})},
  };
}

type PaneProps = {
  selected:Detail[]; detail:Detail; draft:Trial; change:(trial:Trial)=>void;
  choose:(id:string)=>void; close:()=>void; save:()=>void; pending:boolean;
  error:string; saved:boolean; unknown:boolean;
};

export function TrialPane({selected,detail,draft,change,choose,close,save,pending,error,saved,unknown}:PaneProps) {
  const {base,processing,documents} = detail;
  const {policy,enabled,rerank,fusion,issue,folder,documentIds,available,override,query} = trialSettings(detail,draft);
  const folders = new Set<string>();
  for (const doc of documents) {
    if (!doc.folder) continue;
    const parts = doc.folder.split('/');
    for (let i=1;i<=parts.length;i++) folders.add(parts.slice(0,i).join('/'));
  }
  const pane = useRef<HTMLElement>(null);
  useEffect(() => { pane.current?.focus({preventScroll:true}); }, []);
  const setRange = (path:string,ids:string[]) => change({...draft,range:path || ids.length ? {folder:path,documentIds:ids} : undefined});
  const patch = (next:Partial<Policy>) => {
    if (!policy || !processing) return;
    const merged = {...policy,...next};
    change({...draft,policy:JSON.stringify(defaults(processing)) === JSON.stringify(merged) ? undefined : merged});
  };
  const patchQuery = (next:Partial<QueryDraft>) => {
    if (!processing || !query) return;
    const merged = {...query,...next};
    change({...draft,query:JSON.stringify(merged) === JSON.stringify(queryDefaults(processing)) ? undefined : merged});
  };
  const models = processing?.models.filter(option=>option.chat) ?? [];
  const canPick = base.canManage && processing?.canConfigure;
  const usable = query?.model ? !!resolve(processing,query.model,'chat') : !!processing?.queryConfigured;
  return <aside role="dialog" aria-label="查询策略" aria-modal="false" tabIndex={-1} ref={pane}
    className="kb-trial" id="kb-trial" onKeyDown={event => {
      if (event.key === 'Escape' && !event.defaultPrevented && !pending) close();
    }}>
    <header>
      <h3><SlidersHorizontal/>查询策略</h3>
      <Button size="icon" variant="ghost" aria-label="关闭查询策略" disabled={pending} onClick={close}><X/></Button>
    </header>
    <div className="kb-trial-body" key={base.id}>
      {selected.length > 1 ? <Select aria-label="调整知识库" value={base.id} disabled={pending} onValueChange={choose}>
        {selected.map(({base:b}) => <option key={b.id} value={b.id}>{b.name}</option>)}
      </Select> : <strong className="kb-trial-name" title={base.name}>{base.name}</strong>}
      {policy && <>
        <div className="segment" role="group" aria-label="召回方式">
          {([['text','关键词 BM25'],['vector','向量检索'],['hybrid','混合检索']] as const).map(([mode,label]) =>
            <Button key={mode} variant="ghost" disabled={pending || (!enabled && mode === 'vector')}
              aria-pressed={mode === policy.mode} className={mode === policy.mode ? 'active' : ''}
              onClick={() => patch({mode})}>{label}</Button>)}
        </div>
        {rerank ? <div className="kb-trial-rank"><span>排序方式</span><strong>Rerank 精排</strong></div>
          : policy.mode === 'hybrid' && <div className="kb-trial-rank"><span>排序方式</span>
            <Select aria-label="排序方式" disabled={pending} value={policy.fusion} onValueChange={value => patch({fusion:value as Fusion})}>
              <option value="rrf">RRF 重排</option><option value="weighted">加权分数融合</option>
            </Select>
          </div>}
        <RetrievalFields draft={policy.fields} change={fields => patch({fields})} enabled={enabled}
          mode={policy.mode} fusion={fusion} rerank={rerank} locked={pending}/>
      </>}
      {processing && (processing.queryTrialSupported && query && enabled ?
        <details className="kb-tuning kb-trial-query" open>
          <summary>查询处理</summary>
          <div>
            <div className="kb-trial-rank"><span>查询模型</span>
              {canPick ? <Select aria-label="查询模型" value={query.model || 'library'}
                disabled={pending || !models.length} onValueChange={v=>patchQuery({model:v==='library'?'':v})}>
                {!processing.generation && processing.queryConfigured &&
                  <option value="library">跟随知识库</option>}
                {!processing.queryConfigured && !query.model && <option disabled value="library">暂无可用模型</option>}
                {query.model && !usable && <option disabled value={query.model}>该版本已不可用</option>}
                {models.map(m=><option value={keyOf(m)} key={keyOf(m)}>{m.name} · v{m.version}</option>)}
              </Select> : <strong>{usable?'跟随知识库':'未配置'}</strong>}
            </div>
            <div className="kb-trial-flags">
              {(Object.keys(queryFlags) as (keyof typeof queryFlags)[]).map(flag =>
                <label key={flag} className="kb-toggle-query">
                  <input type="checkbox" aria-label={queryFlags[flag]} checked={query[flag]}
                    disabled={pending || (!usable && !query[flag])} onChange={e=>patchQuery({[flag]:e.target.checked})}/>
                  {queryFlags[flag]}
                </label>)}
            </div>
            {!usable && <small>{canPick?'请选择可用的对话模型。':'请联系知识库管理员设置查询模型。'}</small>}
          </div>
        </details>
        : <QueryOverview processing={processing} canManage={base.canManage}/>)}
      <details className="kb-tuning kb-filter">
        <summary>检索范围 <small>{!folder && !documentIds.length ? '全部文档' : (documentIds.length || available.length)+' 份文档'} · 仅试算</small></summary>
        <div>
          <Select aria-label="限定目录" disabled={pending} value={folder} onValueChange={value => setRange(value,[])}>
            <option value="">全部目录</option>
            {[...folders].sort((a,b) => a.localeCompare(b,'zh-CN')).map(name => <option key={name} value={name}>{name}</option>)}
          </Select>
          <div className="kb-filter-list" role="group" aria-label="限定文档">
            {available.map(doc => {
              const checked = documentIds.includes(doc.id);
              return <label key={doc.id}>
                <input type="checkbox" disabled={pending || (!checked && documentIds.length >= 256)} checked={checked}
                  onChange={e => setRange(folder,e.target.checked ? [...documentIds,doc.id] : documentIds.filter(id => id !== doc.id))}/>
                {(doc.folder ? doc.folder + '/' : '') + doc.name}
              </label>;
            })}
          </div>
          {documentIds.length >= 256 && <small>最多指定 256 份文档。</small>}
          {draft.range && <Button size="sm" variant="ghost" disabled={pending} onClick={() => setRange('',[])}>清除范围</Button>}
        </div>
      </details>
    </div>
    <footer>
      {(error || issue) && <p role="alert">{error || issue}</p>}
      <small role="status">{saved ? '已保存到知识库' : '调整仅用于本次测试'}</small>
      <Button size="sm" variant="ghost" disabled={pending || !(draft.policy || draft.range || draft.query)} onClick={() => change({})}>
        <RotateCcw/>重置
      </Button>
      {base.canManage && processing?.canConfigure && <Button size="sm" variant="default" loading={pending}
        disabled={!override || !!issue || unknown} onClick={save}>保存到知识库</Button>}
    </footer>
  </aside>;
}
