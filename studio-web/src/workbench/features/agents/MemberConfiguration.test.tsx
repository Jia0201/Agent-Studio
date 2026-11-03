import {createElement} from 'react';
import {renderToStaticMarkup} from 'react-dom/server';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {describe,it,expect} from 'vitest';
import {MemberConfiguration,MemberConfigSection} from './MemberConfiguration';

describe('成员配置渐进披露',()=>{
 it('折叠区域不预先挂载其参数或资源内容',()=>{
  const html=renderToStaticMarkup(createElement(MemberConfigSection,{label:'MCP 工具',children:createElement('p',null,'资源详情只在展开后显示')}));
  expect(html).toContain('<summary>MCP 工具</summary>');
  expect(html).not.toContain('资源详情只在展开后显示');
 });
 it('主页面优先名称、模型、提示词，不生成画布侧栏或第二份保存操作',()=>{
  const client=new QueryClient();
  const html=renderToStaticMarkup(createElement(QueryClientProvider,{client,children:createElement(MemberConfiguration,{
   saveInHeader:true,definition:{kind:'single',templateKey:'single',members:[{key:'main',name:'客服成员',role:'assistant',systemPrompt:'提供客户帮助',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[],memoryResourceIds:['99999999-9999-4999-8999-999999999999']}]},selectedKey:'main',deployments:[],onSelect:()=>{},onChange:()=>{},onSave:()=>{},saving:false,dirty:false,onResources:()=>{},
  })}));
  expect(html).toContain('as-member-config--page');
  expect(html.indexOf('id="member-name"')).toBeLessThan(html.indexOf('aria-label="成员模型配置"'));
  expect(html.indexOf('aria-label="成员模型配置"')).toBeLessThan(html.indexOf('id="member-prompt"'));
  expect(html).not.toContain('as-member-inspector');expect(html).not.toContain('as-member-drawer');expect(html).not.toContain('as-pane-footer');
  expect(html).not.toContain('id="member-turns"');expect(html).not.toContain('id="member-role"');
  expect(html).toContain('上下文与运行限制');expect(html).toContain('MCP 工具');expect(html).toContain('记忆');
 });
});
