import { afterEach, describe, expect, it, vi } from 'vitest';
import { validateSandboxPackage } from '../../../../../packages/domain/agent-sandbox';
import { buildSkillPackage, importSkillPackage, packageDraft, skillLimits, validateSkillFiles, type SkillDraft } from './skillPackage';

const policyVersionId='11111111-1111-4111-8111-111111111111',key='22222222-2222-4222-8222-222222222222';
const draft=():SkillDraft=>({name:'test_skill',description:'UTF-8 中文包',policyVersionId,entrypoint:'scripts/main.py',files:[{path:'scripts/main.py',content:'print("测试")\n'},{path:'SKILL.md',content:'# 测试技能\n只在批准的沙箱中执行。'}]});
afterEach(()=>vi.unstubAllGlobals());
describe('脚本 Skill 浏览器编辑与包合同',()=>{
  it('前端摘要和后端独立校验完全一致，导入导出保留中文及固定策略',async()=>{
    const payload=await buildSkillPackage(draft(),key);
    expect(validateSandboxPackage(payload).manifest).toHaveLength(2);
    expect(payload.instructions).toBe(draft().files[1].content);
    expect(await importSkillPackage(JSON.stringify(payload),key)).toEqual(draft());
    expect((await buildSkillPackage({...draft(),files:[...draft().files].reverse()},key)).packageHash).toBe(payload.packageHash);
  });
  it('拒绝路径穿越、隐藏路径、重复路径、文件目录冲突和缺失入口',()=>{
    for(const path of ['../escape.py','/root.py','scripts/../secret.py','.env','scripts\\bad.py','C:/tmp/x.py'])expect(validateSkillFiles([...draft().files,{path,content:''}],draft().entrypoint).join()).toContain('非法包内路径');
    expect(validateSkillFiles([...draft().files,draft().files[0]],draft().entrypoint).join()).toContain('路径重复');
    expect(validateSkillFiles([...draft().files,{path:'scripts',content:''}],draft().entrypoint).join()).toContain('文件和目录冲突');
    expect(validateSkillFiles(draft().files,'missing.py').join()).toContain('入口必须');
    expect(validateSkillFiles([draft().files[0]],draft().entrypoint).join()).toContain('SKILL.md');
  });
  it('按 UTF-8 字节限制大小，不只检查字符数',()=>{
    expect(validateSkillFiles([...draft().files,{path:'large.txt',content:'中'.repeat(350000)}],draft().entrypoint).join()).toContain('超过 1 MiB');
    const files=[...draft().files,...[1,2,3].map(n=>({path:`big${n}.txt`,content:'a'.repeat(skillLimits.fileBytes)}))];
    expect(validateSkillFiles(files,draft().entrypoint).join()).toContain('超过 2 MiB');
  });
  it('拒绝篡改摘要以及与 SKILL.md 不同的指令',async()=>{
    const payload=await buildSkillPackage(draft(),key);
    await expect(importSkillPackage(JSON.stringify({...payload,packageHash:'0'.repeat(64)}),key)).rejects.toThrow('摘要不匹配');
    await expect(importSkillPackage(JSON.stringify({...payload,instructions:'被替换的指令'}),key)).rejects.toThrow('不一致');
  });
  it('没有安全摘要能力时明确阻止保存，不生成弱摘要或跳过校验',async()=>{
    vi.stubGlobal('crypto',{});
    await expect(buildSkillPackage(draft(),key)).rejects.toThrow('HTTPS 或 localhost');
  });
  it('二进制与非规范 Base64 不假装成文本，名称受服务端合同约束',async()=>{
    expect(()=>packageDraft({...draft(),files:[{path:'SKILL.md',sha256:'0'.repeat(64),contentBase64:'/w=='}]})).toThrow('UTF-8');
    expect(()=>packageDraft({...draft(),files:[{path:'SKILL.md',sha256:'0'.repeat(64),contentBase64:'YQ'}]})).toThrow('UTF-8');
    await expect(buildSkillPackage({...draft(),name:'中文标识'},key)).rejects.toThrow('name');
  });
});
