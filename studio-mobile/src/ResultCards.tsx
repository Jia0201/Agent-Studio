import {useEffect,useState} from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {detectExperienceCards,type ExperienceCardPresentation} from '@agent-studio/contracts/legacy/agent/experience-cards';
import {readCardField} from '@agent-studio/contracts/legacy/agent/design-documents';
import {ChannelClient,type AgentRunView} from './channel';
const Plain=({text}:{text:string})=><ReactMarkdown remarkPlugins={[remarkGfm]} skipHtml>{text}</ReactMarkdown>;
export function CardView({card}:{card:ExperienceCardPresentation}){
 return <section className={`result-card tone-${card.document.tone}`} aria-label={`结果卡片 ${card.document.name}`}><strong>{card.document.name}</strong><dl className={`fields-${card.document.type}`}>{card.document.fields.map((field,index)=><div key={index}><dt>{field.label}</dt><dd>{readCardField(card.cardData,field.path)}</dd></div>)}</dl></section>;
}
export function RunReply({client,run,text}:{client:ChannelClient;run:AgentRunView;text:string}){
 if(run.status!=='succeeded'||!detectExperienceCards(text).length)return <Plain text={text}/>;
 return <ResolvedReply key={`${run.sessionId}:${run.id}`} client={client} run={run} text={text}/>;
}
function ResolvedReply({client,run,text}:{client:ChannelClient;run:AgentRunView;text:string}){
 const [result,setResult]=useState<{items:ExperienceCardPresentation[];missing:string[]}|null>(null),[error,setError]=useState(''),[attempt,setAttempt]=useState(0);
 useEffect(()=>{const abort=new AbortController();let closed=false;setError('');
  client.cards(run.sessionId,run.id,abort.signal).then(value=>{if(!closed)setResult(value);}).catch(cause=>{if(!closed)setError(cause instanceof Error?cause.message:'卡片读取失败');});
  return()=>{closed=true;abort.abort();};
 },[client,run.sessionId,run.id,attempt]);
 if(error)return <><p role="alert">{error}</p><button className="card-retry" onClick={()=>setAttempt(v=>v+1)}>重新读取卡片</button><Plain text={text}/></>;
 if(!result)return <p role="status">正在读取结果卡片…</p>;
 if(!result.items.length&&!result.missing.length)return <Plain text={text}/>;
 return <>{result.items.map((card,index)=><CardView key={`${card.cardId}:${index}`} card={card}/>)}{result.missing.length>0&&<><p role="status">运行时未发布或无权访问的卡片：{result.missing.join('、')}</p><Plain text={text}/></>}</>;
}
