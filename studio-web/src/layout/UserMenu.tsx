import { useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Eye, EyeOff, LogOut, MoreHorizontal, Settings, Shield, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Field, Input, Popover, PopoverContent, PopoverTrigger, Tooltip } from '@/shared/ui';
import { api, errorText, patch, post, type Actor } from '@/shared/api/client';
import '@/shared/styles/settings.css';

type Me = {id:string;displayName:string;phone:string;avatar:{id:string;url:string}|null;role:string;workspace:{id:string;name:string}};
function safeAvatarUrl(avatar: Me['avatar'] | undefined): string | null {
  if (!avatar || typeof avatar.id !== 'string' || !/^[\w-]+$/.test(avatar.id)) return null;
  return avatar.url === '/api/me/avatar?v=' + avatar.id ? avatar.url : null;
}

export function UserMenu({actor: passedActor,logout,compact=false}:{actor?:Actor;logout:()=>void;compact?:boolean}) {
  const client=useQueryClient();
  const actor=passedActor??client.getQueryData<Actor>(['actor']);
  const meKey=actor?['me',actor.userId,actor.workspaceId]:['me'];
  const me=useQuery({queryKey:meKey,queryFn:({signal})=>api<Me>('/me',{signal})});
  const [open,setOpen]=useState(false),[settings,setSettings]=useState<'profile'|'security'|null>(null);
  const [busy,setBusy]=useState(false),[error,setError]=useState('');
  const trigger=useRef<HTMLButtonElement>(null);
  const user=me.data;
  const avatarUrl=safeAvatarUrl(user?.avatar);
  const avatar=<span className="avatar">{avatarUrl?<img src={avatarUrl} alt="用户头像"/>:(user?.displayName||user?.phone?.slice(-4)||'我').slice(0,1)}</span>;
  return <><Popover open={open} onOpenChange={setOpen}><PopoverTrigger asChild><Button ref={trigger} variant="ghost" className={compact?'user-entry':'user-avatar-button'} aria-label="用户菜单">{avatar}{compact&&<><span className="user-entry-copy"><strong>{user?.displayName||'个人账户'}</strong><small>{user?.role==='admin'?'管理员':'成员'}</small></span><MoreHorizontal className="user-entry-more"/></>}</Button></PopoverTrigger><PopoverContent side={compact?'right':'bottom'} align="end" className="user-menu">
    <div className="user-summary">{avatar}<div><strong>{user?.displayName||'个人账户'}</strong><span>{user?.phone}</span><small>{user?.role==='admin'?'管理员':'成员'}</small></div></div>
    <ErrorMessage message={error|| (me.error?errorText(me.error):'')}/>
    {me.isError&&<Button variant="ghost" onClick={()=>void me.refetch()}>重新加载账号信息</Button>}
    <Button variant="ghost" disabled={!user} onClick={()=>{setOpen(false);setSettings('profile');}}><Settings/>个人设置</Button>
    <Button variant="ghost" disabled={!user} onClick={()=>{setOpen(false);setSettings('security');}}><Shield/>修改密码</Button>
    <div className="user-menu-separator"/><Button variant="ghost" className="danger-text" disabled={busy} onClick={async()=>{setBusy(true);setError('');try{await post('/auth/logout');await client.cancelQueries();flushSync(()=>logout());}catch(err){setError(errorText(err));}finally{setBusy(false);}}}><LogOut/>{busy?'正在退出…':'退出登录'}</Button>
  </PopoverContent></Popover>
  {user&&settings&&<UserSettingsDialog user={user} initialTab={settings} onClose={()=>{setSettings(null);requestAnimationFrame(()=>trigger.current?.focus());}} refresh={async()=>{await client.invalidateQueries({queryKey:['me']});}}/>}</>;
}

function PasswordField({label,value,onChange,current=false}:{label:string;value:string;onChange:(value:string)=>void;current?:boolean}) {
  const [visible,setVisible]=useState(false);
  return <Field label={label}><div className="password-input"><Input aria-label={label} value={value} onChange={event=>onChange(event.target.value)} required minLength={current?undefined:12} maxLength={128} type={visible?'text':'password'} autoComplete={current?'current-password':'new-password'}/><Tooltip content={visible?'隐藏密码':'显示密码'}><Button variant="ghost" size="icon" aria-label={`${visible?'隐藏':'显示'}${label}`} onClick={()=>setVisible(!visible)}>{visible?<EyeOff/>:<Eye/>}</Button></Tooltip></div></Field>;
}

export function UserSettingsDialog({user,initialTab,onClose,refresh}:{user:Me;initialTab:'profile'|'security';onClose:()=>void;refresh:()=>Promise<void>}) {
  const [tab,setTab]=useState(initialTab),[name,setName]=useState(user.displayName||''),[error,setError]=useState(''),[message,setMessage]=useState(''),[busy,setBusy]=useState(false);
  const [current,setCurrent]=useState(''),[password,setPassword]=useState(''),[confirm,setConfirm]=useState('');
  const [discard,setDiscard]=useState(false);
  const file=useRef<HTMLInputElement>(null);
  const dirty=name!==(user.displayName||'')||Boolean(current||password||confirm);
  const close=()=>{if(busy)return;if(dirty)setDiscard(true);else onClose();};
  useEffect(()=>{const escape=(event:KeyboardEvent)=>{if(event.key==='Escape'&&!discard){event.preventDefault();event.stopPropagation();if(!busy){if(dirty)setDiscard(true);else onClose();}}};window.addEventListener('keydown',escape,true);return()=>window.removeEventListener('keydown',escape,true);},[busy,dirty,discard,onClose]);
  const execute=async(action:()=>Promise<void>)=>{setBusy(true);setError('');setMessage('');try{await action();}catch(err){setError(errorText(err));}finally{setBusy(false);}};
  return <><Dialog open onOpenChange={value=>{if(!value)close();}}><DialogContent className="settings-dialog" onCloseAutoFocus={event=>event.preventDefault()} onEscapeKeyDown={event=>{event.preventDefault();close();}}>
    <header className="dialog-heading"><DialogTitle>个人设置</DialogTitle><Tooltip content="关闭设置"><Button variant="ghost" size="icon" aria-label="关闭设置" onClick={close}><X/></Button></Tooltip></header><DialogDescription className="sr-only">管理个人资料和账号安全</DialogDescription>
    <div className="settings-layout"><nav aria-label="设置分类"><Button variant="ghost" aria-pressed={tab==='profile'} onClick={()=>setTab('profile')}>个人资料</Button><Button variant="ghost" aria-pressed={tab==='security'} onClick={()=>setTab('security')}>账号安全</Button></nav><section className="settings-body">
      <ErrorMessage message={error}/>{message&&<p role="status">{message}</p>}
      {tab==='profile'?<form className="stack" onSubmit={event=>{event.preventDefault();void execute(async()=>{await patch('/me/profile',{displayName:name});await refresh();setMessage('个人资料已更新');});}}>
        <div className="profile-avatar-row"><span className="profile-avatar">{user.avatar?<img src={user.avatar.url} alt="当前头像"/>:(user.displayName||'我').slice(0,1)}</span><div><Button disabled={busy} onClick={()=>file.current?.click()}>{user.avatar?'更换头像':'上传头像'}</Button>{user.avatar&&<Button variant="ghost" disabled={busy} onClick={()=>void execute(async()=>{await api('/me/avatar',{method:'DELETE'});await refresh();setMessage('已恢复文字头像');})}>删除头像</Button>}<p className="hint">PNG、JPEG、WebP · 最大 5MB</p></div></div>
        <input ref={file} type="file" className="sr-only" aria-label="上传头像文件" accept="image/png,image/jpeg,image/webp" onChange={event=>{const selected=event.target.files?.[0];event.target.value='';if(!selected)return;if(selected.size>5*1024*1024||!['image/png','image/jpeg','image/webp'].includes(selected.type)){setError('请选择不超过 5MB 的 PNG、JPEG 或 WebP 图片');return;}void execute(async()=>{const body=new FormData();body.append('file',selected);await api('/me/avatar',{method:'POST',body});await refresh();setMessage('头像已更新');});}}/>
        <Field label="显示名称"><Input value={name} aria-label="显示名称" maxLength={120} required onChange={event=>setName(event.target.value)}/></Field>
        <div className="profile-readonly"><span>手机号</span><strong>{user.phone}</strong></div>
        <div className="profile-readonly"><span>当前角色</span><strong>{user.role==='admin'?'管理员':'成员'}</strong></div><div className="profile-readonly"><span>当前工作空间</span><strong>{user.workspace.name}</strong></div>
        <Button type="submit" variant="default" disabled={busy||!name.trim()}>保存资料</Button>
      </form>:<form className="stack" onSubmit={event=>{event.preventDefault();if(password!==confirm){setError('两次输入的新密码不一致');return;}if(password===current){setError('新密码不能与当前密码相同');return;}void execute(async()=>{await post('/me/password',{currentPassword:current,newPassword:password,confirmPassword:confirm});setCurrent('');setPassword('');setConfirm('');setMessage('密码已更新，其他设备已退出登录');});}}>
        <PasswordField label="当前密码" value={current} onChange={setCurrent} current/><PasswordField label="新密码" value={password} onChange={setPassword}/><PasswordField label="确认新密码" value={confirm} onChange={setConfirm}/><p className="hint">新密码需为 12–128 位，且不能与当前密码相同。</p><Button type="submit" variant="default" disabled={busy||!current||password.length<12||!confirm}>保存密码</Button>
      </form>}
    </section></div>
  </DialogContent></Dialog><Dialog open={discard} onOpenChange={setDiscard}><DialogContent className="confirm-dialog"><DialogTitle>放弃未保存的修改？</DialogTitle><DialogDescription>关闭后，本次尚未保存的资料或密码输入将丢失。</DialogDescription><div className="dialog-actions"><Button onClick={()=>setDiscard(false)}>继续编辑</Button><Button variant="default" onClick={()=>{setDiscard(false);onClose();}}>放弃修改</Button></div></DialogContent></Dialog></>;
}
