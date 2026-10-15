import { expect, type Page, type Route } from '@playwright/test';
import { z } from 'zod';
import { mobileHomeSchema, resultCardSchema, type ResultCard } from '../../packages/contracts/agent/design-documents';
import { mobilePresentationSchema, mobileRunInputSchema, type MobileHome, type MobilePresentation, type MobileRunResponse } from '../../packages/contracts/agent/mobile-home';
import { agentEventSchema } from '../../packages/contracts/agent';
import type { AgentRunView } from '../../packages/contracts/agent/executions';

/** 严格受控 UI 合同：仅内存状态，不连接数据库、MinIO、Runtime 或真实厂商。 */
export async function mobileHomeFixture(page:Page,{published=false,unknownFirstSubmit=false,templates=false}={}){
  const ids={home:'12121212-1212-4212-8212-121212121212',app:'11111111-1111-4111-8111-111111111111',deployment:'13131313-1313-4313-8313-131313131313',card:'14141414-1414-4414-8414-141414141414',cardVersion:'15151515-1515-4515-8515-151515151515'};
  const createdAt='2026-09-27T00:00:00Z';
  type HomeRecord={builtinTemplateKey?:string;id:string;revision:number;versionId:string;publishedVersionId:string|null;document:MobileHome;createdAt:string};
  const version=(revision:number)=>`16161616-1616-4616-8616-${String(revision).padStart(12,'0')}`;
  const document:MobileHome=mobileHomeSchema.parse({kind:'mobile_home',name:'合同验收首页',applicationId:ids.app,style:'chatgpt',title:'如何帮助您完成任务？',description:'这里使用受控接口合同验证',inputPlaceholder:'输入受控测试消息',questions:['查询测试结果'],showHistory:true,showAttachments:false,showVoice:false,cardVersionIds:[]});
  let current:HomeRecord|null=published?{id:ids.home,revision:2,versionId:version(2),publishedVersionId:version(1),document,createdAt}:null;
  const versions:HomeRecord[]=published?[structuredClone(current!),{id:ids.home,revision:1,versionId:version(1),publishedVersionId:null,document:structuredClone(document),createdAt}]:[];
  const card:ResultCard=resultCardSchema.parse({kind:'result_card',cardId:'logistics-order card',name:'执行结果映射',description:'仅受控验收，不是生产业务数据',type:'fields',tone:'neutral',fields:[{label:'报告结果',path:'result'},{label:'计数',path:'count'},{label:'已批准',path:'approved'},{label:'缺失字段',path:'notReturned'},{label:'危险文本',path:'unsafe'}],sampleData:{result:'SAMPLE-SHOULD-NEVER-RENDER',count:999,approved:true,notReturned:'SAMPLE-MISSING-FALLBACK'}});
  const builtins:HomeRecord[]=templates?['简洁对话','轻松助手','灵感探索'].map((name,index)=>({id:`abababab-abab-4bab-8bab-${String(index+1).padStart(12,'0')}`,revision:1,versionId:`acacacac-acac-4cac-8cac-${String(index+1).padStart(12,'0')}`,publishedVersionId:`acacacac-acac-4cac-8cac-${String(index+1).padStart(12,'0')}`,builtinTemplateKey:`seed-${index}`,document:{...document,name,applicationId:null,style:(['chatgpt','doubao','gemini'] as const)[index]},createdAt})):[];
  const writes:{path:string;method:string;body:unknown;headers:Record<string,string>}[]=[];
  const sessions=new Map<string,{presentation:MobilePresentation;runs:AgentRunView[]}>(),submissions=new Map<string,{body:string;response:MobileRunResponse}>();
  const json=(route:Route,value:unknown,status=200)=>route.fulfill({status,contentType:'application/json',body:JSON.stringify(value)});
  const presentation=(versionId=current?.publishedVersionId):MobilePresentation=>{const record=versions.find(item=>item.versionId===versionId);if(!record)throw new Error('fixture首页没有发布版本');return mobilePresentationSchema.parse({homeId:ids.home,versionId:record.versionId,revision:record.revision,deploymentId:ids.deployment,document:structuredClone(record.document),cards:[]});};
  await page.route('**/api/studio/**',async route=>{
    const request=route.request(),url=new URL(request.url()),path=url.pathname.replace('/api',''),method=request.method();
    if(builtins.some(item=>path===`/studio/mobile-homes/${item.id}/sessions`))return json(route,{items:[]});
    const builtin=builtins.find(item=>path===`/studio/mobile-homes/${item.id}/published`);if(builtin)return json(route,{homeId:builtin.id,versionId:builtin.versionId,revision:1,deploymentId:null,document:builtin.document,cards:[]});
    if(path==='/studio/mobile-homes/initialize')return json(route,{created:0});
    if(path.startsWith('/studio/experience/runs/')&&path.endsWith('/cards')){const run=[...sessions.values()].flatMap(item=>item.runs).find(run=>path.includes(run.id));expect(run).toBeTruthy();return json(route,{items:[{...JSON.parse(run!.result!.text),versionId:ids.cardVersion,document:{...card,sampleData:{}}}],missing:[]});}
    if(!path.startsWith('/studio/design-documents')&&!path.startsWith('/studio/mobile-homes'))return route.fallback();
    if(method!=='GET')writes.push({path,method,body:request.postDataJSON(),headers:request.headers()});
    if(path==='/studio/design-documents'&&method==='GET'){
      if(url.searchParams.get('kind')==='mobile_home')return json(route,{items:[...builtins,...(current?[current]:[])]});
      if(url.searchParams.get('kind')==='result_card')return json(route,{items:[{id:ids.card,publishedVersionId:ids.cardVersion,document:card}]});
      return route.fallback();
    }
    if(path==='/studio/design-documents'&&method==='POST'){
      expect(current).toBeNull();expect(request.headers()['idempotency-key']).toBeTruthy();const body=mobileHomeSchema.parse(request.postDataJSON());expect(body.applicationId).toBeNull();
      current={id:ids.home,revision:1,versionId:version(1),publishedVersionId:null,document:body,createdAt};versions.unshift(structuredClone(current));return json(route,current,201);
    }
    if(path===`/studio/design-documents/${ids.home}`&&method==='PATCH'){
      expect(Number(request.headers()['if-match'])).toBe(current?.revision);expect(request.headers()['idempotency-key']).toBeTruthy();const body=mobileHomeSchema.parse(request.postDataJSON());
      current={...current!,revision:current!.revision+1,versionId:version(current!.revision+1),document:body};versions.unshift(structuredClone(current));return json(route,current);
    }
    if(path===`/studio/design-documents/${ids.home}/versions`&&method==='GET')return json(route,{items:versions.map(item=>({...item,id:item.versionId,resourceId:ids.home}))});
    if(path===`/studio/mobile-homes/${ids.home}/publish`&&method==='POST'){
      const body=z.object({versionId:z.uuid(),expectedRevision:z.number().int().positive()}).strict().parse(request.postDataJSON());expect(body.expectedRevision).toBe(current?.revision);expect(versions.some(item=>item.versionId===body.versionId)).toBe(true);expect(request.headers()['idempotency-key']).toBeTruthy();
      current={...current!,revision:current!.revision+1,versionId:version(current!.revision+1),publishedVersionId:body.versionId};versions.unshift(structuredClone(current));return json(route,current);
    }
    if(path===`/studio/mobile-homes/${ids.home}/published`&&method==='GET')return current?.publishedVersionId?json(route,presentation()):json(route,{message:'此首页尚未发布'},409);
    if(path===`/studio/mobile-homes/${ids.home}/sessions`&&method==='GET')return json(route,{items:[...sessions].map(([sessionId,value])=>({sessionId,homeVersionId:value.presentation.versionId,createdAt}))});
    if(path.startsWith(`/studio/mobile-homes/${ids.home}/sessions/`)&&method==='GET'){const item=sessions.get(path.split('/').at(-1)!);return item?json(route,item):json(route,{message:'会话不存在'},404);}
    if(path===`/studio/mobile-homes/${ids.home}/runs`&&method==='POST'){
      const body=mobileRunInputSchema.parse(request.postDataJSON()),key=request.headers()['idempotency-key'];expect(key).toBeTruthy();const prior=submissions.get(key);if(prior){expect(JSON.stringify(body)).toBe(prior.body);return json(route,prior.response,202);}
      const next=sessions.size+1,sessionId=body.sessionId??`17171717-1717-4717-8717-${String(next).padStart(12,'0')}`,fixed=body.sessionId?sessions.get(body.sessionId)?.presentation:presentation();expect(fixed).toBeTruthy();
      const run:AgentRunView={id:`18181818-1818-4818-8818-${String(submissions.size+1).padStart(12,'0')}`,sessionId,applicationVersionId:'19191919-1919-4919-8919-191919191919',status:'succeeded',input:body.input,result:{text:JSON.stringify({cardId:'logistics-order card',cardData:{result:'接口返回的受控结果',count:0,approved:false,unsafe:'<img src=x onerror="window.__unsafeMobile=true">'}})},errorCode:null,safeMessage:null,lastSequence:'1',createdAt};
      const response:MobileRunResponse={run,presentation:structuredClone(fixed!)};sessions.set(sessionId,{presentation:structuredClone(fixed!),runs:[run,...(sessions.get(sessionId)?.runs??[])]});submissions.set(key,{body:JSON.stringify(body),response});
      if(unknownFirstSubmit&&submissions.size===1)return json(route,{message:'提交响应中断，受控状态待核对'},503);return json(route,response,202);
    }
    throw new Error(`未实现的严格 mobile-home fixture：${method} ${path}`);
  });
  await page.route('**/api/agent-runs/*/events?*',async route=>{
    const runId=new URL(route.request().url()).pathname.split('/')[3];const run=[...sessions.values()].flatMap(item=>item.runs).find(item=>item.id===runId);expect(run).toBeTruthy();
    const event=agentEventSchema.parse({schemaVersion:'agent-event/0.1.0',eventId:'20202020-2020-4020-8020-202020202020',eventType:'run.succeeded',runId,sourceId:'controlled-ui-fixture',sourceEventId:`complete:${runId}`,sourceSeq:'1',eventSequence:'1',occurredAt:createdAt,completeness:'complete',payload:{fixture:true,result:run!.result}});
    return json(route,{items:[event],nextCursor:null});
  });
  return {ids,writes,sessions,submissions,get current(){return current;}};
}
