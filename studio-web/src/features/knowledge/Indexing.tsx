import { Input, Select } from '@/shared/ui';
import {
  chunkModes, defaultChunking,
  type Chunking,
} from './api';

export function chunkDraft(values?:Partial<Chunking>) {
  const config = {...defaultChunking, ...values};
  return {
    mode:config.mode === 'auto' || config.mode === 'qa' ? 'paragraph' as const : config.mode,
    headingLevel:String(config.headingLevel ?? 0), tableMode:config.tableMode,
    grouped:(config.rowsPerChunk ?? 1) > 1, rowsPerChunk:String(config.rowsPerChunk ?? 10),
    size:String(config.size), overlap:String(config.overlap),
    minSize:String(config.minSize ?? 0), cleanWhitespace:!!config.cleanWhitespace, parentSeparator:config.parentSeparator ?? '',
    parentSize:String(config.parentSize), separator:config.separator ?? '', semanticThreshold:String(config.semanticThreshold),
  };
}
type Chunks = ReturnType<typeof chunkDraft>;

function integer(input:string, min:number, max:number) {
  const value = Number(input);
  return input.trim() !== '' && Number.isInteger(value) && value >= min && value <= max;
}
const overlapLimit = (size:string) => integer(size, 100, 5000) ? Math.min(200, Math.floor(Number(size) / 2)) : 200;
const validThreshold = (value:string) => value.trim() !== '' && Number(value) >= -1 && Number(value) <= 1;

export function parseChunks(value:Chunks):Chunking|undefined {
  if (!Object.hasOwn(chunkModes, value.mode) || !integer(value.size,100,5000)
    || !integer(value.overlap,0,overlapLimit(value.size)) || !integer(value.parentSize,Math.max(800,Number(value.size)),6000)
    || !integer(value.minSize,0,Math.floor(Number(value.size)/2)) || value.parentSeparator.length > 32
    || !integer(value.headingLevel,0,6)
    || (value.tableMode === 'rows' && value.grouped && !integer(value.rowsPerChunk,1,1000))
    || !validThreshold(value.semanticThreshold) || value.separator.length > 32) return;
  return {
    ...(value.mode === 'paragraph' && Number(value.headingLevel) > 0 && {headingLevel:Number(value.headingLevel)}),
    ...(value.tableMode && {tableMode:value.tableMode}),
    ...(value.tableMode === 'rows' && {rowsPerChunk:value.grouped ? Number(value.rowsPerChunk) : 1}),
    mode:value.mode, size:Number(value.size), overlap:Number(value.overlap), parentSize:Number(value.parentSize),
    semanticThreshold:Number(value.semanticThreshold), minSize:Number(value.minSize), cleanWhitespace:value.cleanWhitespace,
    ...(value.separator && {separator:value.separator.replace(/\\n/g,'\n')}),
    ...(value.parentSeparator && {parentSeparator:value.parentSeparator.replace(/\\n/g,'\n')}),
  };
}

function Count({label,min,max,value,disabled,change}:{
  label:string;min:number;max:number;value:string;disabled:boolean;change:(value:string)=>void;
}) {
  const invalid = !integer(value,min,max);
  return <label>
    <span>{label}</span>
    <Input aria-label={label} aria-invalid={invalid} disabled={disabled} type="number" required
      min={min} max={max} step={1} value={value} onChange={e => change(e.target.value)}/>
    {invalid && <small role="alert">请输入 {min} 至 {max} 的整数</small>}
  </label>;
}

export function ChunkFields({value,locked,parentChild,change,semantic,sheet,slides}:{
  semantic:boolean; sheet:boolean; slides:boolean; value:Chunks; locked:boolean; parentChild:boolean; change:(value:Chunks)=>void;
}) {
  return <section className="kb-cut-fields">
    <div>
      {slides && <span>按幻灯片切分</span>}
      {!sheet && !slides && <div className="kb-cut-methods">
        <span>切片方式</span>
        <div className="kb-choice-row" role="radiogroup" aria-label="切片方式">
          {Object.entries(chunkModes).map(([key,label]) => <label key={key}>
            <input type="radio" name="kb-chunk-mode" value={key} checked={key === value.mode}
              disabled={locked || (key === 'semantic' && !semantic)}
              onChange={() => change({...value,mode:key as Chunks['mode'],
                semanticThreshold:validThreshold(value.semanticThreshold) ? value.semanticThreshold : String(defaultChunking.semanticThreshold)})}/>
            {label}
          </label>)}
        </div>
      </div>}
      {!sheet && !slides && value.mode === 'paragraph' && <div className="kb-model">
        <span>标题层级</span>
        <Select aria-label="标题层级" disabled={locked} value={value.headingLevel}
          onValueChange={headingLevel => change({...value,headingLevel})}>
          <option value="0">按自然段</option>
          {['一','二','三','四','五','六'].map((level,i) =>
            <option key={i} value={String(i+1)}>切到{level}级标题</option>)}
        </Select>
      </div>}
      {!sheet && <>
      {value.mode === 'semantic' && <div className="kb-parameters">
        <label><span>语义切分阈值</span>
          <Input type="number" aria-label="语义切分阈值" min={-1} max={1} step="any" required disabled={locked}
            value={value.semanticThreshold} onChange={e => change({...value,semanticThreshold:e.target.value})}/>
          {!validThreshold(value.semanticThreshold) && <small role="alert">请输入 -1 至 1 的数值</small>}
        </label>
        <small>相邻内容余弦相似度低于阈值时切分。</small>
      </div>}
      <div className="kb-parameters">
        <Count label={parentChild ? '子切片长度' : '切片长度'} value={value.size} min={100} max={5000} disabled={locked}
          change={size => change({...value,size,parentSize:integer(size,100,5000) && Number(size) > Number(value.parentSize)
            ? size : value.parentSize})}/>
        <Count label="上下文重叠字数" value={value.overlap} min={0} max={overlapLimit(value.size)} disabled={locked}
          change={overlap => change({...value,overlap})}/>
      </div>
      <div className="kb-parameters">
        {parentChild && <Count label="父切片长度" value={value.parentSize} min={integer(value.size,100,5000) ? Math.max(800,Number(value.size)) : 800} max={6000} disabled={locked}
          change={parentSize => change({...value,parentSize})}/>}
        {parentChild && <label><span>父片分隔符</span><Input aria-label="父片分隔符" value={value.parentSeparator}
          onChange={e => change({...value,parentSeparator:e.target.value})} disabled={locked} maxLength={32} placeholder="可选"/></label>}
        <Count label="短尾片目标" value={value.minSize} min={0} max={integer(value.size,100,5000) ? Math.floor(Number(value.size)/2) : 400}
          disabled={locked} change={minSize => change({...value,minSize})}/>
        <label><span>{parentChild ? '子片分隔符' : '分隔符'}</span>
          <Input aria-label="分隔符" maxLength={32} disabled={locked} placeholder="例如 ###"
            value={value.separator} onChange={e => change({...value,separator:e.target.value})}/>
        </label>
      </div>
      </>}
      <div className="kb-cut-methods">
        <span>{sheet ? '切片方式' : '文档中的表格'}</span>
        <div className="kb-choice-row" role="radiogroup" aria-label={sheet ? '切片方式' : '文档中的表格'}>
          <label><input type="radio" name="kb-table" value="whole" checked={value.tableMode === 'whole'}
            disabled={locked} onChange={() => change({...value,tableMode:'whole'})}/>保留整表</label>
          <label><input type="radio" name="kb-table" value="rows" checked={value.tableMode === 'rows' && !value.grouped}
            disabled={locked} onChange={() => change({...value,tableMode:'rows',grouped:false})}/>按行切分</label>
          <label><input type="radio" name="kb-table" value="group" checked={value.tableMode === 'rows' && value.grouped}
            disabled={locked} onChange={() => change({...value,tableMode:'rows',grouped:true})}/>按指定行数切分</label>
        </div>
        {value.tableMode === 'rows' && value.grouped && <div className="kb-parameters">
          <Count label="每片行数" value={value.rowsPerChunk} min={1} max={1000} disabled={locked}
            change={rowsPerChunk => change({...value,rowsPerChunk})}/>
        </div>}
      </div>
    </div>
  </section>;
}
