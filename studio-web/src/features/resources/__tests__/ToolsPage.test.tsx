// @vitest-environment jsdom
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {ResourceBinding} from '@/features/agents/components/ResourceBinding';
import ToolsPage from '../tools/ToolsPage';
import {httpRequest} from '../tools/ToolHttp';
import {initial, readFile, sample} from '../tools/toolsApi';
import {portableTool} from '../tools/toolConfiguration';

const actor={userId:'alice',workspaceId:'personal',workspaceName:'测试空间',role:'member' as const,environment:'test',mockEnabled:false};
const config={...initial('http'),inputSchema:{type:'object',properties:{orderId:{type:'string'}},required:['orderId'],additionalProperties:false},name:'查询订单',functionName:'query_order',description:'订单状态',url:'https://orders.example.invalid/status'};
const draft={...config,id:'orders',revision:'1',status:'draft',configuration:config};
const request=vi.fn<typeof fetch>();
let root:Root;
let client:QueryClient;
beforeEach(()=>{
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  vi.stubGlobal('fetch',request);
  client=new QueryClient({defaultOptions:{queries:{retry:false,gcTime:Infinity}}});
  root=createRoot(document.body.appendChild(document.createElement('div')));
});
afterEach(async()=>{
  await act(async()=>root.unmount());
  client.clear();document.body.replaceChildren();
  request.mockReset();vi.unstubAllGlobals();
  history.replaceState(null,'','/');
});
async function visible(text:string) {
  await vi.waitFor(async()=>{
    await act(async()=>{await new Promise(r=>setTimeout(r,5));});
    expect(document.body.textContent).toContain(text);
  },{timeout:3000});
}
async function mount(url:string) {
  history.replaceState(null,'',url);
  await act(async()=>root.render(<QueryClientProvider client={client}>
    <ToolsPage actor={actor} onHref={vi.fn()}/>
  </QueryClientProvider>));
}
function button(label:string) {
  const target=Array.from(document.querySelectorAll('button')).find(el=>el.textContent===label || el.getAttribute('aria-label')===label);
  if(!target)throw Error('未找到按钮 '+label);
  return target;
}
async function click(label:string) {await act(async()=>button(label).click());}
async function select(label:string,option:string) {
  const trigger=document.querySelector<HTMLButtonElement>(`button[aria-haspopup="listbox"][aria-label="${label}"]`);
  if(!trigger)throw Error('未找到下拉框 '+label);
  await act(async()=>trigger.click());
  const popupId=trigger.getAttribute('aria-controls')!;
  const item=await vi.waitFor(()=>{
    const list=document.getElementById(popupId)?.querySelector(`[role="listbox"][aria-label="${label}选项"]`);
    const match=Array.from(list?.querySelectorAll<HTMLButtonElement>('[role="option"]')??[]).find(el=>el.textContent===option);
    if(!match)throw Error(`未找到${label}选项 ${option}`);
    return match;
  });
  await act(async()=>{item.focus();item.click();});
  // Radix closes the popover before returning focus. Opening the next one earlier can dismiss it.
  await vi.waitFor(()=>{
    expect(document.getElementById(popupId)).toBeNull();
    expect(document.activeElement).toBe(trigger);
  },{interval:5});
}
async function argumentsForTest(input:object) {
  const box=document.querySelector<HTMLTextAreaElement>('#tt-args')!;
  await act(()=>{
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value')!.set!.call(box,JSON.stringify(input));
    box.dispatchEvent(new Event('input',{bubbles:true}));
  });
}
const preview=()=>document.querySelector('.tt-http pre')?.textContent;
const listing={items:[draft],page:1,pageSize:12,total:1};
it('目录离线只显示重试，恢复后再显示创建引导',async()=>{
  request.mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(Response.json({...listing,items:[],total:0}));
  await mount('/tools');
  await visible('服务暂时不可用');
  expect(document.querySelector('.studio-directory-scroll .studio-query-error')).toBeTruthy();
  expect(document.body.textContent).not.toContain('创建第一个工具');
  await click('重新加载');
  await visible('创建第一个工具');
  expect(document.querySelector('.studio-query-error')).toBeNull();
});
it('工具卡片将类型和版本放在头部，创建时间靠左，删除紧挨编辑与调试',async()=>{
  const published={...draft,status:'published',publishedRevision:'3',publishedVersionId:'orders-v3',
    createdAt:'2026-12-10T12:00:00Z',updatedAt:'2026-12-12T12:00:00Z'};
  request.mockResolvedValueOnce(Response.json({...listing,items:[published]}))
    .mockResolvedValueOnce(Response.json(published));
  await mount('/tools');await visible('查询订单');
  const footer=document.querySelector('.tt-grid footer.directory-card-footer')!;
  expect(footer.firstElementChild?.getAttribute('datetime')).toBe(published.createdAt);
  const actions=footer.children[1];
  expect(actions.classList.contains('studio-card-quick-actions')).toBe(true);
  expect([...actions.querySelectorAll('button')]).toEqual([button('删除工具 查询订单')]);
  expect(document.querySelector('.tt-card-sub')?.textContent).toContain('HTTP');
  expect(document.querySelector('.tt-card-version')?.textContent).toBe('v3');
  expect(footer.textContent).not.toMatch(/HTTP|v3/);
  expect(actions.nextElementSibling).toBe(button('编辑与调试'));
  expect(footer.lastElementChild).toBe(button('编辑与调试'));
  await click('编辑与调试');
  await visible('请求配置');
  expect(request.mock.calls.map(([url,init])=>[String(url).split('?')[0],init?.method??'GET']))
    .toEqual([['/api/studio/tools','GET'],['/api/studio/tools/orders','GET']]);
});
it('卡片和列表均可删除，取消不写入，失败保留工具并用同一幂等键核对结果',async()=>{
  request.mockResolvedValueOnce(Response.json(listing))
    .mockResolvedValueOnce(Response.json({code:'TOOL_IN_USE'},{status:409}))
    .mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(Response.json({ok:true}))
    .mockResolvedValueOnce(Response.json({...listing,items:[],total:0}));
  await mount('/tools');await visible('查询订单');
  await click('删除工具 查询订单');await click('取消');
  expect(request).toHaveBeenCalledTimes(1);
  await click('列表视图');await click('删除工具 查询订单');await click('确认删除');
  await visible('仍有智能体、发布版本或会话引用此工具');
  expect(document.querySelector('tbody')?.textContent).toContain('查询订单');
  await click('取消');await click('删除工具 查询订单');await click('确认删除');
  await visible('服务暂时不可用');
  await click('确认删除');await visible('创建第一个工具');
  const keys=request.mock.calls.slice(1,4).map(([path,init])=>{
    expect(path).toBe('/api/studio/tools/orders');
    expect(init?.method).toBe('DELETE');
    expect(init?.body).toBeUndefined();
    const headers=new Headers(init?.headers);
    expect(headers.get('If-Match')).toBe('1');
    expect(headers.get('X-Studio-Request')).toBe('1');
    return headers.get('Idempotency-Key');
  });
  expect(keys[1]).toBeTruthy();
  expect(keys[1]).toEqual(keys[2]);
  expect(keys[0]).not.toEqual(keys[1]);
});

it('批量导入仅按配置逐一新建草稿，不覆盖同名工具或自动试运行、发布',async()=>{
  request.mockResolvedValueOnce(Response.json(listing))
    .mockResolvedValueOnce(Response.json(draft)).mockResolvedValueOnce(Response.json(draft))
    .mockResolvedValueOnce(Response.json(listing));
  await mount('/tools');await visible('查询订单');
  await click('批量导入 工具');
  const second={...initial('python'),name:'计算运费',functionName:'shipping',description:'计算费用'};
  const text=JSON.stringify({format:'agent-studio-tool-batch/1',items:[config,second]});
  const file=Object.assign(new File([text],'tool-batch.json'),{text:async()=>text});
  const input=document.querySelector<HTMLInputElement>('input[aria-label="选择 工具 文件"]')!;
  await act(()=>{
    Object.defineProperty(input,'files',{configurable:true,value:[file]});
    input.dispatchEvent(new Event('change',{bubbles:true}));
  });
  await visible('计算运费');
  expect(request).toHaveBeenCalledTimes(1);
  await click('确认导入');await visible('已导入 2 份草稿');
  const writes=request.mock.calls.filter(([,init])=>init?.method);
  expect(writes.map(([path,init])=>[path,init?.method,JSON.parse(String(init?.body))]))
    .toEqual([['/api/studio/tools','POST',config],['/api/studio/tools','POST',second]]);
});

it('导出按选中项读取详情，只保留可迁移配置',async()=>{
  request.mockResolvedValueOnce(Response.json(listing))
    .mockResolvedValueOnce(Response.json({...draft,ownerId:'private',receipt:{result:'private'}}));
  const clientApi=await import('@/shared/api/client');
  const download=vi.spyOn(clientApi,'downloadJson').mockImplementation(()=>{});
  try {
    await mount('/tools');await visible('查询订单');
    await click('批量导出 工具');
    await act(()=>document.querySelector<HTMLInputElement>('[role=dialog] input[type=checkbox]')!.click());
    await click('确认导出');
    expect(request.mock.calls[1][0]).toBe('/api/studio/tools/orders');
    expect(download).toHaveBeenCalledWith('tool-batch.json',{format:'agent-studio-tool-batch/1',items:[config]});
  } finally {download.mockRestore();}
});

it('工具迁移拒绝身份、测试数据、嵌入凭据和不符合契约的配置',()=>{
  const source={...initial('node'),name:'示例',functionName:'hello',description:'问好'};
  for(const unsafe of [draft,{...config,files:[]},{...config,headers:{}},{...config,url:config.url+'?token=value'},
    {...config,inputSchema:{type:'object',properties:{apiKey:{type:'string'}}}},
    {...config,contentType:'application/json'},{...source,source:'const token = "placeholder";'},
    {...source,source:'a'.repeat(16385)}, {...source,kind:'constructor'}]) {
    expect(()=>portableTool(unsafe)).toThrow();
  }
});

const multipart={...config,method:'POST',contentType:'multipart/form-data'};
function sampleFile(name:string,data=new Uint8Array([97,98,99])) {
  return Object.assign(new File([data],name),{arrayBuffer:vi.fn(async()=>data.buffer)});
}
async function fileField(value:string) {
  const input=document.querySelector<HTMLInputElement>('#tt-file-field')!;
  await act(()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(input,value);
    input.dispatchEvent(new Event('input',{bubbles:true}));
  });
}
async function attach(...files:File[]) {
  const input=document.querySelector<HTMLInputElement>('[aria-label="选择试运行文件"]')!;
  await act(()=>{
    Object.defineProperty(input,'files',{configurable:true,value:files});
    input.dispatchEvent(new Event('change',{bubbles:true}));
  });
}

it('multipart 仅在确认后发送文件，草稿和参数不带文件，重查不重新读文件',async()=>{
  const configured={...multipart,fileField:'file'};
  request.mockResolvedValueOnce(Response.json({...draft,configuration:multipart}))
    .mockResolvedValueOnce(Response.json({...draft,configuration:configured,revision:'2'}))
    .mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(Response.json({result:{status:201},durationMs:2}));
  await mount('/tools?resource=orders');await visible('文件字段名');
  expect(document.querySelector('input[type=file]')).toBeNull();
  await fileField('file');
  await click('保存并运行');await visible('请选择要上传的文件');
  const first=sampleFile('表格.csv'),second=sampleFile('空文件.txt',new Uint8Array());
  await attach(first,second);
  expect(preview()).toContain('file = 表格.csv');
  await click('保存并运行');
  const dialog=document.querySelector('[role=dialog]')!;
  expect(dialog.textContent).toContain('2 个文件');
  expect(dialog.textContent).toContain(config.url);
  expect(dialog.textContent).toContain('表格.csv');
  await click('取消');
  expect(first.arrayBuffer).not.toHaveBeenCalled();
  expect(request).toHaveBeenCalledTimes(1);
  await click('保存并运行');await click('确认运行');await visible('核对结果');
  expect(button('移除文件 表格.csv').disabled).toBe(true);
  await click('核对结果');await visible('运行成功');
  expect(first.arrayBuffer).toHaveBeenCalledTimes(1);
  expect(second.arrayBuffer).toHaveBeenCalledTimes(1);
  const bodies=request.mock.calls.slice(1).map(([,init])=>JSON.parse(String(init?.body)));
  expect(bodies[0]).toEqual(configured);
  expect(bodies[1]).toEqual({expectedRevision:'2',arguments:{orderId:'A1001'},files:[
    {name:'表格.csv',contentBase64:'YWJj'},{name:'空文件.txt',contentBase64:''},
  ]});
  expect(bodies[2]).toEqual(bodies[1]);
  const keys=request.mock.calls.slice(2).map(([,init])=>new Headers(init?.headers).get('Idempotency-Key'));
  expect(keys[0]).toBeTruthy();expect(keys).toEqual([keys[0],keys[0]]);
  await click('移除文件 表格.csv');
  expect(preview()).not.toContain('表格.csv');
});
it('文件字段不允许重名或混入测试参数，切换请求格式清除已选择文件和字段',async()=>{
  const configured={...multipart,fileField:'upload'};
  const jsonPost={...config,method:'POST',contentType:'application/json'};
  request.mockResolvedValueOnce(Response.json({...draft,configuration:configured}))
    .mockResolvedValueOnce(Response.json({...draft,configuration:jsonPost,revision:'2'}))
    .mockResolvedValueOnce(Response.json({result:{status:200},durationMs:5}));
  await mount('/tools?resource=orders');await visible('文件字段名');
  await fileField('orderId');await click('保存草稿');await visible('不能与入参定义中的字段重名');
  await fileField('bad.field');await click('保存草稿');await visible('最多 64 个字符');
  await fileField('file');await attach(sampleFile('a.txt'));
  expect(httpRequest({...config,method:'POST',contentType:'multipart/form-data',fileField:'file'},
    {orderId:1,file:'a.txt'},[]).error).toContain('测试入参中不要填写文件字段');
  expect(document.querySelector('#tt-args')).toBeNull();
  expect(request).toHaveBeenCalledTimes(1);
  await select('请求体格式','application/json');
  expect(document.querySelector('#tt-file-field')).toBeNull();
  expect(document.querySelector('input[type=file]')).toBeNull();
  await click('保存并运行');await visible('运行成功');
  expect(JSON.parse(String(request.mock.calls[1][1]?.body))).toEqual(jsonPost);
  expect(JSON.parse(String(request.mock.calls[2][1]?.body))).not.toHaveProperty('files');
  await select('请求体格式','multipart/form-data');
  expect(document.querySelector<HTMLInputElement>('#tt-file-field')?.value).toBe('');
  await fileField('file');
  expect(preview()).not.toContain('a.txt');
});
it('遵循聊天附件的文件名、数量、大小和文本编码规则，拒绝时不发送',async()=>{
  request.mockResolvedValueOnce(Response.json({...draft,configuration:{...multipart,fileField:'file'}}));
  await mount('/tools?resource=orders');await visible('文件字段名');
  await attach(sampleFile('A.csv'),sampleFile('a.csv'));await visible('文件名重复');
  await attach(...Array.from({length:9},(_,i)=>sampleFile(i+'.txt')));await visible('最多选择 8 个文件');
  await attach(sampleFile('huge.zip',new Uint8Array(1048577)));await visible('单个文件不能超过');
  await attach(sampleFile('a.zip',new Uint8Array(1048576)),sampleFile('b.zip',new Uint8Array(1048576)),sampleFile('c.txt'));
  await visible('文件总大小不能超过');
  await attach(sampleFile('text.txt',new Uint8Array([255])));
  await click('运行');await click('确认运行');await visible('请将文本文件保存为 UTF-8');
  expect(request).toHaveBeenCalledTimes(1);
});

it('旧版 POST 默认 JSON，切换到表单重复字段并保存，切回 GET 删除请求体格式',async()=>{
  const post={...config,method:'POST'};
  const form={...post,contentType:'application/x-www-form-urlencoded'};
  request.mockResolvedValueOnce(Response.json({...draft,configuration:post}))
    .mockResolvedValueOnce(Response.json({...draft,configuration:form,revision:'2'}))
    .mockResolvedValueOnce(Response.json({result:{status:204},durationMs:12}))
    .mockResolvedValueOnce(Response.json({...draft,configuration:config,revision:'3'}));
  await mount('/tools?resource=orders');await visible('请求配置');
  expect(button('请求体格式').textContent).toBe('application/json');
  expect(preview()).toContain('"orderId": "A1001"');
  await argumentsForTest({tag:['a b','b&c'],amount:0,enabled:false});
  await select('请求体格式','multipart/form-data');
  expect(preview()).toContain('multipart/form-data');
  expect(preview()?.match(/tag/g)).toHaveLength(2);
  await select('请求体格式','application/x-www-form-urlencoded');
  expect(preview()).toContain('tag=a+b&tag=b%26c&amount=0&enabled=false');
  await click('保存并运行');await visible('运行成功');
  expect(JSON.parse(String(request.mock.calls[1][1]?.body))).toEqual(form);
  expect(JSON.parse(String(request.mock.calls[2][1]?.body)).arguments.tag).toEqual(['a b','b&c']);
  expect(document.body.textContent).toContain('"status": 204');
  await select('HTTP 方法','GET');
  expect(document.querySelector('[aria-label="请求体格式"]')).toBeNull();
  await click('保存草稿');await visible('草稿已保存');
  expect(JSON.parse(String(request.mock.calls[3][1]?.body))).toEqual(config);
});
it.each(['PUT','DELETE'])('%s 先提示真实修改风险，取消不保存，确认后只执行一次，按原请求号核对',async method=>{
  const seed={...config,method:'POST',contentType:'multipart/form-data'};
  const selected={...config,method};
  request.mockResolvedValueOnce(Response.json({...draft,configuration:seed}))
    .mockResolvedValueOnce(Response.json({...draft,revision:'2',configuration:selected}))
    .mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(Response.json({result:{status:204},durationMs:1}));
  await mount('/tools?resource=orders');await visible('请求配置');
  await select('HTTP 方法',method);
  expect(document.querySelector('[aria-label="请求体格式"]')).toBeNull();
  expect(preview()).toContain(method==='DELETE'?'?orderId=A1001':'"orderId": "A1001"');
  await click('保存并运行');
  const dialog=document.querySelector('[role=dialog]')!;
  expect(dialog.textContent).toContain(method==='DELETE'?'删除':'修改');
  expect(dialog.textContent).toContain(config.url);
  await click('取消');
  expect(request).toHaveBeenCalledTimes(1);
  await click('保存并运行');
  const confirm=button('确认运行');
  await act(async()=>{confirm.click();confirm.click();});
  await visible('核对结果');
  expect(JSON.parse(String(request.mock.calls[1][1]?.body))).toEqual(selected);
  expect(request).toHaveBeenCalledTimes(3);
  await click('核对结果');await visible('运行成功');
  expect(document.querySelector('[role=dialog]')).toBeNull();
  const keys=request.mock.calls.slice(2).map(([,init])=>new Headers(init?.headers).get('Idempotency-Key'));
  expect(keys[0]).toBeTruthy();expect(keys).toEqual([keys[0],keys[0]]);
});
it('查询参数和表单拒绝不支持的类型，POST JSON 允许嵌套对象',()=>{
  for(const method of ['GET','DELETE'] as const) {
    expect(httpRequest({...config,method},{orderId:null},[]).error).toContain('查询参数仅支持');
    expect(httpRequest({...config,method},{orderId:['x']},[]).error).toContain('查询参数仅支持');
  }
  for(const contentType of ['multipart/form-data','application/x-www-form-urlencoded'] as const)
    expect(httpRequest({...config,method:'POST',contentType},{orderId:[null]},[]).error).toContain('表单字段仅支持');
  expect(httpRequest({...config,method:'POST'},{orderId:{sub:'id'}},[]).preview).toContain('"sub": "id"');
  expect(request).not.toHaveBeenCalled();
});
async function setInput(selector:string,value:string) {
  const input=document.querySelector<HTMLInputElement>(selector)!;
  await act(()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(input,value);
    input.dispatchEvent(new Event('input',{bubbles:true}));
  });
}
it('按实际请求方式显示路径参数、查询、表单和 JSON 请求体',async()=>{
  request.mockResolvedValueOnce(Response.json({...draft,configuration:{...config,url:config.url+'/{team}'}}));
  await mount('/tools?resource=orders');await visible('路径参数');
  expect(document.querySelector('#tt-args')).toBeNull();
  await setInput('[aria-label="路径参数 team"]','A B');
  await setInput('[aria-label="Query 参数 orderId"]','abc?');
  expect(preview()).toContain('/A%20B?orderId=abc%3F');
  await select('HTTP 方法','POST');
  expect(document.querySelector<HTMLTextAreaElement>('#tt-args')!.value).not.toContain('team');
  await select('请求体格式','multipart/form-data');
  expect(document.querySelector('#tt-args')).toBeNull();
  await setInput('[aria-label="表单字段 orderId"]','hello');
  expect(preview()).toContain('orderId = "hello"');
  expect(preview()).not.toContain('team =');
  await select('请求体格式','application/x-www-form-urlencoded');
  expect(preview()).toContain('orderId=hello');
  await select('HTTP 方法','PUT');
  expect(document.querySelector<HTMLTextAreaElement>('#tt-args')!.value).toContain('hello');
});
it('HTTP 可用表格定义必填字段，编辑、改名、删除与试运行同步',async()=>{
  request.mockResolvedValueOnce(Response.json({...draft,configuration:{...config,inputSchema:initial('http').inputSchema}}));
  await mount('/tools?resource=orders');await visible('请求配置');
  await click('入参定义');await click('新增字段');
  await setInput('[placeholder="例如 orderId"]','city');
  await click('确定');await visible('city');
  await setInput('[aria-label="Query 参数 city"]','abc');
  expect(preview()).toBeUndefined();
  await click('编辑参数 city');await setInput('[placeholder="例如 orderId"]','area');await click('确定');
  expect(document.querySelector<HTMLInputElement>('[aria-label="Query 参数 area"]')!.value).toBe('abc');
  await click('删除参数 area');await click('请求配置');
  expect(preview()).not.toContain('area');
});

it('目录只提供 HTTP 和三种代码工具，允许直接创建 HTTP 草稿',async()=>{
  request.mockResolvedValueOnce(Response.json({items:[],page:1,pageSize:12,total:0}));
  await mount('/tools');await visible('创建第一个工具');
  expect(Array.from(document.querySelectorAll('.tt-kinds strong'),el=>el.textContent)).toEqual(['HTTP','Java','Python','Node.js']);
  await act(async()=>document.querySelector<HTMLButtonElement>('.tt-kinds button')!.click());
  await visible('请求地址');
  await click('保存并运行');await visible('请填写工具名称');
  expect(request).toHaveBeenCalledTimes(1);
});
it('按固定修订试运行并发布，发布后刷新成员绑定目录',async()=>{
  request.mockResolvedValueOnce(Response.json(draft))
    .mockResolvedValueOnce(Response.json({result:{status:'已发货'},durationMs:12}))
    .mockResolvedValueOnce(Response.json({...draft,status:'published',publishedRevision:'1',revision:'2',publishedVersionId:'version-1'}));
  client.setQueryData(['agent-resources'],[]);
  await mount('/tools?resource=orders');await visible('请求配置');
  await click('运行');await visible('已发货');
  const [path,requestInit]=request.mock.calls[1];
  expect(path).toBe('/api/studio/tools/orders/test');
  expect(JSON.parse(String(requestInit!.body))).toEqual({expectedRevision:'1',arguments:{orderId:'A1001'}});
  await click('发布');await click('确认发布');await visible('版本已发布');
  expect(request.mock.calls[2][0]).toBe('/api/studio/tools/orders/publish');
  expect(client.getQueryState(['agent-resources'])?.isInvalidated).toBe(true);
  expect(button('发布').disabled).toBe(true);
});
it('未知结果只能用同一请求号核对，确定的失败允许修正配置',async()=>{
  request.mockResolvedValueOnce(Response.json(draft))
    .mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(Response.json({code:'TOOL_HTTP_FAILED'},{status:502}));
  await mount('/tools?resource=orders');await visible('请求配置');
  await click('运行');await visible('核对结果');
  expect(button('运行').disabled).toBe(true);
  await click('核对结果');await visible('接口请求失败');
  const keys=request.mock.calls.slice(1).map(([,init])=>new Headers(init?.headers).get('Idempotency-Key'));
  expect(keys[0]).toBeTruthy();expect(keys[0]).toBe(keys[1]);
  expect(button('运行').disabled).toBe(false);
});
it('本地文件仅在浏览器中读取，保留 UTF-8 源码，拒绝超长和不支持的文件',async()=>{
  const text='def main(input):\n    return {"姓名": input["name"]}';
  const file={name:'greeting.py',size:text.length,arrayBuffer:async()=>new TextEncoder().encode(text).buffer} as File;
  expect(await readFile(file)).toMatchObject({kind:'python',source:text,functionName:'greeting'});
  await expect(readFile({...file,name:'bad.zip'})).rejects.toThrow(/请选择/);
  await expect(readFile({...file,size:16385})).rejects.toThrow(/16 KiB/);
  expect(JSON.parse(sample(initial('java').inputSchema))).toEqual({name:'小明'});
  expect(request).not.toHaveBeenCalled();
});
it('成员可同时选择多个已发布工具，保存版本 ID 并隔离 MCP',async()=>{
  const onChange=vi.fn();
  request.mockResolvedValueOnce(Response.json({items:[
    {id:'one',versionId:'one-v1',name:'订单查询',type:'tool',currentRevision:1},
    {id:'two',versionId:'two-v3',name:'商品详情',type:'tool',currentRevision:3},
    {id:'three',versionId:'three-v1',name:'外部服务',type:'mcp',currentRevision:1},
  ]}));
  await act(async()=>root.render(<QueryClientProvider client={client}>
    <ResourceBinding editor type="tool" selected={['one-v1']} onChange={onChange}/>
  </QueryClientProvider>));
  await visible('商品详情');
  expect(document.body.textContent).not.toContain('外部服务');
  const boxes=document.querySelectorAll<HTMLInputElement>('input[type=checkbox]');
  expect(boxes[0].checked).toBe(true);
  await act(async()=>boxes[1].click());
  expect(onChange).toHaveBeenCalledWith(['one-v1','two-v3']);
});

it('运行环境默认对应当前工具，跨语言查看、筛选和关闭不修改草稿',async()=>{
  request.mockResolvedValueOnce(Response.json(draft));
  await mount('/tools?resource=orders');
  await visible('请求配置');
  const trigger=button('运行环境');
  expect(trigger.closest('.tt-info')?.querySelector('h3')?.textContent).toBe('工具配置');
  const dialog=()=>document.querySelector<HTMLElement>('[role=dialog]')!;
  await click('运行环境');
  expect(dialog().textContent).toContain('HTTP 请求');
  expect(dialog().textContent).toContain('不跟随重定向');
  expect(dialog().textContent).toContain('DELETE');
  expect(dialog().textContent).toContain('PUT');
  expect(dialog().textContent).toContain('multipart/form-data');
  expect(dialog().textContent).not.toContain('只读接口');
  await click('Python');
  expect(dialog().textContent).toContain('Python 3.12');
  expect(dialog().textContent).toContain('pandas');
  expect(dialog().textContent).toContain('间接依赖');
  const filter=dialog().querySelector<HTMLInputElement>('input[type=search]')!;
  const search=async(value:string)=>act(()=>{
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value')!.set!.call(filter,value);
    filter.dispatchEvent(new Event('input',{bubbles:true}));
  });
  await search('CV2');
  expect(dialog().textContent).toContain('opencv-python-headless');
  expect(dialog().textContent).not.toContain('pandas');
  await search('不存在的库');
  await visible('没有匹配的依赖库');
  await click('清除搜索');
  expect(dialog().textContent).toContain('pandas');
  await click('Java');
  expect(dialog().textContent).toContain('OpenJDK 21');
  expect(dialog().textContent).toContain('jackson-databind');
  await click('Node.js');
  expect(dialog().textContent).toContain('Node.js 22');
  expect(dialog().textContent).toContain('exceljs');
  expect(dialog().textContent).not.toContain('jackson-databind');
  await click('关闭运行环境');
  expect(dialog()).toBeNull();
  expect((document.querySelector('[aria-label="请求地址"]') as HTMLInputElement).value).toBe(config.url);
  await click('运行环境');
  expect(dialog().textContent).toContain('HTTP 请求');
  expect(button('HTTP').getAttribute('aria-pressed')).toBe('true');
  expect(request).toHaveBeenCalledTimes(1);
});

it('打开代码工具时默认显示对应环境，复制导入语句不写入编辑器',async()=>{
  const writeText=vi.fn().mockResolvedValue(undefined);
  const original=Object.getOwnPropertyDescriptor(navigator,'clipboard');
  Object.defineProperty(navigator,'clipboard',{configurable:true,value:{writeText}});
  try {
    await mount('/tools?resource=new&create=python');
    await click('运行环境');
    expect(button('Python').getAttribute('aria-pressed')).toBe('true');
    expect(document.querySelector('[role=dialog]')?.textContent).toContain('import pandas as pd');
    await click('pandas · 复制导入语句');
    expect(writeText).toHaveBeenCalledWith('import pandas as pd');
    await click('关闭运行环境');
    expect(document.body.textContent).not.toContain('未保存');
    expect(request).not.toHaveBeenCalled();
  } finally {
    if(original)Object.defineProperty(navigator,'clipboard',original);
    else Reflect.deleteProperty(navigator,'clipboard');
  }
});
