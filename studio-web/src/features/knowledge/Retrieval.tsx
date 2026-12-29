import { Button, Input, Slider } from '@/shared/ui';
import { defaultRetrieval, enhanced, type Processing, type Retrieval, type Fusion, type RecallMode } from './api';

export function QueryOverview({processing:p,canManage}:{processing:Processing;canManage:boolean}) {
  const enabled = enhanced(p);
  const rewrite = enabled && p.enrichment?.queryRewrite;
  const expand = enabled && p.enrichment?.queryExpand;
  const policy = p.enrichment?.queryPolicy;
  const automatic = (rewrite && policy?.rewrite === 'auto') || (expand && policy?.expand === 'auto');
  const editable = canManage && p.canConfigure;
  const pin = p.generation;
  const model = editable && pin && p.models.find(m => m.chat && m.id === pin.id && m.version === pin.version);
  const label = !editable ? '由库管理员配置' : !enabled ? '未启用'
    : model ? model.name + ' · v' + model.version : pin ? '该版本已不可用'
      : rewrite || expand || p.enrichment?.queryDecompose || p.enrichment?.semanticConfirm ? '沿用知识库配置' : '未配置';
  return <details className="kb-tuning kb-trial-query">
    <summary>查询处理<small>改写{rewrite ? '已开' : '已关'} · 扩写{expand ? '已开' : '已关'}</small></summary>
    <div>
      <div className="kb-trial-rank"><span>查询模型</span><strong title={label}>{label}</strong></div>
      <small>{automatic ? '沿用知识库设置，模型会参考知识库摘要处理问题。' : '试算沿用知识库的查询处理设置。'}</small>
    </div>
  </details>;
}

const rules = {
  recallDepth:['单路召回数', 5, 100, true],
  topK:['默认返回条数', 1, 20, true],
  faqMin:['FAQ 最低分', 0, 1, false],
  entityMin:['实体标签最低分', 0, 1000, false],
  fusionMin:['融合最低分', 0, 1, false],
  bm25Min:['BM25 最低分', 0, 1, false],
  vectorMin:['最低余弦相似度', -1, 1, false],
  semanticWeight:['语义权重', 0, 1, false],
  rrfK:['RRF 常数 K', 1, 200, true],
  rerankDepth:['精排候选数', 1, 100, true],
  rerankMin:['精排最低分', 0, 1, false],
} as const;
const keys = Object.keys(rules) as (keyof typeof rules)[];
type Draft = Record<keyof typeof rules, string>;

// Preserve empty number fields while editing. Number('') would silently turn a missing threshold into zero.
export function retrievalDraft(saved?:Partial<Retrieval>) {
  const draft = {} as Draft;
  for (const key of keys) draft[key] = String(saved?.[key] ?? defaultRetrieval[key]);
  if (Number(draft.bm25Min) > 1) draft.bm25Min = '0';
  return draft;
}

function valid(key:keyof typeof rules, raw:string) {
  const [,min,max,integer] = rules[key];
  const value = Number(raw);
  return raw.trim() !== '' && Number.isFinite(value) && value >= min && value <= max &&
    (!integer || Number.isInteger(value));
}

export function parseRetrieval(draft:Draft, mode:RecallMode='hybrid', fusion:Fusion='rrf', rerank=true) {
  const result = {...defaultRetrieval};
  for (const key of keys) {
    if (!valid(key, draft[key])) {
      if ((mode === 'text' && key === 'vectorMin') || (mode === 'vector' && key === 'bm25Min') ||
          (mode !== 'hybrid' && ['rrfK','faqMin','entityMin','fusionMin','semanticWeight'].includes(key)) ||
          (!rerank && key.startsWith('rerank')) || (key === 'rrfK' && fusion !== 'rrf')) continue;
      return undefined;
    }
    result[key] = Number(draft[key]);
  }
  return result;
}

const pct = (n:number) => Number((n * 100).toFixed(2)) + '%';
export const balance = (weight:number) => '关键词 ' + pct(1 - weight) + ' · 语义 ' + pct(weight);

export function RetrievalFields({draft,locked,change,mode,fusion,rerank,enabled}:{
  enabled:boolean; mode:RecallMode; fusion:Fusion; rerank:boolean; draft:Draft; locked:boolean; change:(draft:Draft)=>void;
}) {
  const values = parseRetrieval(draft,mode,fusion,rerank);
  const weight = Number(draft.semanticWeight);
  function field(key:keyof typeof rules) {
    const [label,min,max,integer] = rules[key];
    const invalid = !valid(key, draft[key]);
    return <label>
      <span>{label}</span>
      <Input aria-label={label} aria-invalid={invalid} type="number" min={min} max={max}
        step={integer ? 1 : 0.01} value={draft[key]} disabled={locked} required
        onChange={e => change({...draft, [key]:e.target.value})}/>
      {invalid && <small role="alert">请输入 {min} 至 {max} 的{integer ? '整数' : '数值'}</small>}
    </label>;
  }
  function threshold(key:'bm25Min'|'vectorMin') {
    const [name,min,max] = rules[key];
    return <div className="kb-floor">
      <div className="kb-parameters">{field(key)}</div>
      <Slider aria-label={name + '滑块'} disabled={locked} min={min} max={max} step={0.01}
        value={[valid(key,draft[key]) ? Number(draft[key]) : min]}
        onValueChange={([value]) => change({...draft,[key]:String(value)})}/>
      <small>{key === 'bm25Min' ? '相对分，当前召回通道最高分为 1' :
        <><span>−1 反向</span><span>0 正交</span><span>1 同向</span></>}</small>
    </div>;
  }
  return <>
    <div className="kb-parameters">
      {field('recallDepth')}{field('topK')}
    </div>
    <div className="kb-floors">
      {mode !== 'vector' && threshold('bm25Min')}
      {enabled && mode !== 'text' && threshold('vectorMin')}
    </div>
    {enabled && mode === 'hybrid' && <div className="kb-balance">
      <span>{balance(weight)}</span>
      <Slider aria-label="语义权重" disabled={locked} min={0} max={1} step={0.01} value={[weight]}
        onValueChange={([value]) => change({...draft,semanticWeight:String(value)})}/>
    </div>}
    <details className="kb-tuning">
      <summary>高级参数</summary>
      <div>
        <div className="kb-parameters">
          {mode === 'hybrid' && <>{field('faqMin')}{field('entityMin')}{field('fusionMin')}{fusion === 'rrf' && field('rrfK')}</>}
          {rerank && <>{field('rerankDepth')}{field('rerankMin')}</>}
        </div>
        <Button type="button" variant="ghost" size="sm" disabled={locked} onClick={() => change(retrievalDraft())}>恢复默认值</Button>
      </div>
    </details>
    {!values && <small role="alert">请检查召回设置和高级参数</small>}
  </>;
}
