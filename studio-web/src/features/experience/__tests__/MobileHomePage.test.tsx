import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { describe, expect, it } from 'vitest';
import type { MobileHome, MobilePresentation } from '@agent-studio/contracts/legacy/agent/mobile-home';
import { MobileHomePage, MobilePhone, mobileStyles } from '@/features/experience/MobileHomePage';
import type {AgentRunView} from '@agent-studio/contracts/legacy/agent/executions';
import {mobileAcceptedSession,mobileSessionWithRun} from '@/features/experience/hooks/useMobileExperience';
const document: MobileHome = { kind: 'mobile_home', name: '我的服务助手', applicationId: '11111111-1111-4111-8111-111111111111', style: 'chatgpt', title: '需要什么帮助？', description: '欢迎提问', inputPlaceholder: '输入你的问题', questions: ['查询订单'], showHistory: true, showAttachments: false, showVoice: false, cardVersionIds: [] };
describe('P17/P18共用手机渲染（SSR，不代表浏览器交互验收）', () => {
  it('草稿预览从配置读取，不生成示例订单或模拟执行', () => { const html = renderToStaticMarkup(createElement(MobilePhone, { document, preview: true })); expect(html).toContain('我的服务助手'); expect(html).toContain('需要什么帮助？'); expect(html).toContain('输入你的问题'); expect(html).toContain('查询订单'); expect(html).toContain('disabled'); expect(html).not.toContain('MOCK-SF'); expect(html).not.toContain('运行中'); });
  it('五种风格共享同一组件和内容，不切换数据源', () => { for (const style of Object.keys(mobileStyles) as MobileHome['style'][]) { const html = renderToStaticMarkup(createElement(MobilePhone, { document: { ...document, style }, preview: true })); expect(html).toContain(`mh-phone--${style}`); expect(html).toContain(document.name); } });
  it('用户文本保持纯文本，助手使用安全Markdown，无HTML执行', () => { const html = renderToStaticMarkup(createElement(MobilePhone, { document, messages: [{ id: 'u', role: 'user', sequence: '0', content: '**用户文字**', runId: 'run', createdAt: '2026-09-27T00:00:00Z' }, { id: 'a', role: 'assistant', sequence: '1', content: '## 标题\n\n**加粗**\n<script>alert(1)</script>\n[链接](javascript:alert(1))', runId: 'run', createdAt: '2026-09-27T00:00:00Z' }] })); expect(html).toContain('**用户文字**'); expect(html).toContain('<h2>标题</h2>'); expect(html).toContain('<strong>加粗</strong>'); expect(html).not.toContain('<script>'); expect(html).not.toContain('href="javascript:'); });
  it('页面SSR不依赖window，也不将未加载数据伪装为已发布', () => { const client = new QueryClient(); try { const html = renderToStaticMarkup(createElement(QueryClientProvider, { client }, createElement(MobileHomePage, { onNavigate: () => {}, onHref: () => {}, mode: 'experience' }))); expect(html).toContain('正在读取首页模板'); expect(html).not.toContain('MOCK-SF'); } finally { client.clear(); } });
});

describe('Java 手机接入接收确认与固定会话',()=>{
  const presentation:MobilePresentation={homeId:'11111111-1111-4111-8111-111111111111',versionId:'22222222-2222-4222-8222-222222222222',revision:1,deploymentId:null,document,cards:[]};
  const run:AgentRunView={id:'actual-official-run',sessionId:'actual-platform-session',applicationVersionId:'fixed-version',engine:'agentscope-service-java-2.0.4',input:'订单 B',status:'running',result:null,errorCode:null,safeMessage:null,lastSequence:'1',createdAt:'2026-11-01T13:00:00Z'};
  it('已接收但尚无 Run 时只保存官方返回会话，不制造运行记录',()=>{
    expect(mobileAcceptedSession({accepted:true,sessionId:run.sessionId,run:null,presentation})).toBe(run.sessionId);
    expect(mobileSessionWithRun(undefined,presentation,null)).toEqual({presentation,runs:[]});
  });
  it('拒绝不同会话的运行回执，不能将它显示到当前手机会话',()=>{
    expect(()=>mobileAcceptedSession({accepted:true,sessionId:'other',run,presentation})).toThrow('接收确认');
    expect(mobileAcceptedSession({run,presentation})).toBe(run.sessionId);
  });
  it('首页发布更新不覆盖已有会话固定 presentation',()=>{
    const newer={...presentation,revision:2,document:{...document,title:'新版首页'}};
    expect(mobileSessionWithRun({presentation,runs:[run]},newer,null)).toEqual({presentation,runs:[run]});
    expect(mobileSessionWithRun(undefined,newer,null).presentation).toEqual(newer);
  });
  it('事件附带的真实运行投影替换同 Run，不重复拼接并保留其他运行',()=>{
    const older={...run,id:'previous-run',status:'failed' as const};const finished={...run,status:'succeeded' as const,result:{text:'真实结果'}};
    const result=mobileSessionWithRun({presentation,runs:[run,older]},presentation,finished);
    expect(result.runs).toEqual([finished,older]);expect(result.runs).toHaveLength(2);
  });
});
