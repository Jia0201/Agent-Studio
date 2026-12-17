// @vitest-environment jsdom
import { act } from 'react';
import { createHash } from 'node:crypto';
import { createRoot, type Root } from 'react-dom/client';
import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, type Actor } from '@/shared/api/client';
import { ScriptModePicker } from '../components/ScriptModePicker';
import { ToolConfirmationPanel } from '../components/ToolConfirmationPanel';
import { useAgentPython, type ScriptModeControl } from '../hooks/useAgentPython';

vi.mock('@/shared/api/client', () => ({api: vi.fn()}));
const actor: Actor = {
  userId:'owner-a', workspaceId:'space-a', role:'member', workspaceName:'测试空间',
  environment:'test', mockEnabled:false,
};
const initial = {
  actor, personalDebug:true, applicationId:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', revision:1,
};
type Scope = Parameters<typeof useAgentPython>[0];
let control: ScriptModeControl | undefined;
let root: Root;
let container: HTMLDivElement;
function Harness(props: Scope) {
  control = useAgentPython(props);
  return control && <ScriptModePicker control={control}/>;
}
async function render(props: Partial<Scope>={}) {
  await act(async () => {root.render(<Harness {...initial} {...props}/>);});
}
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  container = document.createElement('div');
  root = createRoot(container);
  vi.mocked(api).mockReset().mockResolvedValue({enabled:true});
});
afterEach(() => {
  act(() => root.unmount());
  vi.unstubAllGlobals();
});

describe('对话脚本授权', () => {
  it('权限菜单显示当前模式、三档说明和沙箱边界，选择后关闭并可切换回来', async () => {
    await render();
    const trigger = container.querySelector<HTMLButtonElement>('button[aria-label="权限策略"]')!;
    expect(trigger.textContent).toBe('权限策略 · 按需执行');
    const open = async () => {
      await act(async () => trigger.click());
      return document.querySelector<HTMLElement>('[aria-label="选择权限策略"]')!;
    };
    const menu = await open();
    const choices = [...menu.querySelectorAll('button')];
    expect(choices.map(node => node.querySelector('span')?.firstChild?.textContent))
      .toEqual(['按需执行','每次确认','最大权限']);
    expect(choices.map(node => node.querySelector('small')?.textContent))
      .toEqual([expect.stringMatching(/附件.*自动.*确认/),expect.stringContaining('执行前'),expect.stringContaining('自动执行')]);
    expect(menu.querySelector('p')?.textContent).toMatch(/禁网沙箱.*新会话.*按需执行/);
    expect(choices.map(node => node.getAttribute('aria-pressed'))).toEqual(['true','false','false']);
    await act(async () => choices[2].click());
    expect(trigger.getAttribute('aria-expanded')).toBe('false');
    expect(control?.mode).toBe('full');
    expect(trigger.textContent).toBe('权限策略 · 最大权限');
    const reopened = await open();
    expect(reopened.querySelector('[aria-pressed=true]')?.textContent).toContain('最大权限');
    await act(async () => reopened.querySelector('button')!.click());
    expect(control?.mode).toBe('auto');
    expect(api).toHaveBeenCalledTimes(1);
  });

  it('默认按需，非本人调试、无身份和缺修订的入口均不发授权请求', async () => {
    for (const props of [{personalDebug:false}, {actor:undefined}, {applicationId:null}, {revision:0}]) {
      await render(props);
      expect(control).toBeUndefined();
    }
    expect(api).not.toHaveBeenCalled();
    await render();
    expect(api).toHaveBeenCalledWith('/agent-python?applicationId='+initial.applicationId,
      expect.objectContaining({cache:'no-store', redirect:'error'}));
    expect(control?.mode).toBe('auto');
  });

  it('切换身份、空间、应用、角色、配置修订和新会话均不继承最大权限', async () => {
    await render();
    for (const next of [
      {actor:{...actor,userId:'owner-b'}}, {actor:{...actor,workspaceId:'space-b'}},
      {actor:{...actor,role:'admin' as const}}, {revision:2}, {applicationId:'other'},
      {sessionId:'existing'}, {sessionId:'next'}, {},
    ]) {
      act(() => control?.setMode('full'));
      expect(control?.mode).toBe('full');
      await render(next);
      expect(control?.mode).toBe('auto');
    }
    act(() => control?.setMode('full'));
    act(() => control?.reset());
    expect(control?.mode).toBe('auto');
  });

  it('保留首条消息的确认偏好，只绑定服务端受理的会话', async () => {
    await render();
    act(() => control?.setMode('confirm'));
    await act(async () => {
      control?.bindFirstSession('accepted');
      root.render(<Harness {...initial} sessionId="accepted" checkingSession/>);
    });
    expect(control).toBeUndefined();
    expect(api).toHaveBeenCalledTimes(1);
    await render({sessionId:'accepted'});
    expect(control?.mode).toBe('confirm');
    expect(vi.mocked(api).mock.calls[1][0]).toBe('/agent-python?applicationId='+initial.applicationId+'&sessionId=accepted');
    await render({sessionId:'other'});
    expect(control?.mode).toBe('auto');
    expect(api).toHaveBeenCalledTimes(3);
  });

  it('历史会话核验期间隐藏上个会话的权限，拒绝和迟到响应不会重新开启', async () => {
    await render({sessionId:'personal'});
    act(() => control?.setMode('full'));
    let resolve!: (value: unknown) => void;
    vi.mocked(api).mockReturnValueOnce(new Promise(done => {resolve = done;}))
      .mockResolvedValueOnce({enabled:false});
    await render({sessionId:'pending'});
    expect(control).toBeUndefined();
    await render({sessionId:'published'});
    expect(control).toBeUndefined();
    await act(async () => resolve({enabled:true}));
    expect(control).toBeUndefined();
    expect(vi.mocked(api).mock.calls[2][0]).toBe('/agent-python?applicationId='+initial.applicationId+'&sessionId=published');
    await render({sessionId:'personal'});
    expect(control?.mode).toBe('auto');
    act(() => control?.setMode('full'));
    await render({sessionId:'personal',startsNewSession:true});
    expect(control?.mode).toBe('auto');
  });

  it('授权关闭、失败、过期响应和异常类型都不显示选项', async () => {
    let resolve!: (value: unknown) => void;
    vi.mocked(api).mockReturnValueOnce(new Promise(done => {resolve = done;}))
      .mockResolvedValueOnce({enabled:false}).mockRejectedValueOnce(new Error('denied'))
      .mockResolvedValueOnce({enabled:'true'});
    await render();
    expect(control).toBeUndefined();
    for (const revision of [2,3,4]) {
      await render({revision});
      expect(control).toBeUndefined();
    }
    expect(vi.mocked(api).mock.calls[0][1]?.signal?.aborted).toBe(true);
    await act(async () => resolve({enabled:true}));
    expect(control).toBeUndefined();
  });

  it('审批默认展示本次沙箱授权与摘要，不回显随运行返回的源码', () => {
    const ticket = {
      id:'550e8400-e29b-41d4-a716-446655440001', toolName:'studio_python', canDecide:true,
      expiresAt:'2099-01-01T00:00:00Z', inputSha256:'a'.repeat(64), code:'print(12345)',
    };
    const html = renderToStaticMarkup(<ToolConfirmationPanel review={{
      sessionId:'session', runId:'run', items:[{ticket,expired:false}], decide:vi.fn(), refresh:vi.fn(),
    }}/>);
    expect(html).toContain('运行 Python 脚本');
    expect(html).toContain('独立禁网沙箱');
    expect(html).toContain('脚本摘要');
    expect(html).toContain(ticket.inputSha256);
    expect(html).not.toContain(ticket.code);
  });
});

describe('按需核验待审批脚本', () => {
  const code = '# <b>合计</b>\nprint(sum([1, 2]))';
  const source = {
    code, approvalId:'550e8400-e29b-41d4-a716-446655440001', runId:'run-a',
    inputSha256:createHash('sha256').update(code).digest('hex'),
  };
  const ticket = {
    id:source.approvalId, toolName:'studio_python', canDecide:true,
    expiresAt:'2099-01-01T00:00:00Z', inputSha256:source.inputSha256,
  };
  const decide = vi.fn();
  function panel(overrides: {sessionId?:string; authorized?:boolean; cancelling?:boolean; expired?:boolean}={}) {
    act(() => root.render(<ToolConfirmationPanel scriptAuthorized={overrides.authorized ?? true}
      cancelling={overrides.cancelling} review={{
        sessionId:overrides.sessionId ?? 'session-a', runId:source.runId, decide, refresh:vi.fn(),
        items:[{ticket, expired:!!overrides.expired}],
      }}/>));
  }
  const button = (name:string) => Array.from(container.querySelectorAll('button')).find(b => b.textContent === name);
  beforeEach(() => {
    vi.stubGlobal('crypto', {subtle:{
      digest: async (algorithm:string, bytes:Uint8Array) => createHash(algorithm).update(bytes).digest(),
    }});
    decide.mockReset();
    vi.mocked(api).mockResolvedValue(source);
  });

  it('只有主动查看才获取源码，按 UTF-8 核验并仅显示纯文本，收起后不复用', async () => {
    panel();
    expect(api).not.toHaveBeenCalled();
    expect(button('同意本次调用')?.disabled).toBe(false);
    await act(async () => button('查看脚本')!.click());
    expect(api).toHaveBeenCalledWith('/agent-python/approvals/'+ticket.id+'?sessionId=session-a&runId=run-a',
      expect.objectContaining({cache:'no-store',redirect:'error'}));
    await vi.waitFor(() => expect(container.querySelector('pre')?.textContent).toBe(code));
    expect(container.querySelector('pre b')).toBeNull();
    act(() => button('收起脚本')!.click());
    expect(container.querySelector('pre')).toBeNull();
    await act(async () => button('查看脚本')!.click());
    expect(api).toHaveBeenCalledTimes(2);
  });

  it.each([
    ['摘要', {inputSha256:'f'.repeat(64)}], ['源码', {code:'other'}],
    ['运行', {runId:'run-b'}], ['审批单', {approvalId:'other'}],
  ])('%s 不匹配时不可看到源码或同意，仍可拒绝', async (_, change) => {
    vi.mocked(api).mockResolvedValue({...source,...change});
    panel();
    await act(async () => button('查看脚本')!.click());
    await vi.waitFor(() => expect(container.querySelector('[role=alert]')).not.toBeNull());
    expect(container.querySelector('pre')).toBeNull();
    expect(button('同意本次调用')?.disabled).toBe(true);
    act(() => button('拒绝')!.click());
    expect(decide).toHaveBeenCalledWith(ticket,'reject');
  });

  it('预览失败时不展示服务返回的错误正文或允许同意，重试核验成功后恢复', async () => {
    vi.mocked(api).mockRejectedValueOnce(new Error('secret-response'));
    panel();
    await act(async () => button('查看脚本')!.click());
    expect(container.textContent).not.toContain('secret-response');
    expect(button('同意本次调用')?.disabled).toBe(true);
    expect(button('拒绝')?.disabled).toBe(false);
    await act(async () => button('重新查看脚本')!.click());
    expect(container.querySelector('pre')?.textContent).toBe(code);
    expect(button('同意本次调用')?.disabled).toBe(false);
  });

  it('切换会话后忽略之前的请求，即使响应中的摘要一致', async () => {
    let resolve!: (value: unknown) => void;
    vi.mocked(api).mockReturnValueOnce(new Promise(done => {resolve = done;}));
    panel();
    await act(async () => button('查看脚本')!.click());
    expect(button('同意本次调用')?.disabled).toBe(true);
    expect(button('拒绝')?.disabled).toBe(false);
    panel({sessionId:'session-b'});
    await act(async () => resolve(source));
    expect(container.querySelector('pre')).toBeNull();
    expect(vi.mocked(api).mock.calls[0][1]?.signal?.aborted).toBe(true);
  });

  it.each([
    {sessionId:'session-b'}, {expired:true}, {cancelling:true}, {authorized:false},
  ])('审批作用域变化后清除源码并取消在途请求 %o', async changes => {
    panel();
    await act(async () => button('查看脚本')!.click());
    await vi.waitFor(() => expect(container.querySelector('pre')?.textContent).toBe(code));
    panel(changes);
    expect(container.querySelector('pre')).toBeNull();
    expect(vi.mocked(api).mock.calls[0][1]?.signal?.aborted).toBe(true);
  });
});
