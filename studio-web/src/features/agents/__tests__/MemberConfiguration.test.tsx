// @vitest-environment jsdom
import {act,createElement} from 'react';
import {createRoot} from 'react-dom/client';
import {renderToStaticMarkup} from 'react-dom/server';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {describe,it,expect,vi} from 'vitest';
import {createAgentApplicationSchema,patchAgentDraftSchema} from '@agent-studio/contracts/legacy/agent/applications';
import {MemberConfiguration,MemberConfigSection} from '@/features/agents/components/MemberConfiguration';
import {singleMemberDraft} from '../creation/execution';
import type {AgentDraftDefinition} from '../types';

describe('成员配置渐进披露',()=>{
 it.each([32768,32769])('创建和保存草稿采用相同的系统提示词上限，长度 %i',length=>{
  const systemPrompt='字'.repeat(length);
  const member={key:'main',name:'客服',role:'assistant',systemPrompt,deploymentId:null,skillVersionIds:[],mcpConnectionIds:[]};
  const definition={kind:'single',templateKey:'single'};
  expect(createAgentApplicationSchema.safeParse({...definition,name:member.name,systemPrompt}).success).toBe(length===32768);
  const saved=patchAgentDraftSchema.safeParse({definition:{...definition,members:[member]}});
  expect(saved.success).toBe(length===32768);
  if(!saved.success)expect(saved.error.issues[0].path).toEqual(['definition','members',0,'systemPrompt']);
 });
 it('旧团队只剩一人时可以显式转为单智能体，保留原始配置和成员资源',()=>{
  const draft: AgentDraftDefinition={kind:'multi',templateKey:'supervisor',members:[
   {key:'main',name:'客服',role:'coordinator',systemPrompt:'核对数据',deploymentId:null,
    skillVersionIds:['skill'],mcpConnectionIds:[],memoryResourceIds:[],allowTargets:['old']},
  ]};
  const render=(definition:AgentDraftDefinition)=>renderToStaticMarkup(createElement(QueryClientProvider,{
   client:new QueryClient(),children:createElement(MemberConfiguration,{
    isolation:'required',definition,selectedKey:'main',deployments:[],onSelect:()=>{},onChange:()=>{},onSave:()=>{},saving:false,dirty:false,
   }),
  }));
  expect(render(draft)).toContain('转为单智能体');
  const next=singleMemberDraft(draft);
  expect(render(next)).not.toContain('转为单智能体');
  expect(next).toMatchObject({kind:'single',templateKey:'single',members:[{allowTargets:[],skillVersionIds:['skill']}]});
  expect(draft.members[0].allowTargets).toEqual(['old']);
  const multi={...draft,members:[...draft.members,{...draft.members[0],key:'worker'}]};
  expect(singleMemberDraft(multi)).toBe(multi);
 });
 it('仅列出空间已发布卡片，保留旧引用的移除入口，不展示工作稿内容',()=>{
  const client=new QueryClient();
  client.setQueryData(['studio-a2ui','cards','published'],{items:[
   {id:'published-id',document:{name:'已发布的订单',category:'order'}},
  ]});
  const member={key:'main',name:'客服',role:'assistant',systemPrompt:'',deploymentId:null,skillVersionIds:[],
   mcpConnectionIds:[],memoryResourceIds:[],a2uiEnabled:true,a2uiCardIds:['published-id','private-old-id-819620']};
  const html=renderToStaticMarkup(createElement(QueryClientProvider,{client,children:createElement(MemberConfiguration,{
   definition:{kind:'single',templateKey:'single',members:[member]},selectedKey:'main',deployments:[],
   onSelect:()=>{},onChange:()=>{},onSave:()=>{},saving:false,dirty:false,
  })}));
  expect(html).toContain('已发布的订单');
  expect(html).toContain('尾号 819620');
  expect(html).not.toContain('private-old-id');
  expect(html.match(/移除此引用/g)).toHaveLength(1);
  expect(html).not.toMatch(/开启后，智能体可以把|挂载已发布卡片|选择后，智能体会参考/);
 });
 it('已选 12 张卡片时仍能取消选择，空列表仍给出发布提示',()=>{
  const client=new QueryClient();
  const items=Array.from({length:13},(_,i)=>({id:String(i),document:{name:'卡片'+i,category:'order'}}));
  const member={key:'main',name:'客服',role:'assistant',systemPrompt:'',deploymentId:null,skillVersionIds:[],
   mcpConnectionIds:[],a2uiEnabled:true,a2uiCardIds:items.slice(0,12).map(card=>card.id)};
  const render=()=>renderToStaticMarkup(<QueryClientProvider client={client}>
   <MemberConfiguration definition={{kind:'single',templateKey:'single',members:[member]}} deployments={[]}
    onSelect={vi.fn()} onChange={vi.fn()} onSave={vi.fn()} saving={false} dirty={false}/>
  </QueryClientProvider>);
  client.setQueryData(['studio-a2ui','cards','published'],{items});
  const panel=document.createElement('div');
  panel.innerHTML=render();
  const cards=panel.querySelectorAll<HTMLInputElement>('.as-builder-a2ui-guides input');
  expect(cards).toHaveLength(13);
  expect(cards[0].checked).toBe(true);
  expect(cards[0].disabled).toBe(false);
  expect(cards[12].disabled).toBe(true);
  client.setQueryData(['studio-a2ui','cards','published'],{items:[]});
  expect(render()).toContain('当前空间暂无已发布的卡片');
 });
 it('高级设置仅保留成员身份和模型参数，修改职责时保留历史运行策略和上下文工具',async()=>{
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  vi.stubGlobal('ResizeObserver',class {observe(){} unobserve(){} disconnect(){}});
  const client=new QueryClient();
  const host=document.createElement('div');
  const root=createRoot(host);
  const onChange=vi.fn();
  const definition:AgentDraftDefinition={kind:'single',templateKey:'single',members:[{
   key:'main',name:'客服',role:'咨询',systemPrompt:'',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[],
   executionPolicy:{maxTurns:6,timeoutSeconds:90},toolIds:['application_context'],
   contextPolicy:{triggerRatio:0.8,reserveRatio:0.3,toolResultLimit:8192},
  }]};
  try {
   await act(async()=>root.render(<QueryClientProvider client={client}>
    <MemberConfiguration definition={definition} deployments={[]} onSelect={vi.fn()} onChange={onChange}
     onSave={vi.fn()} saving={false} dirty={false}/>
   </QueryClientProvider>));
   expect(host.querySelector('[aria-label="上下文压缩"]')).not.toBeNull();
   expect(host.querySelector('[aria-label="执行限制"]')).not.toBeNull();
   const advanced=[...host.querySelectorAll('button')].find(el=>el.textContent==='高级设置')!;
   await act(async()=>advanced.click());
   expect([...host.querySelectorAll('.as-builder-advanced h4')].map(el=>el.textContent)).toEqual(['成员身份','模型参数']);
   expect(host.querySelector('.as-icon-picker-trigger')).not.toBeNull();
   expect(host.querySelector('#member-turns, #member-timeout')).toBeNull();
   expect(host.textContent).not.toMatch(/允许读取当前应用上下文|历史配置仅供查看/);
   const role=host.querySelector<HTMLInputElement>('#member-role')!;
   await act(async()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(role,'售后支持');
    role.dispatchEvent(new Event('input',{bubbles:true}));
   });
   expect(onChange).toHaveBeenCalledWith({...definition,members:[{...definition.members[0],role:'售后支持'}]});
  } finally {
   await act(async()=>root.unmount());
   client.clear();
   vi.unstubAllGlobals();
  }
 });
 it('折叠区域不预先挂载其参数或资源内容',()=>{
  const html=renderToStaticMarkup(createElement(MemberConfigSection,{label:'MCP 工具',children:createElement('p',null,'资源详情只在展开后显示')}));
  expect(html).toContain('<summary>MCP 工具</summary>');
  expect(html).not.toContain('资源详情只在展开后显示');
 });
 it('主页面采用与首页创建一致的分标签布局，优先名称、模型、提示词与执行设置',()=>{
  const client=new QueryClient();
  const html=renderToStaticMarkup(createElement(QueryClientProvider,{client,children:createElement(MemberConfiguration,{
   saveInHeader:true,definition:{kind:'single',templateKey:'single',members:[{key:'main',name:'客服成员',role:'assistant',systemPrompt:'提供客户帮助',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:['99999999-9999-4999-8999-999999999999']}]},selectedKey:'main',deployments:[],onSelect:()=>{},onChange:()=>{},onSave:()=>{},saving:false,dirty:false,
  })}));
  expect(html).toContain('as-member-config--page');
  expect(html).toContain('Agent 配置');
  expect(html.indexOf('id="member-name"')).toBeLessThan(html.indexOf('aria-label="成员模型配置"'));
  expect(html.indexOf('aria-label="成员模型配置"')).toBeLessThan(html.indexOf('id="member-prompt"'));
  expect(html).toMatch(/id="member-prompt"[^>]+maxlength="32768"/i);
  expect(html).toContain('6 / 32768');
  expect(html).not.toContain('as-member-inspector');expect(html).not.toContain('as-member-drawer');expect(html).not.toContain('as-pane-footer');
  expect(html).not.toContain('id="member-turns"');expect(html).not.toContain('id="member-role"');
  expect(html).toContain('高级设置');expect(html).toContain('MCP 工具');expect(html).not.toContain('记忆');
  expect(html).not.toContain('协作方式');
  expect(html).not.toContain('as-builder-shortcuts');
  expect(html).toContain('执行限制');
  expect(html).toContain('启用 A2UI 动态交互卡片');
 });
});
