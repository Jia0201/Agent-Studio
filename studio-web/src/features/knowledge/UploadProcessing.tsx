import { Select } from '@/shared/ui';
import { defaultRetrieval, defaultVector, enhanced, type FileProcessing, type ModelRef, type Processing } from './api';
import { ChunkFields, chunkDraft, parseChunks } from './Indexing';

export const keyOf = (ref?:ModelRef) => ref ? ref.id + ':' + ref.version : '';
export const image = (file:Pick<File,'name'>) => /\.(png|jpe?g)$/i.test(file.name);
export function fileKind(file:Pick<File,'name'>) {
  if (image(file)) return 'image';
  if (/\.xlsx?$/i.test(file.name)) return 'excel';
  if (/\.csv$/i.test(file.name)) return 'csv';
  if (/\.pptx?$/i.test(file.name)) return 'slides';
  return /\.(pdf|docx?)$/i.test(file.name) ? 'document' : 'text';
}
const pictures = (file:Pick<File,'name'>) => image(file) || /\.(pdf|docx?|xlsx?|pptx?)$/i.test(file.name);
const flags = {chunkSummary:'切片摘要',faq:'FAQ 问答对',keywords:'关键词标签',entities:'实体提取',times:'时间提取'};
type Feature = keyof typeof flags;
type Capability = 'embedding'|'chat'|'vision'|'rerank';
export function resolve(p:Processing|undefined, id:string, capability:Capability) {
  return p?.models.find(option => keyOf(option) === id && option[capability]);
}
export const ref = (model?:ModelRef) => model && {id:model.id, version:model.version};
const native = (p?:Processing) => p?.nativeImage ?? !!resolve(p,keyOf(p?.embedding),'embedding')?.multimodal;

export function queryVision(p:Processing) {
  if (p.vision || native(p)) return p.vision;
  return ref(p.models.find(m => m.vision));
}

// The platform decides whether to enable query processing. A saved model version stays pinned.
export function queryModel(p:Processing) {
  return p.generation ?? ref(p.models.find(model => model.chat));
}

// Keep configured libraries pinned. Defaults only apply to a library with no saved policy.
export function importDefaults(p?:Processing):Processing|undefined {
  if (!p || enhanced(p) || p.revision !== '0' || !p.canConfigure) return p;
  const vector = p.models.find(m => m.embedding);
  if (!vector) return p;
  const settings = p.enrichment;
  const queries = settings?.queryRewrite || settings?.queryExpand || settings?.queryDecompose || settings?.semanticConfirm;
  return {...p,enabled:true,embedding:ref(vector),rerank:ref(p.models.find(m => m.rerank)),
    generation:queries ? queryModel(p) : p.generation,
    elastic:p.elasticConfigured,nativeImage:vector.multimodal};
}

export type ModelChoices = {embedding?:string; rerank?:string};
export function withChoices(saved:Processing|undefined, selected:ModelChoices):Processing|undefined {
  const p = importDefaults(saved);
  if (!p || !p.canConfigure || (selected.embedding === undefined && selected.rerank === undefined)) return p;
  const embedding = resolve(p,selected.embedding ?? keyOf(p.embedding),'embedding');
  const defaultRanker = enhanced(p) ? p.rerank : p.models.find(m => m.rerank);
  const rerank = resolve(p,selected.rerank ?? keyOf(defaultRanker),'rerank');
  if (!embedding) return p;
  return {...p, enabled:true, embedding:ref(embedding), rerank:ref(rerank), nativeImage:embedding.multimodal,
    elastic:p.elasticConfigured,
    retrieval:{...p.retrieval,
      ...(!enhanced(p) && {mode:'hybrid',semanticWeight:defaultRetrieval.semanticWeight}),
      ...(selected.rerank === '' && {mode:'hybrid',fusion:'rrf',rerankMin:0}),
      ...(selected.rerank === 'weighted' && {mode:'hybrid',fusion:'weighted',rerankMin:0}),
      ...(rerank && {fusion:'weighted'})}};
}

export function LibraryModels({processing:p,locked,change}:{
  processing:Processing; locked:boolean; change:(choice:ModelChoices)=>void;
}) {
  function item(kind:'embedding'|'rerank', label:string) {
    const options = p.models.filter(m => m[kind]);
    const current = keyOf(p[kind]);
    const hidden = enhanced(p) && !p.embedding;
    const unavailable = current && !options.some(m => keyOf(m) === current);
    const rank = kind === 'rerank';
    const fallback = hidden ? '沿用知识库配置' : !rank ? '未启用' :
      p.retrieval?.mode === 'text' ? '关键词排序' : p.retrieval?.mode === 'vector' ? '向量排序' :
      p.retrieval?.fusion === 'weighted' ? '加权分数融合' : 'RRF 重排';
    const method = fallback === 'RRF 重排' ? 'rrf' : fallback === '加权分数融合' ? 'weighted' : '';
    return <div><small>{label}</small>
      <Select aria-label={label} value={current || method}
        disabled={locked || !p.canConfigure || (rank && !p.embedding) || (!rank && !options.length)}
        onValueChange={value => change({[kind]:value === 'rrf' ? '' : value})}>
        {!current && !method && <option value="" disabled>{fallback}</option>}
        {unavailable && <option value={current} disabled>该版本不可用</option>}
        {options.map(m => <option key={keyOf(m)} value={keyOf(m)}>
          {m.name}{options.filter(o => o.name === m.name).length > 1 ? ' · v' + m.version : ''}
        </option>)}
        {rank && <option value="rrf">RRF 重排</option>}
        {rank && <option value="weighted">加权分数融合</option>}
      </Select>
    </div>;
  }
  return <section className="kb-import-models" aria-label="检索模型">
    {item('embedding','向量模型 · Embedding')}
    {item('rerank','排序方式 · Rerank / RRF')}
  </section>;
}

export function fileDraft(file:Pick<File,'name'>,p?:Processing, saved?:FileProcessing) {
  const configured = enhanced(p);
  const visual = configured && pictures(file)
    ? resolve(p,keyOf(p?.vision),'vision') ?? p?.models.find(m => m.vision) : undefined;
  const generator = resolve(p,keyOf(p?.generation),'chat') ?? (visual?.chat ? visual : p?.models.find(m => m.chat));
  const kind = fileKind(file);
  const sheet = kind === 'excel' || kind === 'csv';
  const chunking = chunkDraft({...(!image(file) && {tableMode: sheet ? 'rows' : 'whole'}),
    ...saved?.chunking});
  if (saved) return {
    chunking, vector:{...defaultVector,...saved.vector}, parentChild:!sheet && saved.parentChild,
    segmentation:keyOf(saved.segmentation), generation:keyOf(saved.generation), vision:keyOf(saved.vision),
    enrichment:{...saved.enrichment,times:!!saved.enrichment.times}, multimodal:saved.multimodal,
  };
  return {
    chunking, vector:{...defaultVector}, parentChild:false,
    segmentation:'', generation:configured ? keyOf(generator) : '', vision:keyOf(visual),
    enrichment:{chunkSummary:false,faq:false,keywords:false,entities:false,times:false},
    multimodal:image(file) && (!!visual || (configured && native(p))),
  };
}
export type FileDraft = ReturnType<typeof fileDraft>;

export function fileSettings(file:Pick<File,'name'>, draft:FileDraft, p?:Processing):{plan?:FileProcessing;error?:string} {
  const chunking = parseChunks(draft.parentChild ? draft.chunking : {...draft.chunking,
    parentSize:String(Math.max(Number(draft.chunking.size),2400)),parentSeparator:''});
  if (!chunking) return {error:'请检查切片参数。'};
  const vector = draft.vector;
  const semantic = chunking.mode === 'semantic';
  const segment = semantic ? resolve(p,draft.segmentation,'embedding') : undefined;
  const generate = Object.values(draft.enrichment).some(Boolean);
  const generation = generate ? resolve(p,draft.generation,'chat') : undefined;
  const vision = draft.multimodal ? resolve(p,draft.vision,'vision') : undefined;
  if ((semantic || generate || draft.multimodal) && !enhanced(p)) return {error:'请先在查询策略中选择向量模型。'};
  if (semantic && draft.segmentation && !segment) return {error:'请选择可用的语义切片模型。'};
  if (generate && !generation) return {error:'请选择切片内容生成模型。'};
  if (draft.multimodal && !vision && (draft.vision || !native(p) || !image(file)))
    return {error:'请选择图片理解模型，或关闭图片增强。'};
  if (generate && image(file) && !vision) return {error:'图片增强需要选择图片理解模型，才能提取切片内容。'};
  const {times,...features} = draft.enrichment;
  return {plan:{chunking,vector,parentChild:draft.parentChild,enrichment:times ? {...features,times} : features,
    multimodal:draft.multimodal,segmentation:ref(segment),generation:ref(generation),vision:ref(vision)}};
}

export function UploadProcessing({file,p,draft,locked,change}:{
  file:Pick<File,'name'>;p?:Processing;draft:FileDraft;locked:boolean;change:(draft:FileDraft)=>void;
}) {
  const update = (patch:Partial<FileDraft>) => change({...draft,...patch});
  const enabled = enhanced(p);
  const embedding = resolve(p,keyOf(p?.embedding),'embedding');
  const defaultName = embedding?.name ?? '本库向量模型';
  const generate = Object.values(draft.enrichment).some(Boolean);
  const visual = pictures(file);
  const kind = fileKind(file);
  const sheet = kind === 'excel' || kind === 'csv';
  const nativeImage = image(file) && native(p);
  const models = p?.models ?? [];
  const error = fileSettings(file,draft,p).error;
  function model(key:'segmentation'|'generation'|'vision',cap:Capability,label:string,placeholder:string) {
    return <div className="kb-model"><span>{label}</span>
      <Select aria-label={label} disabled={locked} value={draft[key]} onValueChange={v => update({[key]:v})}>
        <option value="">{placeholder}</option>
        {models.filter(m => m[cap]).map(m => <option value={keyOf(m)} key={keyOf(m)}>{m.name} · v{m.version}</option>)}
      </Select>
    </div>;
  }
  return <section className="kb-file-plan" aria-label="当前文件加工方式">
    <div className="kb-controls"><strong>切片设置</strong></div>
    {image(file) ? <small>图片独立成片，原图单独保存。</small> : <>
      {!sheet && <div className="kb-choice-row" role="radiogroup" aria-label="切片结构">
        {[false,true].map(parent => <label key={String(parent)}>
          <input type="radio" name="kb-structure" checked={draft.parentChild === parent}
            onChange={() => update({parentChild:parent})} disabled={locked}/>
          <span>{parent ? '父子切片' : '通用切片'}<small>{parent ? '检索子切片，回填父片上下文' : '直接返回命中的切片'}</small></span>
        </label>)}
      </div>}
      <ChunkFields value={draft.chunking} locked={locked} parentChild={draft.parentChild} semantic={enabled}
        sheet={sheet} slides={kind === 'slides'} change={chunking => update({chunking})}/>
      {draft.chunking.mode === 'semantic' && model('segmentation','embedding','语义切片模型','沿用 ' + defaultName)}
    </>}
    <strong>切片增强</strong>
    <div className="kb-features">
      {(Object.keys(flags) as Feature[]).map(key => <label key={key}>
        <input type="checkbox" disabled={locked || !enabled} checked={draft.enrichment[key]}
          onChange={e => update({enrichment:{...draft.enrichment,[key]:e.target.checked}})}/>{flags[key]}
      </label>)}
      {visual && <label><input type="checkbox" checked={draft.multimodal}
        disabled={locked || !enabled || (!nativeImage && !models.some(m => m.vision))}
        onChange={e => update({multimodal:e.target.checked})}/>图片增强</label>}
    </div>
    {image(file) && enabled && !draft.multimodal && <small>关闭图片增强后只能按文件名检索。</small>}
    {!enabled && <small>在“查询策略”配置向量模型后，可使用语义切片和切片增强。</small>}
    {generate && model('generation','chat','切片内容生成模型','选择对话模型')}
    {generate && !models.some(m => m.chat) && <small>模型广场暂无可用对话模型。</small>}
    {draft.multimodal && model('vision','vision','图片理解模型',nativeImage ? '直接生成图片向量' : '选择视觉模型')}
    {visual && enabled && !nativeImage && !models.some(m => m.vision) &&
      <small>暂无可用图片理解模型，无法提取图片内容。</small>}
    {error && <p role="alert">{error}</p>}
  </section>;
}
