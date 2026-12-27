// @vitest-environment jsdom
import { act, type ComponentProps } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Deployment } from '@/shared/api/client';
import { ExecutionSettings } from './ExecutionSettings';
import { creationExecution, executionError, executionFromDefinition, initialExecution, withExecution, type ExecutionDraft } from './execution';

const model = { id:'00000000-0000-4000-8000-000000000101', name:'复核连接', config:{model:'模型 B'} } as Deployment;
const builder = { allowSupervisorMembers:true };
const member = {id:'check', name:'复核', role:'核对明细', deploymentId:''};
const supervisor: ExecutionDraft = {...initialExecution(), collaboration:'supervisor', members:[member]};

describe('主从协作草稿', () => {
  it('仅支持编辑主从成员的页面提交成员，不能携带团队负责人或给单智能体附加成员', () => {
    const stale = {...supervisor, leader:member.id};
    expect(creationExecution(stale, builder)).toEqual(supervisor);
    expect(creationExecution(stale)).toEqual({...supervisor, members:[]});
    expect(creationExecution({...stale, collaboration:'single'}, builder)).toEqual(initialExecution());
    expect(executionError(stale)).toContain('主智能体');
    expect(executionError({...supervisor, collaboration:'single'})).toContain('单智能体');
  });

  it('允许 0 到 15 名子智能体，拦截空白、重名和重复标识', () => {
    const members = Array.from({length:15}, (_, i) => ({...member, id:'id'+i, name:'成员'+i}));
    expect(executionError({...supervisor, members:[]})).toBe('');
    expect(executionError({...supervisor, members})).toBe('');
    expect(executionError({...supervisor, members:[...members, member]})).toContain('15');
    expect(executionError({...supervisor, members:[{...member, name:' '}]})).toContain('名称');
    expect(executionError({...supervisor, members:[member, {...member, id:'other', name:' 复核 '}]})).toContain('名称');
    expect(executionError({...supervisor, members:[member, {...member, name:'财务'}]})).toContain('标识');
  });

  it('已有主从应用继续由成员配置维护完整编排，切换策略不覆盖原委派和提示词', () => {
    const base = {role:'worker', systemPrompt:'原提示词'.repeat(100), deploymentId:null, skillVersionIds:[], mcpConnectionIds:[]};
    const definition = {kind:'multi' as const, templateKey:'supervisor' as const, members:[
      {...base, key:'coordinator', name:'主智能体', allowTargets:['child']},
      {...base, key:'child', name:'审核'},
    ]};
    const settings = executionFromDefinition(definition);
    expect(settings.members.map(m => m.id)).toEqual(['coordinator', 'child']);
    expect(executionError(settings, {existing:true})).toBe('');
    const large = {...settings, members:Array(16).fill(member)};
    expect(executionError(large, {existing:true})).toBe('');
    expect(executionError({...large, collaboration:'teams'}, {existing:true})).toContain('15');
    expect(withExecution(definition, {...settings, mode:'plan'}).members).toEqual(definition.members);
  });
});

describe('主从成员编辑', () => {
  let host: HTMLDivElement;
  let root: Root;
  let current: ExecutionDraft;
  beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
  });
  afterEach(() => {
    act(() => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
  });
  function mount(initial: ExecutionDraft, props: Partial<ComponentProps<typeof ExecutionSettings>> = builder) {
    function render(value: ExecutionDraft) {
      current = value;
      root.render(<ExecutionSettings models={[model]} value={value} onChange={render} {...props}/>);
    }
    act(() => render(initial));
  }
  const field = (label: string) => host.querySelector<HTMLInputElement>('[aria-label="' + label + '"]');
  function click(label: string) {
    const control = field(label) ?? [...document.querySelectorAll('button')].find(b => b.textContent === label);
    if (!control) throw Error('找不到 ' + label);
    act(() => control.click());
  }
  function fill(label: string, value: string) {
    const input = field(label)!;
    act(() => {
      Object.getOwnPropertyDescriptor(Object.getPrototypeOf(input), 'value')!.set!.call(input, value);
      input.dispatchEvent(new Event('input', {bubbles:true}));
    });
  }

  it('子智能体职责以多行文本展示和编辑，保留换行及字数限制', () => {
    mount(supervisor);
    const role = host.querySelector<HTMLTextAreaElement>('textarea[aria-label="子智能体 1 职责"]')!;
    expect(role.maxLength).toBe(240);
    const content = '接收主助手分派的订单查询任务。\n' + '核实订单信息，区分物流和退换货问题。'.repeat(8);
    fill('子智能体 1 职责', content);
    expect(current.members[0].role).toBe(content);
  });

  it('可增加多个子智能体，单独指定模型，删除后保留其他配置', () => {
    mount(initialExecution());
    click('主从协作');
    expect(field('团队负责人')).toBeNull();
    expect(field('允许成员讨论')).toBeNull();
    click('添加子智能体');
    expect(host.querySelector('[role="alert"]')?.textContent).toContain('名称');
    fill('子智能体 1 名称', '客服');
    click('添加子智能体');
    fill('子智能体 2 名称', '复核');
    fill('子智能体 2 职责', '核对明细');
    expect(field('子智能体 2 模型')?.textContent).toBe('沿用入口执行模型');
    click('子智能体 2 模型');
    click('复核连接 · 模型 B');
    expect(host.querySelector('[role="alert"]')).toBeNull();
    expect(current.members).toMatchObject([{name:'客服', deploymentId:''}, {name:'复核', role:'核对明细', deploymentId:model.id}]);
    const second = current.members[1];
    expect(second.id).not.toBe(current.members[0].id);
    click('移除子智能体 1');
    expect(current.members).toEqual([second]);
    click('移除子智能体 1');
    expect(current.members).toEqual([]);
    expect(executionError(current)).toBe('');
  });

  it('主从和 AI Teams 之间只保留可见成员，切到单智能体需要确认', () => {
    mount({...supervisor, collaboration:'teams', leader:member.id, discussion:false});
    click('主从协作');
    expect(current).toMatchObject({collaboration:'supervisor', members:[member], leader:''});
    expect(field('子智能体 1 名称')?.value).toBe(member.name);
    click('AI Teams');
    expect(field('成员 1 名称')?.value).toBe(member.name);
    expect(field('团队负责人')?.textContent).toBe('主智能体');
    expect(field('允许成员讨论')?.checked).toBe(false);
    click('单智能体');
    click('取消');
    expect(current).toMatchObject({collaboration:'teams', members:[member]});
    click('单智能体');
    click('确认切换');
    expect(current).toMatchObject({collaboration:'single', members:[], leader:''});
    click('主从协作');
    expect(field('子智能体 1 名称')).toBeNull();
  });

  it.each(['pi','google-adk','agentscope'] as const)('%s 支持团队和计划，不显示尚不可用的团队参数', runtime => {
    mount({...initialExecution()},{...builder,isolation:'execution',runtime});
    click('计划执行');
    click('AI Teams');
    click('添加成员');
    fill('成员 1 名称','复核');
    expect(current).toMatchObject({mode:'plan',steps:16,collaboration:'teams',leader:''});
    expect(field('成员 1 模型')?.textContent).toBe('使用默认模型');
    expect(field('允许成员讨论')).toBeNull();
    expect(field('团队负责人')).toBeNull();
    expect(field('动态调整计划')).toBeNull();
    expect(executionError(current)).toBe('');
  });

  it('旧操场模板与已有应用不显示首页成员编辑器', () => {
    mount({...supervisor, members:[]}, {supervisorOptions:<p>按需委派</p>});
    expect(host.textContent).toContain('按需委派');
    expect(host.textContent).not.toContain('添加子智能体');
    mount(supervisor, {...builder, existing:{mainName:'客服'}});
    expect(host.textContent).not.toContain('协作方式');
    expect(host.textContent).not.toContain('添加子智能体');
  });
});
