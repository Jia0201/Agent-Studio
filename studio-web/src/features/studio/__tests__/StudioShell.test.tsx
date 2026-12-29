import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { AgentSidebar } from '@/layout/AgentSidebar';
import { activeStudioNavigation, readStudioLocation, studioPages } from '@/router';
import { StudioRunsTable } from '@/features/studio/StudioHome';
import { runHref } from '@/features/studio/contracts';
import { A2uiMessage } from '@/shared/ui/A2uiMessage';
import { A2UI_DEMO_PRESETS } from '@agent-studio/contracts/a2ui';

describe('20260927 新版工作台导航合同',()=>{
  it('智能创建作为 Skills 子页，模板中心只保留页面路由，保留 P24 空位',()=>{
    expect(studioPages).toHaveLength(41);
    expect(readStudioLocation('/knowledge/graph')).toMatchObject({page:'knowledge-graph',navigationPage:'P22',label:'知识图谱'});
    expect(readStudioLocation('/knowledge/test')).toMatchObject({page:'knowledge-test',navigationPage:'P22',label:'检索测试'});
    expect(readStudioLocation('/knowledge/tasks')).toMatchObject({page:'knowledge-tasks',navigationPage:'P22',label:'加工任务'});
    expect(readStudioLocation('/knowledge/recalls')).toMatchObject({page:'knowledge-recalls',navigationPage:'P22',label:'召回记录'});
    expect(studioPages.find(page=>page.id==='skill-builder')).toMatchObject({parent:'P13',href:'/skills/builder'});
    expect(new Set(studioPages.map(page=>page.id)).size).toBe(studioPages.length);
    expect(studioPages.some(page=>String(page.id)==='P24')).toBe(false);
    expect(studioPages.filter(page=>page.navigation).map(page=>page.label)).toEqual(['首页','Agent 广场','模型广场','智能体验','Agent 操场','AI 对话首页','卡片配置','Skills','MCP 管理','工具','提示词模板','模型管理','知识服务','观测中心','评测中心','租户与空间','系统设置']);
    expect(readStudioLocation('/tools')).toMatchObject({page:'tools',group:'资源',navigationPage:'tools'});
    expect(readStudioLocation('/templates').page).toBe('P26');
    expect(readStudioLocation('/P26').canonicalPath).toBe('/templates');
  });
  it('默认进入首页，保留全部既有模型和管理深链接',()=>{
    expect(readStudioLocation('/').page).toBe('P00');
    for(const route of ['chat','text','image','audio','video'])expect(readStudioLocation(`/playground/${route}`)).toMatchObject({route,page:'P03'});
    expect(readStudioLocation('/models')).toMatchObject({route:'models',page:'P19'});
    expect(readStudioLocation('/prompts').route).toBe('prompts');
    expect(readStudioLocation('/observability/history').page).toBe('observation-models');
    expect(readStudioLocation('/playground/vector').route).toBe('chat');
    expect(readStudioLocation('/playground/vector','',true).route).toBe('vector');
  });
  it('页面直链标准化时保留应用、Run 与 Session 身份',()=>{
    const result=readStudioLocation('/P08','?application=app-1&run=run-2&session=session-3');
    expect(result).toMatchObject({route:'agent',page:'P08',agentView:'trace'});
    expect(result.canonicalPath).toBe('/agents/trace?application=app-1&run=run-2&session=session-3');
    expect(activeStudioNavigation('P06')).toBe('P04');
    expect(activeStudioNavigation('P09')).toBe('P04');
  });
  it.each([
    ['/observability','链路观测'], ['/observability/debug','Debug'],
    ['/observability/history','模型记录'], ['/observability/usage','模型统计'],
  ])('观测中心二级导航在 %s 展开并高亮 %s', (href,label) => {
    const location = readStudioLocation(href);
    expect(location).toMatchObject({navigationPage:'P20',observationTab:expect.any(String),label});
    const html = renderToStaticMarkup(createElement(AgentSidebar,{
      page:location.page,expanded:true,onNavigate:()=>undefined,close:()=>undefined,
    }));
    expect(html).toContain('aria-label="观测中心" aria-expanded="true"');
    expect(html).toContain('href="' + href + '" aria-current="page">' + label + '</a>');
    expect([...html.matchAll(/<a href="(\/observability[^"]*)"/g)].map(match => match[1])).toEqual([
      '/observability','/observability/debug','/observability/history','/observability/usage',
    ]);
  });
  it('侧栏使用新版导航，不携带原型示例数量或旧 R2 项目块',()=>{
    const html=renderToStaticMarkup(createElement(AgentSidebar,{page:'P00',expanded:true,onNavigate:()=>undefined,close:()=>undefined,userMenu:createElement('button',null,'账户')}));
    expect(html).toContain('aria-label="工作台页面"');
    expect(html).toContain('aria-current="page"');
    expect(html).toContain('模型广场');
    expect(html).toContain('Agent 操场');
    expect(html).not.toContain('模板中心');
    expect(html).not.toContain('sidebar-project');
    expect(html).not.toContain('示例租户');
    expect(html).not.toContain('向量');
  });
  it('近期运行使用服务端输入与状态，不把停止请求显示为终态',()=>{
    const run={id:'run-1',applicationId:'app-1',applicationName:'真实记录名称',status:'cancel_requested',createdAt:'2026-09-27T00:00:00Z',input:'任务内容'};
    const html=renderToStaticMarkup(createElement(StudioRunsTable,{runs:[run],onHref:()=>undefined}));
    expect(html).toContain('任务内容');expect(html).toContain('真实记录名称');expect(html).toContain('停止中');expect(html).not.toContain('已完成');
    expect(runHref(run)).toBe('/observability/debug?application=app-1&run=run-1');
  });
  it('A2UI 动态卡片支持图文混排并阻断恶意脚本，保留普通文本安全渲染',()=>{
    const mixed=`订单查询完成：\n\n\`\`\`a2ui\n${A2UI_DEMO_PRESETS[0].jsonl}\n\`\`\`\n\n<script>alert(1)</script>`;
    const html=renderToStaticMarkup(createElement(A2uiMessage,{text:mixed}));
    expect(html).toContain('订单查询完成');
    expect(html).toContain('data-surface-id="order-card"');
    expect(html).toContain('&lt;script&gt;');
    expect(html).not.toContain('<script>');
  });
});
