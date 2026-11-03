import type {HomeChoice} from './types';

/** Static configuration projection: list thumbnails never mount a Chatbot. */
export function HomeThumbnail({home}:{home?:HomeChoice}){
 return <div className="ex-home-thumbnail" data-home-style={home?.document.style??'unavailable'} aria-hidden="true"><div className="ex-thumbnail-top"><span/><i/><span/></div>{home?<><strong>{home.document.title||home.document.name}</strong>{home.document.description&&<p>{home.document.description}</p>}<div className="ex-thumbnail-questions">{home.document.questions.slice(0,2).map((question,index)=><span key={index}>{question}</span>)}</div><div className="ex-thumbnail-input"><span>{home.document.inputPlaceholder}</span><i/></div></>:<span className="ex-thumbnail-missing">首页信息未返回</span>}</div>;
}
