import {useEffect,useRef,useState} from 'react';
import {useQuery} from '@tanstack/react-query';
import {ExternalLink,RefreshCw} from 'lucide-react';
import {Button,Select} from '../../../workbench-ui';
import {api,errorText} from '../../api';
import {NameText} from '../../NameText';
import './h5-experience.css';

type Home={id:string;publishedVersionId?:string|null;document:{name:string;applicationId?:string|null}};
type App={id:string;name:string};
export function h5Url(raw:string,parentOrigin:string,homeId:string,applicationId?:string){
 const url=new URL(raw);if(!['http:','https:'].includes(url.protocol)||url.username||url.password||url.hash||[...url.searchParams.keys()].some(key=>/key|token|ticket|secret|auth/i.test(key)))throw new Error('H5 连接配置无效');
 url.searchParams.set('parentOrigin',parentOrigin);url.searchParams.set('mode','preview');url.searchParams.set('home',homeId);if(applicationId)url.searchParams.set('application',applicationId);return url;
}
export function LegacyH5Experience(){
 const homes=useQuery({queryKey:['h5-preview-homes'],queryFn:()=>api<{items:Home[]}>('/studio/design-documents?kind=mobile_home')});
 const applications=useQuery({queryKey:['h5-preview-applications'],queryFn:()=>api<{items:App[]}>('/studio/gallery')});
 const [homeId,setHomeId]=useState(()=>new URLSearchParams(window.location.hash.split('?')[1]).get('home')??''),[appId,setAppId]=useState(()=>new URLSearchParams(window.location.hash.split('?')[1]).get('application')??''),[reload,setReload]=useState(0),[status,setStatus]=useState('waiting'),[error,setError]=useState(''),[opening,setOpening]=useState(false);
 const frame=useRef<HTMLIFrameElement>(null),popup=useRef<Window|null>(null),nonces=useRef(new Set<string>());
 const raw=import.meta.env.VITE_STUDIO_H5_URL??'',available=(homes.data?.items??[]).filter(home=>home.publishedVersionId),home=available.find(item=>item.id===homeId),application=appId||home?.document.applicationId||'';
 let url:URL|null=null,configurationError='';try{if(raw&&home)url=h5Url(raw,window.location.origin,home.id,application||undefined);}catch(e){configurationError=(e as Error).message;}
 const href=url?.href??'',origin=url?.origin??'';
 const selectionError=homes.error||applications.error?errorText(homes.error??applications.error):homeId&&homes.isSuccess&&!home?'该首页不存在、尚未发布或当前账户无权访问。':'';
 useEffect(()=>{setStatus(href?'loading':'waiting');setError('');nonces.current.clear();},[href,reload]);
 useEffect(()=>{
  if(!href)return;let alive=true;const controller=new AbortController();let deadline=window.setTimeout(()=>{if(alive){setStatus(current=>current==='connected'?current:'failed');setError(current=>current||'H5 服务连接超时，请检查服务地址或嵌入许可后重试。');}},25000);
  const receive=async(event:MessageEvent)=>{
   const target=event.source===frame.current?.contentWindow?frame.current.contentWindow:event.source===popup.current?popup.current:null;
   if(!target||event.origin!==origin||event.data?.protocolVersion!==1||typeof event.data.nonce!=='string'||!/^[-a-zA-Z0-9_]{16,100}$/.test(event.data.nonce))return;
   const data=event.data;
   if(data.type==='agent-studio.h5.connected'&&nonces.current.has(data.nonce)){if(target===frame.current?.contentWindow){clearTimeout(deadline);setStatus('connected');setError('');}else setOpening(false);return;}
   if(data.type==='agent-studio.h5.error'&&nonces.current.has(data.nonce)){if(target===frame.current?.contentWindow){clearTimeout(deadline);setStatus('failed');setError(typeof data.message==='string'?data.message.slice(0,200):'H5 登录或加载失败，请重新连接。');}else{setOpening(false);setError('新窗口连接失败，请重试。');}return;}
   if(data.type!=='agent-studio.h5.ready'||nonces.current.has(data.nonce))return;
   nonces.current.add(data.nonce);if(target===frame.current?.contentWindow)setStatus('authorizing');;
   try{const result=await api<{ticket:string;expiresAt:string}>('/mobile/bootstrap-tickets',{method:'POST',body:JSON.stringify({homeId:home!.id,...(application?{applicationId:application}:{}),audienceOrigin:origin,nonce:data.nonce}),signal:controller.signal});if(!alive||!result.ticket)return;target.postMessage({type:'agent-studio.h5.bootstrap',protocolVersion:1,nonce:data.nonce,ticket:result.ticket},origin);}
   catch(cause){if(!alive)return;if(target===frame.current?.contentWindow){clearTimeout(deadline);setStatus('failed');}else setOpening(false);setError(errorText(cause));}
  };
  window.addEventListener('message',receive);return()=>{alive=false;clearTimeout(deadline);controller.abort();window.removeEventListener('message',receive);};
 },[href,reload]);
 useEffect(()=>{if(!opening)return;const timer=window.setTimeout(()=>{setOpening(false);setError('新窗口连接超时，请重试。');},25000);return()=>clearTimeout(timer);},[opening]);
 const choose=(home:string,app:string)=>{setHomeId(home);setAppId(app);const q=new URLSearchParams();if(home)q.set('home',home);if(app)q.set('application',app);history.replaceState(null,'','#/experience'+(q.size?'?'+q:''));};
 const open=()=>{if(!url)return;setError('');setOpening(true);popup.current=window.open(url.href,'_blank');if(!popup.current){setOpening(false);setError('浏览器阻止了新窗口，请允许后重试。');}};
 return <section className="h5-experience"><header className="h5-toolbar"><h1>智能体验</h1><Select aria-label="预览首页" value={homeId} onValueChange={value=>choose(value,appId)}><option value="">选择已发布首页</option>{available.map(item=><option key={item.id} value={item.id}>{item.document.name}</option>)}</Select><Select aria-label="预览智能体" value={application} onValueChange={value=>choose(homeId,value)}><option value="">首页默认智能体</option>{applications.data?.items.map(item=><option key={item.id} value={item.id}>{item.name}</option>)}</Select><span className="studio-toolbar-spacer"/><Button disabled={!url||opening} onClick={open}><ExternalLink/>{opening?'正在打开…':'在浏览器打开'}</Button></header>
 <div className="h5-device-stage"><div className="h5-device"><div className="h5-device-screen">
  {href&&<iframe key={href+reload} ref={frame} src={href} title="实际 H5 Chatbot" referrerPolicy="no-referrer" sandbox="allow-scripts allow-same-origin allow-forms allow-downloads" onError={()=>{setStatus('failed');setError('H5 服务不可达或禁止嵌入，请重试。');}}/>}
  {(!href||status!=='connected'||selectionError)&&<div className="h5-connection" role={error||configurationError||selectionError?'alert':'status'}><strong>{error||configurationError||selectionError?'连接失败':homes.isPending?'正在读取体验对象':!raw?'H5 服务尚未配置':!home?'选择体验对象':status==='authorizing'?'正在连接会话':'正在加载 H5'}</strong><p>{error||configurationError||selectionError||(homes.isPending?'正在读取可体验的首页…':!raw?'请配置独立 H5 服务地址。':!home?'选择已发布首页与智能体，预览实际 H5 Chatbot。':'正在读取首页、消息与卡片…')}</p>{selectionError?<Button onClick={()=>{void homes.refetch();void applications.refetch();}}><RefreshCw/>重新读取</Button>:(error||configurationError)&&<Button onClick={()=>{setError('');setReload(value=>value+1);}}><RefreshCw/>重新连接</Button>}</div>}
 </div></div>{home&&<p className="h5-caption"><NameText name={home.document.name}/>{application&&applications.data?.items.find(item=>item.id===application)&&<> · <NameText name={applications.data.items.find(item=>item.id===application)!.name}/></>}</p>}
 </div></section>;
}
