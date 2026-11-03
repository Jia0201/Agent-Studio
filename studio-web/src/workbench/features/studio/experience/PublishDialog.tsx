import {useEffect,useState} from 'react';
import {Check,Copy,X} from 'lucide-react';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Field,Textarea} from '../../../../workbench-ui';
import type {AccessMode,ExperienceCapabilities,ExperienceDetail,PublishSettings} from './types';

export function parseEmbedOrigins(value:string){
 const output:string[]=[];
 for(const raw of value.split(/[\n,]/).map(item=>item.trim()).filter(Boolean)){
  let url:URL;try{url=new URL(raw);}catch{throw new Error('请输入完整的网站来源，例如 https://example.com');}
  if(!['http:','https:'].includes(url.protocol)||url.username||url.password||url.pathname!=='/'||url.search||url.hash||url.hostname.includes('*')||url.protocol==='http:'&&!['127.0.0.1','localhost','[::1]'].includes(url.hostname)||url.port==='0')throw new Error('嵌入来源只能包含协议、域名和端口，不能使用通配符或路径');
  if(!output.includes(url.origin))output.push(url.origin);
 }
 if(output.length>32)throw new Error('最多配置 32 个嵌入来源');
 return output;
}
export function PublishDialog({open,detail,capabilities,busy,error,notice,unknown=false,dirty,onClose,onPublish,onOffline}:{open:boolean;detail:ExperienceDetail;capabilities:ExperienceCapabilities;busy:boolean;error?:string;notice?:string;unknown?:boolean;dirty:boolean;onClose:()=>void;onPublish:(settings:PublishSettings)=>void;onOffline?:()=>void}){
 const published=detail.publication;
 const [accessMode,setAccessMode]=useState<AccessMode>(published?.accessMode??'public'),[origins,setOrigins]=useState((published?.embedOrigins??[]).join('\n')),[method,setMethod]=useState<'link'|'iframe'|'floating'>('link'),[validation,setValidation]=useState(''),[copied,setCopied]=useState(false);
 useEffect(()=>{if(open){setAccessMode(published?.accessMode??'public');setOrigins((published?.embedOrigins??[]).join('\n'));setValidation('');setCopied(false);}},[open,published?.version]);
 const supported=accessMode==='public'?capabilities.publicVisitor:capabilities.customerIdentity;
 const code=method==='link'?published?.url:method==='iframe'?published?.iframeCode:published?.floatingCode;
 const publish=()=>{setValidation('');try{onPublish({accessMode,embedOrigins:parseEmbedOrigins(origins)});}catch(cause){setValidation((cause as Error).message);}};
 const copy=async()=>{if(!code)return;try{await navigator.clipboard.writeText(code);setCopied(true);}catch{setValidation('复制失败，请手动选择并复制。');}};
 return <Dialog open={open} onOpenChange={value=>{if(!value&&!busy)onClose();}}><DialogContent className="ex-dialog ex-publish-dialog"><header><DialogTitle>发布与嵌入</DialogTitle><Button variant="ghost" size="icon" aria-label="关闭发布与嵌入" disabled={busy} onClick={onClose}><X/></Button></header><DialogDescription className="sr-only">发布固定首页和智能体版本，为外部用户设置访问方式及嵌入许可。</DialogDescription>
 <div className="ex-publish-scroll"><section><h3>发布配置</h3><dl className="ex-publish-facts"><div><dt>首页版本</dt><dd>{published?.homeVersionId??'发布时固定'}</dd></div><div><dt>智能体版本</dt><dd>{published?.applicationVersionId??'发布时固定'}</dd></div><div><dt>当前状态</dt><dd>{detail.experience.status==='published'?`已发布 v${published?.version??detail.experience.publishedVersion??'—'}`:detail.experience.status==='offline'?'已下线':'尚未发布'}</dd></div></dl>{dirty&&<p className="ex-warning">请先保存当前体验配置，再发布。</p>}</section>
 <section><h3>访问方式</h3><div className="ex-access-options">{([['public','公开访客',capabilities.publicVisitor],['customer','接入方登录用户',capabilities.customerIdentity]] as const).map(([value,label,enabled])=><label key={value}><input type="radio" name="experience-access" value={value} checked={accessMode===value} disabled={!enabled||busy||unknown} onChange={()=>setAccessMode(value)}/><span>{label}{!enabled&&<small>尚未开放</small>}</span></label>)}</div>{accessMode==='customer'&&<p className="ex-muted">需由客户后端验证用户身份并交换一次性票据，复制嵌入代码不代表身份接入已完成。</p>}</section>
 <section><h3>嵌入许可</h3><Field label="允许嵌入的网站来源" hint="每行一个完整来源，例如 https://example.com"><Textarea aria-label="允许嵌入的网站来源" value={origins} onChange={event=>setOrigins(event.target.value)} disabled={busy||unknown} rows={3} placeholder="https://example.com"/></Field></section>
 <section><h3>接入方式</h3><div className="ex-embed-tabs" role="tablist" aria-label="接入方式">{([['link','独立链接'],['iframe','页面嵌入'],['floating','悬浮入口']] as const).map(([value,label])=><Button key={value} role="tab" aria-selected={method===value} disabled={value==='floating'&&!capabilities.floating} onClick={()=>{setMethod(value);setCopied(false);}}>{label}</Button>)}</div><p className="ex-muted">{method==='link'?'在手机或浏览器中打开同一体验。':method==='iframe'?'将同一 H5 放入指定页面容器，宿主需在嵌入许可范围内。':'使用悬浮按钮展开同一 H5。'}</p>{published&&code?<><div className="ex-code-label"><span>{method==='link'?'当前对外地址':'当前发布的接入代码'}</span><Button disabled={detail.experience.status!=='published'} onClick={()=>void copy()}>{copied?<Check/>:<Copy/>}{copied?'已复制':'复制'}</Button></div><Textarea aria-label={method==='link'?'对外体验地址':'嵌入代码'} readOnly value={code} rows={method==='link'?2:5}/>{detail.experience.status==='offline'&&<p className="ex-warning">体验已下线，当前入口不可访问。</p>}</>:<p className="ex-unpublished">{published?'当前接入方式尚未返回可用信息。':'首次发布成功后生成对外入口。'}</p>}</section>
 {(validation||error)&&<p role="alert" className="ex-error">{validation||error}</p>}{notice&&<p role="status">{notice}</p>}{unknown&&<p role="alert" className="ex-warning">发布结果尚未确认。请核对原提交，不要创建新的发布请求。</p>}
 </div><footer>{onOffline&&detail.experience.status==='published'&&<Button disabled={busy||unknown} onClick={onOffline}>下线体验</Button>}<span className="studio-toolbar-spacer"/><Button disabled={busy} onClick={onClose}>关闭</Button><Button variant="default" disabled={busy||dirty||!capabilities.publish||!supported} onClick={publish}>{busy?'发布中…':unknown?'核对原发布':published?'更新发布':'发布体验'}</Button></footer></DialogContent></Dialog>;
}
