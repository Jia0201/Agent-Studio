// @vitest-environment jsdom
// UI-only checks: deferred reads and local edits never contact a service.
import {act,createElement,useState} from 'react';
import {createRoot,type Root} from 'react-dom/client';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,beforeEach,describe,expect,it,vi} from 'vitest';
import {Button,Select} from '@/shared/ui';
import {useEditorGuard} from '@/features/studio/useNavigationGuard';
import {MemoryRouter, useNavigate} from 'react-router';
import {PromptTemplates} from '@/features/prompts/PromptTemplates';
import type {Actor} from '@/shared/api/client';
let host:HTMLDivElement,root:Root,client:QueryClient;
beforeEach(()=>{vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);vi.stubGlobal('requestAnimationFrame',(fn:FrameRequestCallback)=>setTimeout(()=>fn(0),0));vi.stubGlobal('cancelAnimationFrame',clearTimeout);host=document.createElement('div');document.body.append(host);root=createRoot(host);client=new QueryClient({defaultOptions:{queries:{retry:false,gcTime:0}}});});
afterEach(async()=>{await act(async()=>root.unmount());client.clear();host.remove();vi.unstubAllGlobals();});
async function flush(action?:()=>void){await act(async()=>{action?.();await new Promise(resolve=>setTimeout(resolve,15));});}
async function render(node:React.ReactNode){await flush(()=>root.render(node));}
const button=(label:string)=>[...document.querySelectorAll('button')].find(node=>node.textContent===label)!;
describe('public interaction controls',()=>{
 it('exposes the active busy label and blocks clicks until the request finishes',async()=>{
  const clicked=vi.fn();await render(createElement(Button,{loadingLabel:'保存中…',onClick:clicked},'保存草稿'));
  expect(button('保存草稿').disabled).toBe(false);
  await render(createElement(Button,{loading:true,loadingLabel:'保存中…',onClick:clicked},'保存草稿'));
  const control=host.querySelector('button')!;expect(control.getAttribute('aria-busy')).toBe('true');expect(control.querySelector('.button-progress')?.getAttribute('aria-hidden')).toBe('false');await flush(()=>control.click());expect(clicked).not.toHaveBeenCalled();
  await render(createElement(Button,{loadingLabel:'保存中…',onClick:clicked},'保存草稿'));await flush(()=>button('保存草稿').click());expect(clicked).toHaveBeenCalledOnce();
 });
 it('focuses an enabled option when the selected option becomes unavailable',async()=>{
  await render(<Select aria-label="模型选择" value="old"><option value="old" disabled>旧模型</option><option value="ready">可用模型</option></Select>);
  await flush(()=>host.querySelector('button')!.click());await flush();expect(document.activeElement?.textContent).toBe('可用模型');expect(document.querySelector('[role=listbox]')).not.toBeNull();
 });
 it('confirms dirty local closes and preserves edits when the user stays',async()=>{
  function Editor(){const [dirty,setDirty]=useState(false),[open,setOpen]=useState(true);const {requestLeave,guard}=useEditorGuard(dirty);return <>{open&&<><Button onClick={()=>setDirty(true)}>修改内容</Button><Button onClick={()=>requestLeave(()=>setOpen(false))}>关闭编辑</Button><span>{dirty?'草稿内容':'原内容'}</span></>}{guard}</>;}
  await render(createElement(Editor));await flush(()=>button('修改内容').click());await flush(()=>button('关闭编辑').click());expect(document.querySelector('[role=dialog]')?.textContent).toContain('放弃未保存');await flush(()=>button('继续编辑').click());expect(host.textContent).toContain('草稿内容');await flush(()=>button('关闭编辑').click());await flush(()=>button('放弃修改并离开').click());expect(host.textContent).not.toContain('草稿内容');
 });
 it('closes a pristine editor without an unnecessary confirmation',async()=>{
  const closed=vi.fn();function Editor(){const {requestLeave,guard}=useEditorGuard(false);return <><Button onClick={()=>requestLeave(closed)}>关闭编辑</Button>{guard}</>;}
  await render(createElement(Editor));await flush(()=>button('关闭编辑').click());expect(closed).toHaveBeenCalledOnce();expect(document.querySelector('[role=dialog]')).toBeNull();
 });
});
describe('prompt detail read feedback',()=>{
 it('shows loading immediately and ignores a late response after cancelling the read',async()=>{
  const template={id:'prompt',name:'测试提示词',category:'通用',supportedOperations:['chat'],variables:[],description:'测试说明',updatedAt:'2026-11-07T00:00:00Z'};
  let finish!:(response:Response)=>void;const detail=new Promise<Response>(resolve=>{finish=resolve;});
  vi.stubGlobal('fetch',vi.fn((url:RequestInfo|URL)=>String(url).includes('/prompt-templates?')?Promise.resolve(new Response(JSON.stringify({items:[template],nextCursor:null}),{status:200})):detail));
  function Prompts() {
    const navigate = useNavigate();
    return <PromptTemplates actor={{role:'admin', userId:'test'} as Actor} onHref={href => void navigate(href)}/>;
  }
  await render(<QueryClientProvider client={client}><MemoryRouter initialEntries={['/prompts']}><Prompts/></MemoryRouter></QueryClientProvider>);
  await flush();
  await flush(()=>host.querySelector<HTMLButtonElement>('.prompt-card-main')!.click());
  expect(document.querySelector('[role=dialog]')).toBeNull();
  expect(host.textContent).toContain('正在读取提示词详情');
  await flush(()=>button('返回列表').click());
  await flush();
  expect(document.activeElement).toBe(host.querySelector('.prompt-card-main'));
  await flush(()=>finish(new Response(JSON.stringify({...template,content:'迟到的详情'}),{status:200})));expect(document.querySelector('[role=dialog]')).toBeNull();expect(host.textContent).not.toContain('迟到的详情');
 });
});
