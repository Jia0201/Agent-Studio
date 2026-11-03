import {useEffect,useState} from 'react';
import {LayoutTemplate,X} from 'lucide-react';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Field,Input,Select} from '../../../../workbench-ui';
import {NameText} from '../../../NameText';
import type {AgentChoice,HomeChoice} from './types';

export type CreateExperienceInput={name:string;homeId:string;applicationId:string};
export function CreateExperienceDialog({open,homes,agents,value,onChange,onHome,onSubmit,onClose,busy,error,unknown=false}:{open:boolean;homes:HomeChoice[];agents:AgentChoice[];value:CreateExperienceInput;onChange:(next:CreateExperienceInput)=>void;onHome:()=>void;onSubmit:()=>void;onClose:()=>void;busy:boolean;error?:string;unknown?:boolean}){
 const [discard,setDiscard]=useState(false),[validation,setValidation]=useState('');
 useEffect(()=>{if(open)setValidation('');},[open]);
 const home=homes.find(item=>item.id===value.homeId);
 const close=()=>{if(busy||unknown)return;if(value.name||value.homeId||value.applicationId)setDiscard(true);else onClose();};
 const submit=()=>{if(!value.name.trim()||!value.homeId||!value.applicationId){setValidation('请填写体验名称，并选择首页和智能体。');return;}setValidation('');onSubmit();};
 return <><Dialog open={open} onOpenChange={next=>{if(!next)close();}}><DialogContent className="ex-dialog ex-create-dialog"><header><DialogTitle>新建体验</DialogTitle><Button variant="ghost" size="icon" aria-label="关闭新建体验" disabled={busy||unknown} onClick={close}><X/></Button></header><DialogDescription className="sr-only">创建体验配置，智能体的模型和工具仍在 Agent 操场管理。</DialogDescription><div className="ex-create-body"><Field label="体验名称"><Input aria-label="体验名称" maxLength={80} value={value.name} disabled={busy||unknown} onChange={event=>onChange({...value,name:event.target.value})} placeholder="输入体验名称"/></Field><Field label="首页"><Button className="ex-home-select" disabled={busy||unknown} onClick={onHome}><LayoutTemplate/>{home?<NameText name={home.document.name}/>:'选择首页'}</Button></Field><Field label="智能体"><Select aria-label="体验智能体" value={value.applicationId} disabled={busy||unknown} onValueChange={applicationId=>onChange({...value,applicationId})}><option value="">选择已发布智能体</option>{agents.map(item=><option key={item.id} value={item.id} disabled={!item.available}>{item.name}</option>)}</Select></Field>{(validation||error)&&<p role="alert" className="ex-error">{validation||error}</p>}{unknown&&<p role="alert" className="ex-warning">创建结果尚未确认，核对时使用原提交编号。</p>}</div><footer><span className="studio-toolbar-spacer"/><Button disabled={busy||unknown} onClick={close}>取消</Button><Button variant="default" disabled={busy} onClick={submit}>{busy?'保存中…':unknown?'核对原提交':'创建体验'}</Button></footer></DialogContent></Dialog>
 <Dialog open={discard} onOpenChange={setDiscard}><DialogContent className="studio-confirm-dialog"><DialogTitle>放弃新建体验？</DialogTitle><DialogDescription>当前尚未保存的名称和绑定选择将被丢弃。</DialogDescription><div className="dialog-actions"><Button onClick={()=>setDiscard(false)}>继续编辑</Button><Button variant="default" onClick={()=>{setDiscard(false);onClose();}}>放弃修改</Button></div></DialogContent></Dialog></>;
}
