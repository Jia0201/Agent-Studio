import { describe, expect, it } from 'vitest';
import {
  HOME_HREF,
  activeStudioNavigation,
  agentHref,
  modelHref,
  readStudioLocation,
  studioHref,
  studioPages,
} from '../navigation';

describe('React Router History 路径映射与模块化路由配置', () => {
  it.each(studioPages)(
    '页面 $id ($label) 映射到规范 History 路径 $href 且不含 hash',
    (page) => {
      expect(page.href.startsWith('/')).toBe(true);
      expect(page.href).not.toContain('#');
      expect(readStudioLocation(page.href)).toMatchObject({
        page: page.id,
        route: page.route ?? 'studio',
      });
      expect(readStudioLocation(page.href).canonicalPath).toBeUndefined();
    }
  );

  it('Skills 和 MCP 已从 agent 路由解耦为独立资源路由', () => {
    expect(readStudioLocation('/skills')).toMatchObject({
      page: 'P13',
      route: 'skills',
      navigationPage: 'P13',
    });
    expect(readStudioLocation('/skills/builder')).toMatchObject({
      page: 'skill-builder',
      route: 'skills',
      navigationPage: 'P13',
    });
    expect(readStudioLocation('/skills/edit', '?resource=abc')).toMatchObject({
      page: 'P14',
      route: 'skills',
      navigationPage: 'P13',
    });
    expect(readStudioLocation('/mcp')).toMatchObject({
      page: 'P15',
      route: 'mcp',
      navigationPage: 'P15',
    });
    expect(readStudioLocation('/mcp/tools', '?resource=xyz')).toMatchObject({
      page: 'P16',
      route: 'mcp',
      navigationPage: 'P15',
    });
  });

  it('所有模型实验与管理路由使用规范 History 路径', () => {
    for (const route of [
      'chat',
      'text',
      'image',
      'audio',
      'video',
      'decision',
      'vector',
      'models',
      'prompts',
      'history',
      'usage',
    ] as const) {
      const expected =
        route === 'history' || route === 'usage' ? 'studio' : route;
      expect(readStudioLocation(modelHref(route), '', true).route).toBe(
        expected
      );
      expect(modelHref(route).startsWith('/')).toBe(true);
    }
  });

  it('无效路径回退首页，禁用向量时回退对话，清理 trailing slash 和废弃 view 参数', () => {
    for (const path of ['', '/', '/missing', '/P99?run=not-a-run']) {
      expect(readStudioLocation(path)).toMatchObject({
        page: 'P00',
        canonicalPath: HOME_HREF,
      });
    }
    expect(readStudioLocation('/playground/vector')).toMatchObject({
      route: 'chat',
      canonicalPath: modelHref('chat'),
    });
    expect(
      readStudioLocation('/agents/members', '?application=app&view=trace')
    ).toMatchObject({
      page: 'P06',
      agentView: 'member',
      canonicalPath: '/agents/members?application=app',
    });
    const mcpDebug = readStudioLocation('/mcp', '?resource=mcp-1&view=debug');
    expect(mcpDebug).toMatchObject({
      page: 'P15',
      route: 'mcp',
      href: '/mcp?resource=mcp-1&view=debug',
    });
    expect(mcpDebug.canonicalPath).toBeUndefined();
    const obsTrace = readStudioLocation('/observability/agents/trace?application=app&run=run');
    expect(obsTrace).toMatchObject({
      route: 'agent',
      page: 'P08',
      agentView: 'trace',
      navigationPage: 'P20',
    });
    expect(obsTrace.canonicalPath).toBeUndefined();
    const obsContext = readStudioLocation('/observability/agents/context?application=app&run=run');
    expect(obsContext).toMatchObject({
      route: 'agent',
      page: 'P09',
      agentView: 'context',
      navigationPage: 'P20',
    });
    expect(obsContext.canonicalPath).toBeUndefined();
    expect(
      readStudioLocation('/cards/edit?id=a?b')
    ).toMatchObject({
      page: 'P27',
      href: '/cards/edit?id=a%3Fb',
    });
    expect(readStudioLocation('/experience/')).toMatchObject({
      page: 'P17',
      canonicalPath: '/experience',
    });
  });

  it('构建路径时保留所有查询参数及特殊字符', () => {
    const query = new URLSearchParams([
      ['id', 'hello?world'],
      ['tag', 'a'],
      ['tag', 'b'],
    ]);
    expect(studioHref('P27', query)).toBe(
      '/cards/edit?id=hello%3Fworld&tag=a&tag=b'
    );
  });

  it.each([
    ['/agents/trace?application=app', 'P04'],
    ['/agents/context?application=app&run=run', 'P04'],
    ['/agents/preview?application=app', 'P17'],
    ['/observability/agents/trace?application=app&run=run', 'P20'],
    ['/observability/agents/context?application=app&run=run', 'P20'],
    ['/explore/agents/preview?application=app&deployment=published', 'P17'],
    ['/explore/agents/chat?application=app&deployment=published', 'P01'],
    ['/explore/agents/trace?application=app&run=run', 'P01'],
    ['/explore/agents/context?application=app&run=run', 'P01'],
    ['/skills/edit?id=skill', 'P13'],
    ['/mcp/tools?id=mcp', 'P15'],
    ['/cards/edit?id=card', 'P25'],
    ['/explore/agents/detail?id=app', 'P01'],
    ['/experience?home=home', 'P17'],
    ['/mobile-home?home=home', 'P18'],
    ['/observability/debug?run=run&session=session', 'P20'],
    ['/observability/history', 'P20'],
    ['/playground/image', 'P03'],
    ['/playground/decision', 'P03'],
  ])('子路径 %s 高亮正确的一级导航 %s', (href, navigationPage) => {
    expect(readStudioLocation(href)).toMatchObject({ navigationPage });
  });

  it('agentHref 按归属模块生成不带 hash 的作用域路径', () => {
    expect(agentHref('trace', { run: 'run' }, 'P20')).toBe(
      '/observability/agents/trace?run=run'
    );
    expect(agentHref('context', { run: 'run' }, 'P01')).toBe(
      '/explore/agents/context?run=run'
    );
    expect(agentHref('mobile-preview', { application: 'app' }, 'P01')).toBe(
      '/experience?application=app'
    );
    expect(agentHref('orchestration', { application: 'app' }, 'P01')).toBe(
      '/agents/orchestration?application=app'
    );
    expect(activeStudioNavigation('P06')).toBe('P04');
  });
});
