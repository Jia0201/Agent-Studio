// @vitest-environment jsdom
import { describe, expect, it } from 'vitest';
import { initialExecution } from '@/features/agents/creation/execution';
import { draftChanged, emptyDraft, type Session } from '../builder/session';
import {
  id, target, mcp, path, draft, session, writes, reads, client,
  host, onHref, serve, flush, openSessionLink, mount, advance, button, click,
  field, fill,
} from './builderHarness';

describe('创建会话恢复与保存', () => {
  it('刷新恢复旧会话和独立权限，手动字段随消息发出，资源待确认时不可保存，批准后可撤销', async () => {
    window.history.replaceState(null, '', '/home?builder=' + id);
    const manual = {...draft, systemPrompt:'手工开票说明'};
    const next = {...manual, mcpConnectionIds:[mcp]};
    const turn = {...session.turns[0], input:'添加工具', reply:'可以查询订单', summary:['关联工具']};
    serve(({body,key}) => {
      const updated = {...session, revision:body.revision+1, lastRequestKey:key, draft:manual};
      if (body.action === 'message') return Response.json({...updated, pending:{mcpConnectionIds:[mcp]}, turns:[{...turn,state:'pending'}]});
      if (body.action === 'approve') return Response.json({...updated, draft:next, undo:manual, turns:[{...turn,state:'applied'}]});
      return Response.json({...updated, turns:[{...turn,state:'undone'}]});
    });
    await mount();
    expect(reads).toContain(path + '/' + id);
    expect(button('草稿修改方式，智能确认')).toBeTruthy();
    await fill('主智能体描述','手工开票说明');
    await fill('补充 Agent 创建要求','添加工具');
    await click('发送补充要求');
    expect(writes[0].body).toEqual({action:'message',revision:1,input:'添加工具',draft:manual});
    expect(host.textContent).toContain('修改后的 MCP · 订单查询');
    expect(button('保存 Agent').disabled).toBe(true);
    expect(field('Agent 名称').disabled).toBe(true);
    await click('确认修改');
    await click('预览');
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('订单查询');
    await click('继续编辑');
    await click('撤销本次修改');
    expect(writes.slice(1).map(w => w.body)).toEqual([{action:'approve',revision:2},{action:'undo',revision:3}]);
    expect(new Set(writes.map(w => w.key)).size).toBe(3);
    expect(host.textContent).toContain('已撤销本次修改');
    expect(field('主智能体描述').value).toBe('手工开票说明');
  });

  it('拒绝不影响既有内容，手动保存只提交创建会话，由服务端返回的应用 ID 打开操场', async () => {
    const pending: Session = {...session, pending:{name:'提议'}, turns:[{state:'pending', input:'修改',summary:['改名']}]};
    serve(({body}) => {
      if (body.action === 'reject') return Response.json({...session, revision:2, turns:[{...pending.turns[0],state:'rejected'}]});
      if (body.action === 'save') return Response.json({
        ...session, revision:3, saved:body.draft, draft:body.draft, application:{application:{id:'real-id'}},
      });
      throw Error('unexpected');
    });
    await mount(pending);
    await click('拒绝');
    expect(field('Agent 名称').value).toBe(draft.name);
    await fill('Agent 名称', '新名字');
    await click('保存 Agent');
    expect(writes.map(w => w.body)).toEqual([{action:'reject',revision:1},{action:'save',revision:2,draft:{...draft,name:'新名字',execution:initialExecution()}}]);
    expect(writes.every(w => w.url === path + '/' + id)).toBe(true);
    expect(button('保存 Agent').disabled).toBe(true);
    await click('打开操场');
    expect(onHref).toHaveBeenCalledWith('/agents/members?application=real-id');
  });

  it('切换计划和团队后写入真实会话接口，服务端重排字段不应判定为未保存', async () => {
    serve(({body, key}) => {
      if(body.action !== 'save' || !body.draft?.execution) throw Error('保存缺少策略');
      const saved = { ...body.draft, execution:Object.fromEntries(Object.entries(body.draft.execution).reverse()) };
      return Response.json({...session, revision:2, lastRequestKey:key, draft:body.draft, saved, application:{application:{id:'saved-team'}}});
    });
    await mount({...session, saved:draft});
    expect(button('保存 Agent').disabled).toBe(true);
    await flush(() => field('计划执行').click());
    await flush(() => field('AI Teams').click());
    expect(button('保存 Agent').disabled).toBe(true);
    await click('添加成员');
    await fill('成员 1 名称', '交叉审核员');
    await fill('成员 1 职责', '核对收据');
    await flush(() => field('共享任务进度').click());
    await click('保存 Agent');
    expect(writes).toHaveLength(1);
    expect(writes[0].url).toBe(path + '/' + id);
    expect(writes[0].body).toMatchObject({action:'save', draft:{...draft, execution:{
      mode:'plan', collaboration:'teams', shareProgress:false, members:[{name:'交叉审核员',role:'核对收据'}],
    }}});
    expect(button('保存 Agent').disabled).toBe(true);
    await click('打开操场');
    expect(onHref).toHaveBeenCalledWith('/agents/members?application=saved-team');
    const saved = {...draft, execution:initialExecution()};
    expect(draftChanged({...session, saved, draft:{...saved,execution:{...saved.execution,maxTokens:0}}})).toBe(true);
  });

  it('模式更新和切换会话保留手动字段与未发送输入，不把输入保存到服务器', async () => {
    const edited = {...draft, name:'人工修改'};
    const saved = {...session, mode:'auto', revision:3, draft:edited};
    serve(({body}) => body.action === 'mode' ? Response.json({...session,revision:2,mode:'auto'}) : Response.json(saved), () => Response.json(saved));
    await mount(session);
    await fill('Agent 名称', '人工修改');
    await fill('补充 Agent 创建要求', '稍后发送');
    await click('草稿修改方式，智能确认');
    const menu = document.querySelector('[aria-label="选择草稿修改方式"]')!;
    expect(menu.querySelector('strong, p')).toBeNull();
    expect(menu.querySelectorAll('button small')).toHaveLength(3);
    await flush(() => [...document.querySelectorAll('button')].find(b => b.textContent?.startsWith('自动修改'))!.click());
    expect(field('Agent 名称').value).toBe('人工修改');
    await click('新建会话');
    expect(button('草稿修改方式，自动修改')).toBeTruthy();
    expect(writes.map(w => w.body)).toEqual([{action:'mode',revision:1,mode:'auto'},{action:'edit',revision:2,draft:edited}]);
    await openSessionLink(id);
    expect(field('Agent 名称').value).toBe('人工修改');
    expect(field('补充 Agent 创建要求').value).toBe('稍后发送');
  });

  it('保存超时后禁止重复提交，只按原会话查询并以匹配的请求编号核对结果', async () => {
    serve(() => {throw new TypeError('network failed');}, () => Response.json({
      ...session, revision:2, lastRequestKey:writes[0].key, application:{application:{id:'existing'}}, saved:draft,
    }));
    await mount(session);
    await click('保存 Agent');
    expect(button('保存 Agent').disabled).toBe(true);
    await click('核对结果');
    expect(writes).toHaveLength(1);
    expect(reads).toContain(path + '/' + id);
    expect(button('打开操场').disabled).toBe(false);
  });

  it('409 冲突不自动覆盖，用户选择后保留本地修改字段并读取远端其余内容', async () => {
    serve(() => Response.json({message:'版本冲突'}, {status:409}), () => Response.json({
      ...session, revision:3, lastRequestKey:'another', draft:{...draft,systemPrompt:'来自另一个窗口'},
    }));
    await mount(session);
    await fill('Agent 名称', '手动修改');
    await advance();
    await click('核对结果');
    expect(field('Agent 名称').value).toBe('手动修改');
    await click('保留手动修改');
    expect(field('主智能体描述').value).toBe('来自另一个窗口');
    expect(field('Agent 名称').value).toBe('手动修改');
    await advance(3000);
    expect(button('重新同步').disabled).toBe(false);
    expect(writes).toHaveLength(1);
  });

  it('模型错误保留原始输入，不生成本地模板或自动重试', async () => {
    serve(() => Response.json({message:'模型不可用'}, {status:422}));
    await mount();
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(host.textContent).toContain('模型不可用');
    expect(field('描述 Agent 创建需求').value).toBe('创建客服');
    expect(host.textContent).not.toContain('客户服务助手');
    expect(writes).toHaveLength(1);
  });

  it('待确认面板使用服务端可读摘要，不重复名称、模型或展示编号', async () => {
    const pending: Session = {...session, draft:emptyDraft(), pending:{name:draft.name,deploymentId:target,mcpConnectionIds:[mcp]},
      turns:[{state:'pending',input:'新建',summary:['待确认 · 名称 → 订单专员','待确认 · 模型 → 业务模型 (B)','待确认 · MCP 工具 → 订单查询']}]};
    serve(() => {throw new Error('unexpected');});
    await mount(pending);
    const summary=host.querySelector('.ab-summary')!.textContent!;
    for (const name of ['订单专员','业务模型','订单查询']) expect(summary.split(name)).toHaveLength(2);
    expect(summary).not.toContain(target);
    expect(summary).not.toContain(mcp);
  });

  it('智能确认的混合操作拒绝后保留已生效的普通修改', async () => {
    const mixed: Session = {...session, pending:{mcpConnectionIds:[mcp]}, turns:[{
      state:'pending', input:'改名并绑定工具', summary:['已更新 · 名称 → 订单专员','已更新 · 更新系统提示词','待确认 · MCP 工具 → 订单查询'],
    }]};
    serve(() => Response.json({...session, revision:2, turns:[{...mixed.turns[0],state:'rejected'}]}));
    await mount(mixed);
    expect(button('草稿修改方式，智能确认').disabled).toBe(true);
    await click('拒绝');
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(host.textContent).toContain('已拒绝 · MCP 工具');
    expect(host.textContent).toContain('已更新 · 名称');
    expect(host.textContent).toContain('已更新 · 主智能体描述');
  });

  it('目标模型缺失时不能保存或触发创建请求', async () => {
    serve(() => {throw new Error('unexpected');});
    await mount({...session,draft:{...draft,deploymentId:null}});
    expect(host.textContent).toContain('保存前请在 Agent 配置中选择目标模型');
    expect(button('保存 Agent').disabled).toBe(true);
    expect(writes).toHaveLength(0);
  });

  it('首轮提交结果未知且暂查不到会话时允许再次查询，不重放创建', async () => {
    let checked = false;
    serve(() => Response.json({code:'BUILDER_DELIVERY_RESULT_UNKNOWN'}, {status:409}), () => {
      if (checked) return Response.json({...session, id:writes[0].url.split('/').pop(), lastRequestKey:writes[0].key});
      checked = true;
      return Response.json({code:'BUILDER_SESSION_NOT_FOUND'}, {status:404});
    });
    await mount();
    await fill('描述 Agent 创建需求', '创建客服');
    await click('创建 Agent');
    expect(host.textContent).toContain('尚未收到创建助手的处理结果');
    await click('核对结果');
    expect(button('创建 Agent').disabled).toBe(true);
    expect(field('描述 Agent 创建需求').value).toBe('创建客服');
    await click('核对结果');
    expect(field('Agent 名称').value).toBe(draft.name);
    expect(writes).toHaveLength(1);
    expect(reads.filter(url => url === writes[0].url)).toHaveLength(2);
  });

  it('Skills 和 MCP 标签页使用独立弹性容器承载分页并支持跨页勾选', async () => {
    const manySkills = Array.from({length: 15}, (_, i) => ({
      type:'skill', id:`skill-${i}`, name:`技能 ${i + 1}`, versionId:`skill-v-${i}`, currentRevision:1,
    }));
    const manyMcps = Array.from({length: 14}, (_, i) => ({
      type:'mcp', id:`mcp-${i}`, name:`工具 ${i + 1}`, versionId:`mcp-v-${i}`, currentRevision:1,
    }));
    serve(() => { throw new Error('不应写入'); });
    await mount({...session, draft:{...draft, skillVersionIds:['skill-v-0'], mcpConnectionIds:['mcp-v-0']}});
    await flush(() => client.setQueryData(['agent-resources'], [...manySkills, ...manyMcps]));

    await click('Skills1');
    await flush();
    expect(host.querySelector('.ab-editor-body--picker')).not.toBeNull();
    expect(host.querySelector('.ab-resource-pane > .binding-picker')).not.toBeNull();
    expect(host.querySelectorAll('.binding-picker__choice')).toHaveLength(12);
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('共 15 项');
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('1 / 2');
    await flush(() => host.querySelector<HTMLButtonElement>('[aria-label="下一页"]')!.click());
    expect(host.querySelectorAll('.binding-picker__choice')).toHaveLength(3);
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('2 / 2');
    await flush(() => host.querySelector<HTMLInputElement>('.binding-picker__choice input')!.click());
    expect(host.querySelector('.binding-picker__count')?.textContent).toContain('已关联 2 项');

    await click('MCP1');
    await flush();
    expect(host.querySelector('.ab-editor-body--picker')).not.toBeNull();
    expect(host.querySelectorAll('.binding-picker__choice')).toHaveLength(12);
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('共 14 项');
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('1 / 2');
    await flush(() => host.querySelector<HTMLButtonElement>('[aria-label="下一页"]')!.click());
    expect(host.querySelectorAll('.binding-picker__choice')).toHaveLength(2);
    expect(host.querySelector('.directory-pagination')?.textContent).toContain('2 / 2');
  });

});
