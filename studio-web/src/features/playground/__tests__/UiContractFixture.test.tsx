import {describe,it,expect} from 'vitest';
import type {Page} from '@playwright/test';
import {patchAgentDraftSchema} from '@agent-studio/contracts/legacy/agent/applications';
import {uiFixture,appId} from '../../../../tests/browser/ui-fixtures';

describe('页面状态验收数据与保存合同',()=>{
 it('受控配置可通过实际保存校验，且保留已有记忆绑定',async()=>{
  const handlers=new Map<string,(route:any)=>Promise<unknown>>();
  await uiFixture({route:async(pattern:string,handler:(route:any)=>Promise<unknown>)=>{handlers.set(pattern,handler);}} as unknown as Page);
  let detail:any;
  await handlers.get('**/api/**')!({request:()=>({url:()=>`http://controlled.test/api/agent-applications/${appId}`,method:()=> 'GET'}),fulfill:async(value:{json:unknown})=>{detail=value.json;}});
  const saved=patchAgentDraftSchema.parse({definition:detail.draft.definition,applicationName:detail.application.name});
  expect(saved.definition.members[0].memoryResourceIds).toEqual(['99999999-9999-4999-8999-999999999999']);
  expect(saved.applicationName).toBe(detail.application.name);
 });
});
