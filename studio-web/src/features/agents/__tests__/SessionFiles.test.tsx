// @vitest-environment jsdom
import {act} from 'react';
import {createAgentRunSchema} from '@agent-studio/contracts/legacy/agent/executions';
import {mobileRunInputSchema} from '@agent-studio/contracts/legacy/agent/mobile-home';
import {createRoot, type Root} from 'react-dom/client';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {
  checkSessionSelection, sessionFileInput, sessionFiles,
} from '@agent-studio/contracts/legacy/agent/sandbox';
import {SessionFileNotice, SessionFilePicker, useSessionFiles} from '@/shared/ui/SessionFiles';
import {AgentConversationWorkspace} from '../components/ConversationWorkspace';
import {agentRunMessages, confirmedInput} from '../hooks/useAgentDebug';

const sessionId = '12345678-1234-4321-8123-000000000001';
const runId = '12345678-1234-4321-8123-000000000002';
const file = {id:'12345678-1234-4321-8123-000000000003', name:'report.txt', size:3,
  sha256:'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'};
const access = {enabled:true,scriptFiles:false};
const sample = (name:string, bytes = new Uint8Array([97,98,99])) => {
  const selected = new File([bytes],name);
  return Object.assign(selected,{arrayBuffer: async () => bytes.buffer});
};

describe('session file wire validation', () => {
  it('accepts identical file inputs in strict desktop and mobile contracts', () => {
    const file = {name:'sample.txt',contentBase64:'YWJj'};
    const turn = {input:'read',fileAccess:true,attachments:[file]};
    expect(createAgentRunSchema.safeParse({...turn,applicationVersionId:sessionId}).success).toBe(true);
    expect(mobileRunInputSchema.safeParse(turn).success).toBe(true);
    for (const bad of [{...file,path:'/tmp/test'},{...file,name:'../bad.txt'},{...file,contentBase64:'?'}]) {
      const body = {...turn,attachments:[bad]};
      expect(createAgentRunSchema.safeParse({...body,applicationVersionId:sessionId}).success).toBe(false);
      expect(mobileRunInputSchema.safeParse(body).success).toBe(false);
    }
  });
  it('keeps ordinary requests unchanged and allows generation without uploads', async () => {
    expect(await sessionFileInput([])).toEqual({});
    expect(await sessionFileInput([],access)).toEqual({fileAccess:true});
    await expect(sessionFileInput([sample('a.txt')])).rejects.toThrow('不支持附件');
    await expect(sessionFileInput([sample('a.docx')],access)).rejects.toThrow('已授权的文件工具');
    await expect(sessionFileInput([sample('a.txt',new Uint8Array([255]))],access)).rejects.toThrow('UTF-8');
    expect(await sessionFileInput([sample('图.png',new Uint8Array([255])),sample('a.csv',new Uint8Array()),sample('b.PDF')],
      access)).toEqual({fileAccess:true,attachments:[
      {name:'图.png',contentBase64:'/w=='},{name:'a.csv',contentBase64:''},{name:'b.PDF',contentBase64:'YWJj'}]});
  });

  it('only requires script access for Office, ZIP and BIN', () => {
    const check=(ext:string, scriptFiles=false) => () => checkSessionSelection([{name:'file.'+ext,size:1}],scriptFiles);
    for (const ext of ['png','jpg','jpeg','gif','webp','pdf']) expect(check(ext)).not.toThrow();
    for (const ext of ['docx','xlsx','pptx','zip','bin']) {
      expect(check(ext)).toThrow('已授权的文件工具');
      expect(check(ext,true)).not.toThrow();
    }
  });

  it('enforces batch limits, unique safe NFC file names, and trusted metadata', () => {
    const names = (values:string[]) => () => checkSessionSelection(values.map(name => ({name,size:10})),true);
    for (const name of ['.a.txt','x/1.txt','a\\b.md','a:1.md','a\u202eb.txt','a\0.txt','a.txt ','a.exe',
      'e\u0301.txt','a'.repeat(125)+'.txt','报'.repeat(79)+'.txt']) expect(names([name])).toThrow();
    expect(names(['a.txt','A.txt'])).toThrow('重复');
    expect(names(Array.from({length:9},(_,i)=>i+'.md'))).toThrow('最多');
    const max = 1_048_576;
    expect(() => checkSessionSelection([{name:'x.txt',size:max+1}],false)).toThrow('单个');
    const pair = [{name:'x.txt',size:max},{name:'y.txt',size:max}];
    expect(() => checkSessionSelection(pair,false)).not.toThrow();
    expect(() => checkSessionSelection([...pair,{name:'z.txt',size:1}],false)).toThrow('总大小');
    expect(sessionFiles([file])).toEqual([file]);
    for (const bad of [{...file,id:'../file'}, {...file,url:'https://example.com'}, {...file,size:-1},
      {...file,sha256:'a'}, {...file,name:'../x.txt'}]) expect(sessionFiles([bad])).toEqual([]);
  });

  it('uses the server version for a published deployment only with a matching request key and input event', () => {
    const request={applicationId:'a',key:'key',url:'/agent-deployments/d/runs',body:{input:'q'}};
    const response={accepted:true,applicationVersionId:'v',sessionId,run:null,
      receipt:{inputEventSeq:'10',inputEventId:'event',studio:{requestKey:'key'}}};
    expect(confirmedInput(request,response)).toMatchObject({applicationVersionId:'v',inputEventSeq:'10'});
    expect(confirmedInput({...request,key:'other'},response)).toBeUndefined();
    expect(confirmedInput({...request,url:'/agent-runs'},response)).toBeUndefined();
  });
});

describe('session file interactions', () => {
  let host:HTMLDivElement, root:Root;
  beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
    host=document.createElement('div');
    document.body.append(host);
    root=createRoot(host);
  });
  afterEach(async () => {
    await act(async () => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function Editor({scope,managed=false}:{scope:string;managed?:boolean}) {
    const draft=useSessionFiles(scope,false,managed);
    return <><SessionFilePicker draft={draft}/><SessionFileNotice draft={draft}/>
      <output>{JSON.stringify(draft.payload)}</output></>;
  }
  it('延迟核对成功只清除原提交的附件，保留之后选择的文件', async () => {
    vi.stubGlobal('fetch',vi.fn(async()=>Response.json(access)));
    let files!: ReturnType<typeof useSessionFiles>;
    function Composer(){
      files=useSessionFiles('current');
      return null;
    }
    await act(async()=>root.render(<Composer/>));
    await act(async()=>{await files.replace([sample('first.csv')]);});
    const confirmFirst=files.clearSubmitted;
    await act(async()=>{await files.replace([sample('second.csv')]);});
    await act(async()=>confirmFirst());
    expect(files.payload.attachments?.[0].name).toBe('second.csv');
    await act(async()=>files.clearSubmitted());
    expect(files.payload.attachments).toBeUndefined();
  });
  it('广场只采用当前部署明确返回的附件能力，切换正式版后重新检查', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json(access))
      .mockResolvedValueOnce(Response.json({enabled:false,scriptFiles:false}));
    vi.stubGlobal('fetch',fetch);
    function Published({release}:{release:string}) {
      const files=useSessionFiles(release,false,false,'published');
      return <SessionFilePicker draft={files}/>;
    }
    await act(async()=>root.render(<Published release="first"/>));
    expect(host.querySelector('input')).not.toBeNull();
    await act(async()=>root.render(<Published release="second"/>));
    expect(host.querySelector('input')).toBeNull();
    expect(fetch.mock.calls.map(args=>args[0])).toEqual(Array(2).fill('/api/agent-deployments/published/agent-session-files'));
  });

  it('原生会话需要明确的文件授权，不能复用其他会话的权限或附件', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch',fetch);
    for (const [i, reply] of [
      access, {...access,managed:false}, {...access,managed:'true'},
      {...access,managed:true,enabled:false}, {...access,managed:true},
    ].entries()) {
      fetch.mockResolvedValueOnce(Response.json(reply));
      await act(async () => root.render(<Editor scope={'managed-' + i} managed/>));
      expect(!!host.querySelector('input')).toBe(i === 4);
      expect(host.querySelector('output')!.textContent).toBe(i === 4 ? '{"fileAccess":true}' : '{}');
    }
    const input = host.querySelector('input')!;
    Object.defineProperty(input,'files',{value:[sample('report.csv')]});
    await act(async () => input.dispatchEvent(new Event('change',{bubbles:true})));
    expect(host.querySelector('output')!.textContent).toContain('report.csv');
    fetch.mockRejectedValueOnce(new Error('offline'));
    await act(async () => root.render(<Editor scope="other" managed/>));
    expect(host.querySelector('input')).toBeNull();
    expect(host.querySelector('output')!.textContent).toBe('{}');
  });

  it('对话输入框只显示已选附件，移除说明文字', async () => {
    vi.stubGlobal('fetch',vi.fn(async () => Response.json({...access,managed:true})));
    function Chat() {
      const files = useSessionFiles('debug',false,true);
      return <AgentConversationWorkspace state="ready" sessionId={sessionId} runner="managed"
        mode="web" draft="普通文字" messages={[]} files={files}
        onSend={()=>{}} onModeChange={()=>{}} onDraftChange={()=>{}}/>;
    }
    await act(async () => root.render(<Chat/>));
    expect(host.textContent).not.toContain('原生服务不支持');
    expect(host.querySelector('[aria-label="本轮文件权限"]')).toBeNull();
    const input = host.querySelector('[aria-label="选择本轮附件"]')!;
    Object.defineProperty(input,'files',{value:[sample('report.csv')]});
    await act(async () => input.dispatchEvent(new Event('change',{bubbles:true})));
    expect(host.textContent).not.toContain('会发送给当前模型');
    expect(host.querySelector('[aria-label="移除附件 report.csv"]')).not.toBeNull();
  });

  it('stages locally, removes, and never carries a previous session file across navigation', async () => {
    const fetch=vi.fn(async () => Response.json(access));
    vi.stubGlobal('fetch',fetch);
    await act(async()=>root.render(<Editor scope="first"/>));
    const input=host.querySelector('input')!;
    expect(input.accept).toContain('.csv');
    expect(input.accept).toContain('.pdf');
    expect(input.accept).not.toContain('.xlsx');
    const choose = (doc:File) => act(async () => {
      Object.defineProperty(input,'files',{value:[doc],configurable:true});
      input.dispatchEvent(new Event('change',{bubbles:true}));
    });
    await choose(sample('input.csv'));
    expect(host.querySelector('output')!.textContent).toContain('"contentBase64":"YWJj"');
    expect(host.textContent).toContain('仅本轮');
    expect(host.textContent).toContain('图片、PDF 和读取的文本会发送给当前模型');
    expect(host.textContent).toContain('需已授权的文件工具');
    await act(async()=>host.querySelector<HTMLButtonElement>('[aria-label="移除附件 input.csv"]')!.click());
    expect(host.querySelector('output')!.textContent).toBe('{"fileAccess":true}');
    const late=sample('late.csv');
    let resolve!:(value:ArrayBuffer)=>void;
    late.arrayBuffer=()=>new Promise<ArrayBuffer>(r=>{resolve=r;});
    await choose(late);
    await act(async()=>root.render(<Editor scope="second"/>));
    await act(async()=>resolve(new Uint8Array([1,2,3]).buffer));
    expect(host.textContent).not.toContain('late.csv');
    expect(host.querySelector('output')!.textContent).toBe('{"fileAccess":true}');
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it('ignores model download links and uses the selected server session and run on click', async () => {
    const fetch=vi.fn(async()=>Response.json({message:'禁止下载'},{status:403}));
    vi.stubGlobal('fetch',fetch);
    const run={id:runId,sessionId,applicationVersionId:'v',status:'succeeded' as const,input:'输入',
      result:{text:'[下载](https://example.com/api/agent-session-files/forged) [文档](https://example.com/docs)'},attachments:[file],generatedFiles:[file],
      createdAt:'2026-01-01T00:00:00Z',lastSequence:'1',errorCode:null,safeMessage:null};
    await act(async()=>root.render(<AgentConversationWorkspace state="ready" sessionId={sessionId}
      mode="web" draft="" messages={agentRunMessages([run],runId,[])}
      onSend={()=>{}} onModeChange={()=>{}} onDraftChange={()=>{}}/>));
    expect(Array.from(host.querySelectorAll('a'),link=>link.href)).toEqual(['https://example.com/docs']);
    expect(host.querySelector('[aria-label="下载附件 report.txt"]')).not.toBeNull();
    await act(async()=>host.querySelector<HTMLButtonElement>('[aria-label="下载生成文件 report.txt"]')!.click());
    expect(fetch).toHaveBeenCalledWith('/api/agent-session-files/'+[sessionId,runId,file.id].join('/'),
      expect.objectContaining({credentials:'same-origin',cache:'no-store',redirect:'error'}));
    expect(host.textContent).toContain('禁止下载');
  });
});
