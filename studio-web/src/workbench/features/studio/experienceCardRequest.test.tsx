import {beforeEach,describe,expect,it,vi} from 'vitest';
vi.mock('../../api',()=>({api:vi.fn()}));
import {api} from '../../api';
import {loadExperienceCards} from './experienceCardRequest';

describe('体验卡片运行与会话定位',()=>{
 beforeEach(()=>vi.mocked(api).mockReset());
 it('同时传入会话与运行，body严格为空对象，不上传前端输出',async()=>{
  const response={items:[],missing:['fixed-missing-card']};vi.mocked(api).mockResolvedValue(response);
  await expect(loadExperienceCards('run-1','session-1')).resolves.toEqual(response);
  expect(api).toHaveBeenCalledWith('/studio/experience/runs/run-1/cards?sessionId=session-1',{method:'POST',body:'{}'});
 });
 it('缺少会话或运行时拒绝请求，不退回无范围查询',()=>{
  expect(()=>loadExperienceCards('run-1','')).toThrow('会话标识');
  expect(()=>loadExperienceCards('','session-1')).toThrow('会话标识');
  expect(api).not.toHaveBeenCalled();
 });
 it('将标识作为单独的路径和查询值编码',async()=>{
  vi.mocked(api).mockResolvedValue({items:[],missing:[]});await loadExperienceCards('run/one','session&other=two');
  expect(api).toHaveBeenCalledWith('/studio/experience/runs/run%2Fone/cards?sessionId=session%26other%3Dtwo',{method:'POST',body:'{}'});
 });
});
