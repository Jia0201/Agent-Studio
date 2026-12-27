import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it } from 'vitest';
import type { MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import { MobileHomePage, MobilePhone, mobileStyles } from '@/features/experience/MobileHomePage';
const document: MobileHome = { kind: 'mobile_home', name: '我的服务助手', applicationId: '11111111-1111-4111-8111-111111111111', style: 'chatgpt', title: '需要什么帮助？', description: '欢迎提问', inputPlaceholder: '输入你的问题', questions: ['查询订单'], showHistory: true, showAttachments: false, showVoice: false, cardVersionIds: [] };
describe('P17/P18共用手机渲染（SSR，不代表浏览器交互验收）', () => {
  it('草稿预览从配置读取，不生成示例订单或模拟执行', () => { const html = renderToStaticMarkup(createElement(MobilePhone, { document, preview: true })); expect(html).toContain('我的服务助手'); expect(html).toContain('需要什么帮助？'); expect(html).toContain('输入你的问题'); expect(html).toContain('查询订单'); expect(html).toContain('disabled'); expect(html).not.toContain('MOCK-SF'); expect(html).not.toContain('运行中'); });
  it('五种风格共享同一组件和内容，不切换数据源', () => { for (const style of Object.keys(mobileStyles) as MobileHome['style'][]) { const html = renderToStaticMarkup(createElement(MobilePhone, { document: { ...document, style }, preview: true })); expect(html).toContain(`mh-phone--${style}`); expect(html).toContain(document.name); } });
  it('用户文本保持纯文本，助手使用安全Markdown，无HTML执行', () => { const html = renderToStaticMarkup(createElement(MobilePhone, { document, messages: [{ id: 'u', role: 'user', sequence: '0', content: '**用户文字**', runId: 'run', createdAt: '2026-09-27T00:00:00Z' }, { id: 'a', role: 'assistant', sequence: '1', content: '## 标题\n\n**加粗**\n<script>alert(1)</script>\n[链接](javascript:alert(1))', runId: 'run', createdAt: '2026-09-27T00:00:00Z' }] })); expect(html).toContain('**用户文字**'); expect(html).toContain('<h2>标题</h2>'); expect(html).toContain('<strong>加粗</strong>'); expect(html).not.toContain('<script>'); expect(html).not.toContain('href="javascript:'); });
  it('页面SSR不依赖window，也不将未加载数据伪装为已发布', () => { const client = new QueryClient(); try { const html = renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(MobileHomePage, { onNavigate: () => {}, onHref: () => {}, mode: 'experience' }))); expect(html).toContain('正在读取首页模板'); expect(html).not.toContain('MOCK-SF'); } finally { client.clear(); } });
});
