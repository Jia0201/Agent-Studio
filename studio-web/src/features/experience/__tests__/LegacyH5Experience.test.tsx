// @vitest-environment jsdom
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {LegacyH5Experience} from '../LegacyH5Experience';
import {homeListKey} from '../api/mobileHomeQueries';
import {api} from '@/shared/api/client';

vi.mock('@/shared/api/client', () => ({api: vi.fn(), errorText: String}));

const origin = 'http://127.0.0.1:5181';
const home = {id:'home', versionId:'v1', publishedVersionId:'v1', document:{name:'测试首页', applicationId:null}};
let root: Root, client: QueryClient, host: HTMLDivElement;
const frame = () => host.querySelector('iframe');
const openButton = () => host.querySelector<HTMLButtonElement>('.h5-toolbar .btn')!;
const gallery = (ids:string[]) => client.setQueryData(['studio-gallery'], {items:ids.map(id => ({id,name:id})), nextCursor:null});
const mount = async () => {
  await act(async () => root.render(<QueryClientProvider client={client}><LegacyH5Experience/></QueryClientProvider>));
};

beforeEach(() => {
  vi.stubEnv('VITE_STUDIO_H5_URL', origin + '/');
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  history.replaceState(null, '', '/experience?home=home');
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions:{queries:{retry:false,staleTime:Infinity}}});
  client.setQueryData(homeListKey(), {items:[home]});
  vi.mocked(api).mockReset();
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

describe('已发布首页的独立 H5 预览', () => {
  it('只在本次预览选中唯一的已发布智能体，校验来源并避免重复签票', async () => {
    gallery(['only']);
    await mount();
    const url = new URL(frame()!.src);
    expect(url.origin).toBe(origin);
    expect(url.searchParams.get('application')).toBe('only');
    expect(location.search).toBe('?home=home');
    expect(openButton().disabled).toBe(false);
    const child = frame()!.contentWindow!;
    const post = vi.spyOn(child, 'postMessage').mockImplementation(() => {});
    const data = {type:'agent-studio.h5.ready', protocolVersion:1, nonce:'0123456789abcdef'};
    const ready = (source:Window, from:string) => window.dispatchEvent(new MessageEvent('message',{source,origin:from,data}));
    vi.mocked(api).mockResolvedValue({ticket:'test-only'});
    await act(async () => { ready(child,'https://other.invalid'); ready(window,origin); });
    expect(api).not.toHaveBeenCalled();
    await act(async () => { ready(child,origin); ready(child,origin); });
    expect(api).toHaveBeenCalledTimes(1);
    const [path, init] = vi.mocked(api).mock.calls[0];
    expect(path).toBe('/mobile/bootstrap-tickets');
    expect(JSON.parse(String(init?.body))).toEqual({homeId:'home',applicationId:'only',audienceOrigin:origin,nonce:data.nonce});
    expect(post).toHaveBeenCalledWith(expect.objectContaining({ticket:'test-only'}),origin);
    expect(frame()!.src).not.toContain('test-only');
  });

  it.each([
    [[], '暂无已发布智能体'],
    [['one','two'], '请选择预览智能体'],
  ] as const)('未选择时不加载空目标，也不申请票据 (%j)', async (ids, hint) => {
    gallery([...ids]);
    await mount();
    expect(frame()).toBeNull();
    expect(host.textContent).toContain(hint);
    expect(openButton().disabled).toBe(true);
    expect(api).not.toHaveBeenCalled();
  });

  it('已指定的智能体失效后不自动换成另一个', async () => {
    history.replaceState(null, '', '/experience?home=home&application=removed');
    gallery(['other']);
    await mount();
    expect(frame()).toBeNull();
    expect(host.textContent).toContain('所选智能体不可用');
  });

  it('地址与固定绑定冲突时需要明确选择使用首页绑定', async () => {
    history.replaceState(null, '', '/experience?home=home&application=other');
    gallery(['fixed','other']);
    client.setQueryData(homeListKey(), {items:[{...home, document:{name:'发布版',applicationId:'fixed'}}]});
    await mount();
    expect(frame()).toBeNull();
    expect(host.textContent).toContain('智能体与首页不匹配');
    expect(api).not.toHaveBeenCalled();
    await act(async () => host.querySelector<HTMLButtonElement>('.h5-connection button')!.click());
    expect(new URL(frame()!.src).searchParams.get('application')).toBe('fixed');
    expect(location.search).toBe('?home=home');
  });

  it('缺少服务地址时不将预览发往猜测的服务', async () => {
    vi.stubEnv('VITE_STUDIO_H5_URL', '');
    gallery(['only']);
    await mount();
    expect(frame()).toBeNull();
    expect(host.textContent).toContain('H5 服务尚未配置');
    expect(openButton().disabled).toBe(true);
    expect(api).not.toHaveBeenCalled();
  });

  it('已发布首页与草稿不一致时只用已发布版本的绑定', async () => {
    gallery(['draft','fixed']);
    client.setQueryData(homeListKey(), {items:[{...home, versionId:'v2', document:{name:'草稿', applicationId:'draft'}}]});
    vi.mocked(api).mockResolvedValue({homeId:'home', versionId:'v1', document:{name:'正式版',applicationId:'fixed'}});
    await mount();
    await vi.waitFor(async () => {
      await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
      expect(frame()).not.toBeNull();
    });
    expect(api).toHaveBeenCalledWith('/studio/mobile-homes/home/published',expect.objectContaining({signal:expect.anything()}));
    expect(new URL(frame()!.src).searchParams.get('application')).toBe('fixed');
    expect(host.querySelector<HTMLButtonElement>('[aria-label="预览智能体"]')!.disabled).toBe(true);
    expect(host.querySelector('.h5-caption')?.textContent).toContain('正式版');
  });
});
