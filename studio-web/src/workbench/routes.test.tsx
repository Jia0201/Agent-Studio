import { describe, expect, it } from 'vitest';
import { activeStudioNavigation, agentHref, HOME_HREF, modelHref, readStudioLocation, studioHref, studioPages } from './routes';

describe('语义路由与旧深链接兼容', () => {
  it.each(studioPages)('$label 的地址唯一且不暴露原型编号，旧编号保留查询参数', page => {
    expect(page.href).toMatch(/^#\/[a-z][a-z0-9/-]*$/);
    expect(studioPages.filter(item => item.href === page.href)).toHaveLength(1);
    expect(readStudioLocation(page.href)).toMatchObject({ page: page.id, route: page.route ?? 'studio' });
    expect(readStudioLocation(page.href).canonicalHash).toBeUndefined();
    const old = readStudioLocation(`#${page.id}?application=app&run=run&session=session&release=release&deployment=deployment`);
    expect(old.page).toBe(page.id);
    expect(old.canonicalHash).toBe(`${page.href}?application=app&run=run&session=session&release=release&deployment=deployment`);
  });
  it.each(['applications','create','orchestration','member','conversation','mobile-preview','trace','context','memory','skills','mcp','tests','releases','settings','external'])('旧 Agent view=%s 转换后保留上下文', view => {
    const href = agentHref(view, { application: 'app 1', session: 'session-2', run: 'run-3', deployment: 'deployment-4' });
    const legacy = readStudioLocation(`#agent?view=${view}&application=app+1&session=session-2&run=run-3&deployment=deployment-4`);
    expect(legacy.canonicalHash).toBe(href);
    expect(readStudioLocation(href).page).toBe(legacy.page);
    expect(href).not.toContain('view=');
  });
  it.each(['chat','text','image','audio','video','vector','history','usage','models','prompts'] as const)('旧业务 %s 链接兼容', route => {
    const expected=['history','usage'].includes(route)?'studio':route;
    expect(readStudioLocation(`#${route}`, '/', true)).toMatchObject({ route:expected, canonicalHash: modelHref(route) });
    expect(readStudioLocation(modelHref(route), '/', true).route).toBe(expected);
  });
  it('空路径、未知路径和关闭的向量页面回到明确的可用页面', () => {
    for (const hash of ['', '#', '#/', '#P99?run=not-a-run', '#/missing']) {
      expect(readStudioLocation(hash, '/home/ai-studio')).toMatchObject({ page: 'P00', canonicalHash: HOME_HREF });
    }
    expect(readStudioLocation('#/playground/vector')).toMatchObject({ route: 'chat', canonicalHash: modelHref('chat') });
    expect(readStudioLocation('#agent?view=unknown')).toMatchObject({ page: 'P04', canonicalHash: '#/agents' });
  });
  it('查询值、重复参数与子目录部署不丢失，旧 view 不能覆盖规范路径', () => {
    const query = new URLSearchParams('id=hello%3Fworld&tag=a&tag=b&view=trace');
    expect(studioHref('P27', query)).toBe('#/cards/edit?id=hello%3Fworld&tag=a&tag=b');
    expect(query.get('view')).toBe('trace');
    expect(readStudioLocation('#/agents/members?application=app&view=trace', '/home/ai-studio')).toMatchObject({ page: 'P06', agentView: 'member', canonicalHash: '#/agents/members?application=app' });
    expect(readStudioLocation('#/experience/', '/home/ai-studio')).toMatchObject({ page: 'P17', canonicalHash: '#/experience' });
  });
  it('每个页面只归属一个顶级菜单', () => {
    for (const page of studioPages) expect(studioPages.filter(item => item.navigation && item.id === activeStudioNavigation(page.id))).toHaveLength(1);
  });
  it.each([
    ['#/agents/trace?application=app', 'P04'],
    ['#/agents/context?application=app&run=run', 'P04'],
    ['#/agents/preview?application=app', 'P17'],
    ['#/observability/agents/trace?application=app&run=run', 'P20'],
    ['#/observability/agents/context?application=app&run=run', 'P20'],
    ['#/explore/agents/preview?application=app&deployment=published', 'P17'],
    ['#/explore/agents/chat?application=app&deployment=published', 'P01'],
    ['#/explore/agents/trace?application=app&run=run', 'P01'],
    ['#/explore/agents/context?application=app&run=run', 'P01'],
    ['#/skills/edit?id=skill', 'P13'], ['#/mcp/tools?id=mcp', 'P15'],
    ['#/cards/edit?id=card', 'P25'], ['#/explore/agents/detail?id=app', 'P01'],
    ['#/experience?home=home', 'P17'], ['#/mobile-home?home=home', 'P18'],
    ['#/observability/debug?run=run&session=session', 'P20'], ['#/observability/history', 'P20'], ['#/playground/image', 'P03'],
  ])('%s 的模块归属是 %s，而不是由复用的页面组件决定', (href, navigationPage) => {
    expect(readStudioLocation(href)).toMatchObject({ navigationPage });
  });
  it('共享子视图通过模块生成地址，明确的编辑操作才进入操场', () => {
    expect(agentHref('trace', {run:'run'}, 'P20')).toBe('#/observability/agents/trace?run=run');
    expect(agentHref('context', {run:'run'}, 'P01')).toBe('#/explore/agents/context?run=run');
    expect(agentHref('mobile-preview', {application:'app'}, 'P01')).toBe('#/experience?application=app');
    expect(agentHref('orchestration', {application:'app'}, 'P01')).toBe('#/agents/orchestration?application=app');
  });
});
