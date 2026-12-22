import { expect, test } from '@playwright/test';
import { appId, modelId, runId, sessionId, uiFixture } from './ui-fixtures';

for (const [runtime, engine] of [['pi', 'pi-coding-agent-1.10.0'], ['google-adk', 'google-adk-java-1.16.0']]) {
  test(runtime + ' 调试会话先显示增量正文，再用完整回复收尾', async ({page}) => {
    await uiFixture(page);
    await page.route('**/agent-runtime/**', route => route.fulfill({json:{
      activeRuntime:runtime,startupDefaultRuntime:runtime,sessionIsolation:'execution',enabledRuntimes:[runtime],
      runtimes:[{id:runtime,displayName:runtime,enabled:true,available:true}],bindings:{},
    }}));
    await page.route('**/api/agent-applications/'+appId, route => route.fulfill({json:{
      application:{id:appId,name:'核对助手',kind:'single',memberCount:1,currentDraftRevision:1},
      draft:{revision:1,definition:{runtime,kind:'single',entryMemberKey:'main',members:[{
        key:'main',name:'核对助手',role:'main',systemPrompt:'核对数据',deploymentId:modelId,
        skillVersionIds:[],mcpConnectionIds:[],executionPolicy:{maxTurns:8,timeoutSeconds:120},
      }]}},
    }}));
    const run = {id:runId,sessionId,engine,applicationVersionId:'ffffffff-ffff-4fff-8fff-ffffffffffff',
      createdAt:'2026-12-16T08:00:00Z', status:'running', input:'请核对合成数据',result:null,lastSequence:'2'};
    await page.route('**/api/agent-applications/'+appId+'/runs*', route => route.fulfill({json:{items:[run]}}));
    const official='exec_'+'1'.repeat(32);
    await page.route('**/v2/sessions/'+sessionId, route => route.fulfill({json:{
      id:sessionId,officialSessionId:official,officialRuntimeSessionId:official,engine,
    }}));
    let finish=false;
    const pages:string[]=[];
    await page.route('**/api/agent-runs/'+runId+'/events?*', async route => {
      const req=route.request();
      const after=new URL(req.url()).searchParams.get('after')!;
      pages.push(after);
      if(after==='0') return route.fulfill({json:{run,items:[],nextCursor:'2'}});
      const incremental={sessionId,runId,nextCursor:'3'};
      if(after==='2') {
        expect(req.headers()['x-studio-delta-page']).toBe('1');
        expect(req.headers().prefer).toBe('return=minimal');
        return route.fulfill({json:{...incremental,deltaOnly:true,items:[{
          schemaVersion:'agent-event/0.1.0',eventType:'agent.output.delta',eventId:'e3',eventSequence:'3',
          sourceId:engine,sourceEventId:'e3',sourceSeq:'3',runId,occurredAt:run.createdAt,
          completeness:'partial',payload:{delta:'已核对数据'},
        }]}});
      }
      if(!finish) return route.fulfill({json:{...incremental,unchanged:true,items:[]}});
      return route.fulfill({json:{items:[],nextCursor:'5',run:{
        ...run,status:'succeeded',lastSequence:'5',result:{text:'已核对数据，合计为十。'},
      }}});
    });
    await page.goto('/agents/debug?application='+appId+'&session='+sessionId);
    const chat=page.getByLabel('对话消息',{exact:true});
    await expect(chat).toContainText('已核对数据');
    await expect(chat).not.toContainText('合计为十');
    finish=true;
    await expect(chat).toContainText('已核对数据，合计为十。');
    expect((await chat.innerText()).match(/已核对数据/g)).toHaveLength(1);
    expect(pages.slice(0,3)).toEqual(['0','2','3']);
  });
}
