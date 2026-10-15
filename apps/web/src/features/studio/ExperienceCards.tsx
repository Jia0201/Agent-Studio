import { useQuery } from '@tanstack/react-query';
import { detectExperienceCards, type ExperienceCardPresentation } from '../../../../../packages/contracts/agent/experience-cards';
import { readCardField } from '../../../../../packages/contracts/agent/design-documents';
import { api, errorText } from '../../api';
import { MarkdownMessage } from '../../MarkdownMessage';
import './cards.css';

export function ExperienceCards({text,runId}:{text:string;runId?:string}){
  if(!runId||!detectExperienceCards(text).length)return <MarkdownMessage text={text}/>;
  return <ResolvedCards text={text} runId={runId}/>;
}
function ResolvedCards({text,runId}:{text:string;runId:string}){
  const query=useQuery({queryKey:['experience-cards',runId,text],queryFn:()=>api<{items:ExperienceCardPresentation[];missing:string[]}>(`/studio/experience/runs/${runId}/cards`,{method:'POST',body:'{}'}),retry:false});
  if(query.isPending)return <p role="status">正在读取卡片样式…</p>;
  if(query.error)return <><p role="alert">{errorText(query.error)}</p><button type="button" className="as-button" onClick={()=>void query.refetch()}>重新读取卡片</button><MarkdownMessage text={text}/></>;
  if(!query.data.items.length&&!query.data.missing.length)return <MarkdownMessage text={text}/>;
  return <div className="experience-result-cards">{query.data.items.map((card,index)=><article key={`${card.cardId}:${index}`} className={`studio-result-preview studio-result-preview--${card.document.tone}`} aria-label={`结果卡片 ${card.document.name}`}><header><strong>{card.document.name}</strong></header><dl className={`studio-result-fields studio-result-fields--${card.document.type}`}>{card.document.fields.map((field,i)=><div key={i}><dt>{field.label}</dt><dd>{readCardField(card.cardData,field.path)}</dd></div>)}</dl></article>)}{query.data.missing.length>0&&<><p role="status">未找到可访问的已发布卡片：{query.data.missing.join('、')}</p><button type="button" className="as-button" onClick={()=>void query.refetch()}>重新读取卡片</button><MarkdownMessage text={text}/></>}</div>;
}
