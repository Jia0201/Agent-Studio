// @vitest-environment jsdom
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {commitStudioLocation} from '@/router';
import {textFile} from '@/features/resources/lib/skillFiles';
import {EvalCenterWorkspace} from '../EvalCenterWorkspace';

const id = '10000000-0000-4000-8000-000000000010';
const digest = 'a'.repeat(64);
const href = '/evaluations?mode=skills&skillId=' + id + '&skillVersion=3&skillDigest=' + digest;
const versionPath = '/api/skill-workspaces/' + id + '/versions/3';
const markdown = '# 检查金额\n拒绝负值。';
const release = {
  id, name:'金额检查', description:'检查订单金额', version:'3', readOnly:true,
  contentDigest:digest, files:[textFile('references/SKILL.md', '其他文件'), textFile('SKILL.md',markdown)],
};
let host: HTMLDivElement, root: Root, client: QueryClient;
let read: (signal: AbortSignal) => Promise<Response>;
const requests: string[] = [];
const writes: Array<{url:string; body:any}> = [];

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({defaultOptions:{queries:{retry:false,gcTime:0}}});
  client.setQueryData(['actor'],{userId:'user',workspaceId:'space'});
  requests.length = writes.length = 0;
  read = async () => Response.json(release);
  vi.stubGlobal('fetch',vi.fn(async (input:RequestInfo | URL, init:RequestInit = {}) => {
    const url = String(input);
    requests.push(url);
    if (init.method && init.method !== 'GET') {
      const body = JSON.parse(String(init.body));
      writes.push({url,body});
      return Response.json({...body,id:'suite',revision:1});
    }
    if (url === versionPath) return read(init.signal!);
    if (url === '/api/eval/v1/skills/suites') {
      const saved = writes.find(write=>write.url===url);
      return Response.json({items:saved ? [{...saved.body,id:'suite',revision:1}] : []});
    }
    if (url.startsWith('/api/skill-workspaces?')) return Response.json({items:[
      {id,name:'修改中的金额规则',publishedRevision:'3',status:'modified'},
      {id:'10000000-0000-4000-8000-000000000020',name:'只有草稿',publishedRevision:'0',status:'draft'},
    ],total:2});
    if (url === '/api/skill-workspaces/' + id) return Response.json({...release,name:'未发布的新草稿'});
    return Response.json({items:[]});
  }));
});
afterEach(async () => {
  await act(async () => root.unmount());
  host.remove();
  client.clear();
  window.history.replaceState(null,'','/');
  vi.unstubAllGlobals();
});

async function flush(work?:()=>void) {
  await act(async () => { work?.(); await new Promise(resolve => setTimeout(resolve, 10)); });
}
async function mount(url=href) {
  window.history.replaceState(null,'',url);
  await flush(() => root.render(<QueryClientProvider client={client}>
    <EvalCenterWorkspace onHref={vi.fn()}/>
  </QueryClientProvider>));
  await flush();
}
function button(label:string) {
  const button = [...document.querySelectorAll('button')].find(el=>el.textContent?.trim()===label);
  if (!button) throw new Error('按钮未显示 ' + label);
  return button;
}
async function fill(label:string,value:string) {
  const field = document.querySelector<HTMLTextAreaElement>('textarea[aria-label="' + label + '"]')!;
  await flush(() => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(field,value);
    field.dispatchEvent(new Event('input',{bubbles:true}));
  });
}

it('固定发布版本，导入并填写功能用例期间不保存也不执行',async () => {
  await mount();
  expect(requests).toContain(versionPath);
  expect(requests).not.toContain('/api/skill-workspaces/' + id);
  const dialog = document.querySelector('.evalc-skill-editor')!;
  expect(dialog.textContent).toContain('金额检查 · v3');
  expect(dialog.textContent).toContain('脚本评测');
  expect(document.querySelector('[role=dialog]')).toBeNull();
  expect(dialog.querySelector<HTMLTextAreaElement>('#sk-md')?.value).toBe(markdown);
  expect(dialog.querySelector<HTMLTextAreaElement>('#sk-md')?.readOnly).toBe(true);
  expect(writes).toHaveLength(0);
  await fill('功能用例 1 输入','订单金额为 -1');
  await fill('功能用例 1 预期结果','拒绝\n金额,负值');
  expect(writes).toHaveLength(0);
  await flush(() => button('保存 Skills 评测集').click());
  expect(writes).toHaveLength(1);
  expect(writes[0].body.skill).not.toHaveProperty('skill_type');
  expect(writes[0].body.skill).not.toHaveProperty('entrypoint');
  expect(writes[0]).toMatchObject({url:'/api/eval/v1/skills/suites',body:{
    skill:{skill_id:id,name:release.name,skill_markdown:markdown,published_version:'3',content_digest:digest},
    benchmark_cases:[{prompt:'订单金额为 -1',expected_assertions:['拒绝','金额,负值']}],
  }});
  await flush();
  expect(host.textContent).toContain('当前评测集有 1 个功能用例');
  expect(writes).toHaveLength(1);
  await flush(()=>button('运行离线评测').click());
  expect(writes[1]).toMatchObject({url:'/api/eval/v1/skills/runs',body:{suite_id:'suite',run_benchmark:true}});
});

it.each([
  href.replace('skillVersion=3','skillVersion=0'),href.replace(id,'../bad'),
  href.replace(digest,'broken'),href + '&skillVersion=4',href.split('&skillVersion=')[0],
  href + '&skillDigest=' + digest,href.replace(digest,''),
])('拒绝无效版本入口 %s',async url => {
  await mount(url);
  expect(requests.filter(p=>p.includes('/versions/'))).toHaveLength(0);
  expect(document.querySelector('.evalc-skill-editor')).toBeNull();
  expect(host.textContent).toContain('Skill 来源参数无效');
  expect(writes).toHaveLength(0);
});

it.each([{id:'different'},{version:'4'},{contentDigest:'f'.repeat(64)},{readOnly:false},{files:[]}])(
  '返回快照不一致或无正文时停止导入，不回退当前草稿 %j',async changed => {
    read = async () => Response.json({...release,...changed});
    await mount();
    expect(host.textContent).toContain('无法导入');
    expect(document.querySelector('.evalc-skill-editor')).toBeNull();
    expect(requests).not.toContain('/api/skill-workspaces/' + id);
    expect(writes).toHaveLength(0);
  }
);

it('已修改的 Skill 可仅凭固定版本号导入，空白功能用例不会被静默丢弃',async () => {
  await mount(href.split('&skillDigest=')[0]);
  expect(document.querySelector('.evalc-skill-editor')?.textContent).toContain('金额检查 · v3');
  await flush(() => button('保存 Skills 评测集').click());
  expect(document.querySelector('.evalc-skill-editor [role="alert"]')?.textContent).toContain('输入和预期结果');
  expect(writes).toHaveLength(0);
});

it('评测中心手动导入只列已发布版本，不会导入在改草稿',async () => {
  await mount('/evaluations?mode=skills');
  expect(requests.some(p=>p.includes('pageSize=12'))).toBe(true);
  await flush(() => host.querySelector<HTMLButtonElement>('[aria-label="从平台 Skills 导入评测"]')!.click());
  const options = [...document.querySelectorAll<HTMLButtonElement>('[role="option"]')];
  expect(options.some(o=>o.textContent?.includes('只有草稿'))).toBe(false);
  await flush(() => options.find(o=>o.textContent?.includes('v3'))!.click());
  await flush();
  expect(requests).toContain(versionPath);
  expect(requests).not.toContain('/api/skill-workspaces/' + id);
  expect(document.querySelector('.evalc-skill-editor')?.textContent).toContain('金额检查 · v3');
  expect(writes).toHaveLength(0);
});

it('发布版本已撤销时不显示返回的服务端原文或读取当前草稿',async () => {
  read = async () => Response.json({message:'内部响应原文'}, {status:403});
  await mount();
  expect(host.textContent).toContain('无法导入');
  expect(host.textContent).not.toContain('内部响应原文');
  expect(requests).not.toContain('/api/skill-workspaces/' + id);
  expect(writes).toHaveLength(0);
});

it('同页导航丢弃过期响应，重新进入时可导入，取消后切换标签不会重复导入',async () => {
  let resolve!: (res:Response)=>void;
  let signal!: AbortSignal;
  read = s => new Promise(r=>{signal=s;resolve=r;});
  await mount('/evaluations');
  await flush(()=>commitStudioLocation(href));
  expect(requests).toContain(versionPath);
  await flush(()=>commitStudioLocation('/evaluations?mode=skills'));
  expect(signal.aborted).toBe(true);
  await flush(()=>resolve(Response.json(release)));
  expect(document.querySelector('.evalc-skill-editor')).toBeNull();
  read = async () => Response.json(release);
  await flush(()=>commitStudioLocation(href));
  await flush();
  await flush(()=>button('取消').click());
  await flush(()=>button('智能体评测').click());
  await flush(()=>button('Skill 评测').click());
  expect(requests.filter(p=>p===versionPath)).toHaveLength(2);
  expect(document.querySelector('.evalc-skill-editor')).toBeNull();
  expect(writes).toHaveLength(0);
});
