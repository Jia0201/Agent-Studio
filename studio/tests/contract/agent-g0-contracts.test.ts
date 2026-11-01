import {readFileSync} from 'node:fs';
import {describe,expect,it} from 'vitest';
import {g0FixtureSchema} from '../../packages/contracts/agent/index';

const fixture=JSON.parse(readFileSync(new URL('../../packages/contracts/agent/fixtures/g0-scenarios.json',import.meta.url),'utf8'));

describe('Agent Studio G0 共用合同',()=>{
  it('TS 与 Python 共用的场景 fixture 符合冻结合同',()=>expect(g0FixtureSchema.parse(fixture).contractVersion).toBe('0.1.0'));
  it('调试与发布运行均固定不可变 application version',()=>{
    const parsed=g0FixtureSchema.parse(fixture);
    expect(parsed.draftRun.applicationVersionId).toBeTruthy();expect(parsed.draftRun.releaseId).toBeNull();
    expect(parsed.publishedRun.releaseId).toBeTruthy();expect(parsed.publishedRun.deploymentId).toBeTruthy();
  });
  it('并行事件仍使用每 Run 连续提交序列',()=>expect(fixture.parallelEvents.map((event:{eventSequence:string})=>event.eventSequence)).toEqual(['1','2','3','4']));
  it('接管拒绝旧 epoch，归档重试不重调模型',()=>{expect(fixture.takeover.lateOldEpochWrite).toBe('rejected');expect(fixture.assetRetry.modelReinvoked).toBe(false);});
});

