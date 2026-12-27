// @vitest-environment jsdom
import {act,useState} from 'react';
import {createRoot,type Root} from 'react-dom/client';
import {afterEach,beforeEach,expect,it,vi} from 'vitest';
import {pathFields,ToolParams} from '../tools/ToolParams';
import {initial,type Config} from '../tools/toolsApi';

let root:Root;
const define=vi.fn();
let argumentsJson:string;
beforeEach(()=>{
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  root=createRoot(document.body.appendChild(document.createElement('div')));
});
afterEach(async()=>{
  await act(async()=>root.unmount());
  define.mockReset();
  document.body.replaceChildren();
  vi.unstubAllGlobals();
});

type Fixture={config:Partial<Config>;schema?:object;args?:object;locked?:boolean};
function Example({config,schema={},args={},locked=false}:Fixture) {
  const [text,set]=useState(JSON.stringify(args));
  argumentsJson=text;
  return <ToolParams config={{...initial(config.kind??'http'),...config}} schema={JSON.stringify(schema)}
    value={text} onChange={set} locked={locked} onDefine={define}/>;
}
const render=(props:Fixture)=>act(async()=>root.render(<Example {...props}/>));
const element=(label:string)=>document.querySelector<HTMLElement>('[aria-label="'+label+'"]')!;
const body=()=>document.querySelector<HTMLTextAreaElement>('#tt-args')!;
const click=(label:string)=>act(async()=>{
  const target=element(label) ?? [...document.querySelectorAll('button')].find(b=>b.textContent===label);
  expect(target).toBeTruthy();
  target!.click();
});
const change=(label:string,value:string)=>act(()=>{
  const control=element(label);
  expect(control).toBeTruthy();
  const proto=control instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
  Object.getOwnPropertyDescriptor(proto,'value')!.set!.call(control,value);
  control.dispatchEvent(new Event('input',{bubbles:true}));
});
const url='https://orders.example.invalid/orders/{id}';

it('只取完整路径段并去重，忽略域名、半截占位符、查询串和锚点',()=>{
  expect(pathFields()).toEqual([]);
  expect(pathFields('https://{host}/v1/{id}/{_a-b}/{id}/abc{x}/{bad.name}?q=/{query}#/{fragment}')).toEqual(['id','_a-b']);
});

it.each(['GET','DELETE'] as const)('%s 使用分开的路径和 Query 参数，保留数值与布尔类型，清空可选字段时省略',async method=>{
  const schema={properties:{id:{type:'integer'},amount:{type:'number'},active:{type:'boolean'},
    tag:{type:'string'}},additionalProperties:false};
  await render({config:{method,url},schema,args:{id:26,active:true,tag:'a'}});
  expect(body()).toBeNull();
  expect(element('Query 参数 id')).toBeNull();
  expect(element('路径参数 id')).toBeTruthy();
  await change('路径参数 id','0');
  await change('Query 参数 amount','0.');
  await change('Query 参数 amount','0.75');
  await change('Query 参数 tag','');
  await click('Query 参数 active');
  await click('false');
  expect(JSON.parse(argumentsJson)).toEqual({id:0,active:false,amount:0.75});
  await change('Query 参数 amount','');
  expect(JSON.parse(argumentsJson)).toEqual({id:0,active:false});
  await click('添加参数');
  expect(define).toHaveBeenCalledOnce();
});
it('严格定义中无普通参数也保留添加入口，锁定后无法修改',async()=>{
  const options={config:{url},schema:{additionalProperties:false}};
  await render(options);
  await click('添加参数');
  await render({...options,locked:true});
  expect((element('路径参数 id') as HTMLInputElement).disabled).toBe(true);
  await click('添加参数');
  expect(define).toHaveBeenCalledOnce();
});
it.each([
  {method:'GET'}, {method:'DELETE'}, {method:'POST',contentType:'multipart/form-data'},
  {method:'POST',contentType:'application/x-www-form-urlencoded'},
] as const)('新建 $method $contentType 直接有可填写的空行，清空后仍有入口',async config=>{
  await render({config,schema:{type:'object',properties:{}}});
  const group=config.method==='POST'?'表单字段':'Query 参数';
  expect(element('参数名 1')).toBeTruthy();
  expect(element(group+' 1')?.getAttribute('placeholder')).toBe('参数值');
  await change('参数名 1','name');await change(group+' name','Ada');
  expect(JSON.parse(argumentsJson)).toEqual({name:'Ada'});
  await click('移除参数 name');
  expect(JSON.parse(argumentsJson)).toEqual({});
  expect(element('参数名 1')).toBeTruthy();
});
it('自定义 Query 字段可增删，重名时不会静默覆盖路径值',async()=>{
  await render({config:{url},args:{id:'A1'}});
  await change('参数名 1','tag');
  await change('Query 参数 tag','蓝');
  expect(JSON.parse(argumentsJson)).toEqual({id:'A1',tag:'蓝'});
  await change('参数名 1','id');
  expect(document.querySelector('[role=alert]')?.textContent).toContain('路径参数重复');
  await change('参数名 1','tag');
  await click('添加参数');expect(element('参数名 2')).toBeTruthy();
  await click('移除参数 tag');
  expect(JSON.parse(argumentsJson)).toEqual({id:'A1'});
});
it.each(['multipart/form-data','application/x-www-form-urlencoded'] as const)('%s 数组可逐项增删，始终使用同一字段',async contentType=>{
  await render({config:{url,method:'POST',contentType},schema:{
    properties:{id:{type:'string'},tag:{type:'array',items:{type:'integer'}}},required:['tag'],
  },args:{id:'A1',tag:[3]}});
  expect(body()).toBeNull();
  expect(element('表单字段 id')).toBeNull();
  await click('添加值 tag');
  await change('表单字段 tag 2','0');
  expect(JSON.parse(argumentsJson)).toEqual({id:'A1',tag:[3,0]});
  await click('移除参数 tag 1');
  expect(JSON.parse(argumentsJson)).toEqual({id:'A1',tag:[0]});
  await change('路径参数 id','A2');
  expect(JSON.parse(argumentsJson)).toEqual({id:'A2',tag:[0]});
});
it('自定义表单字段可通过同名输入或添加值扩展数组',async()=>{
  await render({config:{method:'POST',contentType:'multipart/form-data'}});
  await change('参数名 1','color');await change('表单字段 color','蓝');
  await click('添加参数');await change('参数名 2','color');await change('表单字段 color 2','绿');
  await click('添加值 color');await change('表单字段 color 3','红');
  expect(JSON.parse(argumentsJson)).toEqual({color:['蓝','绿','红']});
  await click('移除参数 color 2');
  expect(JSON.parse(argumentsJson)).toEqual({color:['蓝','红']});
});
it.each(['POST','PUT'] as const)('%s JSON 只编辑正文，修正语法或冲突后路径值仍在',async method=>{
  await render({config:{url,method},args:{id:'A1',page:1}});
  expect(JSON.parse(body().value)).toEqual({page:1});
  await change('测试入参','{"page":');
  expect(()=>JSON.parse(argumentsJson)).toThrow();
  await change('路径参数 id','A2');
  expect(body().value).toBe('{"page":');
  await change('测试入参','{"id":"A3"}');
  expect(document.querySelector('[role=alert]')?.textContent).toContain('路径参数');
  await change('测试入参','{"page":2}');
  expect(JSON.parse(argumentsJson)).toEqual({id:'A2',page:2});
  expect(body().value).toBe('{"page":2}');
});
it.each(['java','python','node'] as const)('%s 保留 JSON 输入框与编辑格式',async kind=>{
  await render({config:{kind},args:{name:'Ada'}});
  expect(element('测试入参')).toBeTruthy();
  expect(body().getAttribute('aria-label')).toBe('测试入参');
  await change('测试入参','{ "name": "林" }');
  expect(argumentsJson).toBe('{ "name": "林" }');
});
