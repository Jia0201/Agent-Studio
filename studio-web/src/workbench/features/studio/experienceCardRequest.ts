import type {ExperienceCardPresentation} from '@agent-studio/contracts/legacy/agent/experience-cards';
import {api} from '../../api';

export function loadExperienceCards(runId:string,sessionId:string){
 if(!runId||!sessionId)throw new Error('读取结果卡片需要运行与会话标识');
 const query=new URLSearchParams({sessionId});
 return api<{items:ExperienceCardPresentation[];missing:string[]}>(`/studio/experience/runs/${encodeURIComponent(runId)}/cards?${query}`,{method:'POST',body:'{}'});
}
