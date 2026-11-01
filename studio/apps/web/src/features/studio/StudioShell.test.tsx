import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { AgentSidebar } from '../../AgentSidebar';
import { activeStudioNavigation, readStudioLocation, studioPages } from '../../routes';
import { StudioRunsTable } from './StudioHome';
import { runHref } from './contracts';
import { ResultCardPreview } from './CardsPage';

describe('20260927 新版工作台导航合同',()=>{
  it('覆盖 28 页但没有不存在的 P24，顶级菜单严格对应新版 17 项',()=>{
    expect(studioPages).toHaveLength(29);
    expect(new Set(studioPages.map(page=>page.id)).size).toBe(29);
    expect(studioPages.some(page=>String(page.id)==='P24')).toBe(false);
    expect(studioPages.filter(page=>page.navigation).map(page=>page.label)).toEqual(['首页','Agent 广场','模型广场','智能体验','Agent 操场','模板中心','AI 对话首页','卡片配置','Skills','MCP 管理','提示词模板','模型管理','记忆','知识服务','观测中心','租户与空间','系统设置']);
  });
  it('默认进入首页，保留全部既有模型和管理深链接',()=>{
    expect(readStudioLocation('').page).toBe('P00');
    for(const route of ['chat','text','image','audio','video'])expect(readStudioLocation(`#${route}`)).toMatchObject({route,page:'P03'});
    expect(readStudioLocation('#models')).toMatchObject({route:'models',page:'P19'});
    expect(readStudioLocation('#prompts').route).toBe('prompts');
    expect(readStudioLocation('#history').page).toBe('P20');
    expect(readStudioLocation('#vector').route).toBe('chat');
    expect(readStudioLocation('#vector','/',true).route).toBe('vector');
  });
  it('Pxx 直链标准化时保留应用、Run 与 Session 身份',()=>{
    const result=readStudioLocation('#P08?application=app-1&run=run-2&session=session-3');
    expect(result).toMatchObject({route:'agent',page:'P08',agentView:'trace'});
    expect(result.canonicalHash).toBe('#/agents/trace?application=app-1&run=run-2&session=session-3');
    expect(activeStudioNavigation('P06')).toBe('P04');
    expect(activeStudioNavigation('P09')).toBe('P04');
  });
  it('侧栏使用新版导航，不携带原型示例数量或旧 R2 项目块',()=>{
    const html=renderToStaticMarkup(createElement(AgentSidebar,{page:'P00',expanded:true,onNavigate:()=>undefined,close:()=>undefined,userMenu:createElement('button',null,'账户')}));
    expect(html).toContain('aria-label="工作台页面"');
    expect(html).toContain('aria-current="page"');
    expect(html).toContain('模型广场');
    expect(html).toContain('Agent 操场');
    expect(html).not.toContain('sidebar-project');
    expect(html).not.toContain('示例租户');
    expect(html).not.toContain('向量');
  });
  it('近期运行使用服务端输入与状态，不把停止请求显示为终态',()=>{
    const run={id:'run-1',applicationId:'app-1',applicationName:'真实记录名称',status:'cancel_requested',createdAt:'2026-09-27T00:00:00Z',input:'任务内容'};
    const html=renderToStaticMarkup(createElement(StudioRunsTable,{runs:[run],onHref:()=>undefined}));
    expect(html).toContain('任务内容');expect(html).toContain('真实记录名称');expect(html).toContain('停止中');expect(html).not.toContain('已完成');
    expect(runHref(run)).toBe('#/observability/agents/trace?application=app-1&run=run-1');
  });
  it('结果卡片使用纯文本安全预览，保留 0 和 false，不沿原型链取值',()=>{
    const html=renderToStaticMarkup(createElement(ResultCardPreview,{document:{kind:'result_card',name:'预览测试',description:'',type:'fields',tone:'neutral',fields:[{label:'数值',path:'count'},{label:'开关',path:'enabled'},{label:'恶意内容',path:'body'},{label:'禁止路径',path:'constructor.prototype'}],sampleData:{count:0,enabled:false,body:'<script>alert(1)</script>'}}}));
    expect(html).toContain('<dd>0</dd>');expect(html).toContain('<dd>false</dd>');expect(html).toContain('&lt;script&gt;');expect(html).not.toContain('<script>');expect(html).toContain('未提供');expect(html).toContain('不代表实际业务结果');
  });
});
