import {readFileSync} from 'node:fs';
import {describe, expect, it} from 'vitest';
import type {SkillBuilderRecord, SkillBuilderReply, SkillPreviewPatch} from '@agent-studio/contracts/skill-workspace';
import {skillReplyStream, verifiedReply, type LiveUpdate} from '../skillStream';

const fixture = JSON.parse(readFileSync('../studio-contracts/fixtures/skill-builder.json','utf8'));
const result: SkillBuilderReply = fixture.stream;
const key = result.requestKey;
const records = result.records!;
const exported: SkillBuilderRecord = fixture.exportRecord;
const withoutTools = records.filter(record=>record.step!=='read_text' && record.step!=='write_text');
const attachment = {id:fixture.generate.deploymentId,name:'SKILL.md',size:18,sha256:fixture.source.contentDigest};
const exportReceipt: SkillBuilderReply = {...result,tools:[],runId:fixture.source.id,generatedFiles:[attachment],
  records:[...withoutTools.slice(0,-1),exported,withoutTools.at(-1)!]};
const done = {type:'done', result};
const response = (...frames: unknown[]) => new Response(frames.map(f => 'data: '+JSON.stringify(f)+'\n\n').join(''));
const patches: SkillPreviewPatch[] = fixture.previewPatches;
const context: SkillBuilderRecord = {step:'context',at:records[0].at,materials:2,files:3};
const progress = (record:SkillBuilderRecord) => ({type:'progress',record});
const preview = (patch:unknown) => ({type:'preview',patch});
const submitted = records.findIndex(r=>r.step==='submitted');
const replied = records.findIndex(r=>r.step==='reply');

// End malformed streams with an otherwise valid receipt so an unrelated EOF cannot satisfy the assertion.
function insert(index:number, ...frames:unknown[]) {
  return response(...records.slice(0,index).map(progress),...frames,...records.slice(index).map(progress),done);
}

describe('Skill generation receipts', () => {
  it('按首页步骤合同去重并核对回执，拒绝越界、倒序、冲突或携带私密字段的事件', async () => {
    const {valid, invalid} = JSON.parse(readFileSync('../studio-contracts/fixtures/agent-builder-steps.json','utf8'));
    const trace: SkillBuilderReply & {records:SkillBuilderRecord[]} = {...result,
      records:records.map(r => r.step === 'write_text' ? {...r,step:'read_text'} : r),
      tools:['studio_read_text'],agentSteps:valid};
    const frames = (steps: unknown[], receipt = trace) => response(
      ...trace.records.slice(0,submitted+1).map(progress), ...steps.map(record => ({type:'progress',record})),
      ...trace.records.slice(submitted+1).map(progress), {type:'done',result:receipt});
    const updates: LiveUpdate[] = [];
    expect(await skillReplyStream(frames([valid[0],...valid]),key,u=>updates.push(u))).toEqual(trace);
    expect(updates.at(-1)?.agentSteps).toEqual(valid);
    expect(updates).toHaveLength(trace.records.length + valid.length);
    expect(verifiedReply(trace,key).agentSteps).toEqual(valid);
    for (const step of invalid) expect(() => verifiedReply({...trace,agentSteps:[step]},key)).toThrow();
    for (const steps of [[valid[1],valid[0]], [valid[0],{...valid[0],iteration:2}], valid.slice(1), invalid]) {
      await expect(skillReplyStream(frames(steps),key,()=>{})).rejects.toThrow();
    }
    for (const index of [submitted,replied+1])
      await expect(skillReplyStream(insert(index,{type:'progress',record:valid[0]}),key,()=>{})).rejects.toThrow();
    expect(() => verifiedReply({...result,agentSteps:valid},key)).toThrow();
    expect(() => verifiedReply({...trace,agentSteps:[...valid,valid[0]]},key)).toThrow();
  });
  it('checks the same confirmation states as the server on JSON and streamed results', async () => {
    for (const patch of fixture.reviewReceipts) {
      const receipt = {...result, ...patch};
      expect(verifiedReply(receipt,key)).toEqual(receipt);
    }
    for (const patch of fixture.invalidReviewReceipts) {
      const receipt = {...result, ...patch};
      expect(() => verifiedReply(receipt,key)).toThrow();
      await expect(skillReplyStream(response({type:'done',result:receipt}),key,()=>{})).rejects.toThrow();
    }
  });
  it('rejects unsupported claims on live, replayed and historical receipts', async () => {
    const {skillRead, invalidEvidence} = fixture;
    expect(verifiedReply(skillRead, skillRead.requestKey)).toEqual(skillRead);
    for (const patch of invalidEvidence) {
      const bad = {...skillRead, ...patch};
      expect(() => verifiedReply(bad, bad.requestKey)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
      await expect(skillReplyStream(response({type:'done',result:bad}),bad.requestKey,()=>{})).rejects.toThrow();
    }
    expect(() => verifiedReply({...result,tools:skillRead.tools},key)).toThrow();
    const extra = records.map(r => ({...r, payload: {}}));
    const localTime = records.map(r => ({...r, at: '2026-12-16'}));
    expect(() => verifiedReply({...result,records:localTime},key)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    expect(() => verifiedReply({...result,records:extra},key)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    await expect(skillReplyStream(response(...extra.map(progress),done),key,()=>{}))
      .rejects.toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    expect(() => verifiedReply({requestKey:key,reply:'ok',tools:skillRead.tools} as SkillBuilderReply,key)).toThrow();
    expect(() => verifiedReply({...skillRead,tools:undefined},skillRead.requestKey)).toThrow();
    expect(verifiedReply({...result,tools:['studio_write_text']},key).records).toEqual(records);
  });
  it('only shows observed built-in Skill reads during the active turn, including without file tools', async () => {
    const read: SkillBuilderRecord = {step:'load_skill', at:records[0].at};
    const trace = records.map(r => r.step === 'write_text' ? read : r);
    const receipt = {...result,reply:'待确认',records:trace,tools:['load_skill_through_path']};
    const body = response(...trace.map(progress), {type:'done',result:receipt});
    expect(await skillReplyStream(body,key,()=>{})).toEqual(receipt);
    expect(()=>verifiedReply({...receipt,records:[...trace.slice(0,2),read,...trace.slice(2)]},key)).toThrow();
    expect(()=>verifiedReply({...receipt,records:[...trace.slice(0,4),read,...trace.slice(4)]},key)).toThrow();
  });
  it('does not display a tool event from a different builder before the final receipt', async () => {
    const updates: LiveUpdate[] = [];
    const event = {step:'agent', at:records[0].at, seq:'1', kind:'tool_start', tool:'studio_list_mcp'};
    await expect(skillReplyStream(insert(submitted+1, {type:'progress',record:event}),key,u=>updates.push(u)))
      .rejects.toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    expect(updates.some(update=>update.agentSteps?.length)).toBe(false);
  });
  it('accepts a complete replay without repeating its progress events',async () => {
    expect(await skillReplyStream(response(done), key, () => {throw new Error('duplicate progress');})).toEqual(result);
  });
  it('rejects missing gateway evidence, direct sessions and absent step receipts', () => {
    for (const receipt of [{requestKey:key,reply:'追问'}, {...result,agentSteps:undefined},
      {...result,environment:'agentscope'}, {...result,records:records.map(r=>r.step==='runtime' ? {step:r.step,at:r.at} : r)}]) {
      expect(()=>verifiedReply(receipt as SkillBuilderReply,key)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    }
  });
  it('accepts a checked attachment export after closing the session, without reporting a text tool call',async () => {
    const trace = exportReceipt.records!;
    const steps: string[] = [];
    const body = response(...trace.map(progress),{type:'done',result:exportReceipt});
    expect(await skillReplyStream(body,key,update=>steps.push(update.records.at(-1)!.step))).toEqual(exportReceipt);
    expect(steps.slice(-3)).toEqual(['sandbox_closed','exported','validated']);
    expect(verifiedReply(exportReceipt,key)).toEqual(exportReceipt);
    expect(()=>verifiedReply(exportReceipt,key,withoutTools)).toThrow();
    // Attachments generated directly by a tool keep their own trace.
    expect(verifiedReply({...exportReceipt,records,tools:result.tools},key).records).toEqual(records);
  });
  it('supports retained sessions for ordinary turns and exports, never mixed with closure',async () => {
    for (const receipt of [result,exportReceipt]) {
      const trace = receipt.records.map(record=>record.step==='sandbox_closed' ? fixture.retainedRecord : record);
      const retained = {...receipt,records:trace};
      const body = response(...trace.map(progress), {type:'done',result:retained});
      expect(await skillReplyStream(body,key,()=>{})).toEqual(retained);
      expect(verifiedReply(retained,key)).toEqual(retained);
    }
    const start = records.slice(0,-2);
    const [closed,validated] = records.slice(-2);
    const retained = fixture.retainedRecord;
    for (const invalid of [[...start,closed,retained,validated], [...start,retained,closed,validated],
      [...start,retained,retained,validated], [...start.slice(0,-1),retained,validated]]) {
      expect(()=>verifiedReply({...result,records:invalid},key)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    }
  });
  it('rejects exports with missing or invalid attachment metadata or no run identity', () => {
    for (const generatedFiles of [undefined,[],[{...attachment,sha256:'bad'}],[attachment,attachment]]) {
      expect(()=>verifiedReply({...exportReceipt,generatedFiles},key)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    }
    expect(()=>verifiedReply({...exportReceipt,runId:undefined},key)).toThrow();
  });
  it('rejects out-of-order or duplicate exports and exports mixed with either text tool', async () => {
    const validated = withoutTools.at(-1)!;
    const closed = withoutTools.at(-2)!;
    const start = withoutTools.slice(0,-2);
    const traces = [
      [...start,exported,validated], [...start,exported,closed,validated],
      [...withoutTools,exported], [...start,closed,exported,exported,validated],
      ...(['read_text','write_text'] as const).map(step=>[
        ...start.slice(0,-1),{step,at:exported.at},start.at(-1)!,closed,exported,validated,
      ]),
    ];
    for (const trace of traces) {
      const receipt = {...exportReceipt,records:trace};
      expect(()=>verifiedReply(receipt,key)).toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
      await expect(skillReplyStream(response(...trace.map(progress),{type:'done',result:receipt}),key,()=>{}))
        .rejects.toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    }
  });
  it('assembles contract patches in order without mutating prior snapshots or promoting previews to documents',async () => {
    const trace = [records[0],context,...records.slice(1)];
    const frames = trace.map(progress);
    const end = {...result,records:trace};
    const updates: LiveUpdate[] = [];
    const body = response(...frames.slice(0,replied+1),preview(patches[0]),preview(patches[1]),
      {type:'delta',text:'整理中'},preview(patches[2]),...frames.slice(replied+1),{type:'done',result:end});
    const receipt = await skillReplyStream(body,key,update=>updates.push(update));
    expect(updates[1].records).toEqual([records[0],context]);
    const partial = updates.find(update=>update.reply==='整理中');
    expect(partial?.preview).toEqual({name:'时间提取',files:[{path:'SKILL.md',content:'# 时间',complete:false}]});
    expect(updates.at(-1)).toEqual({reply:'整理中',records:trace,agentSteps:[],
      preview:{name:'时间提取',files:[{path:'SKILL.md',content:'# 时间提取',complete:true}]}});
    expect(receipt).toEqual(end);
    expect(receipt.document).toBeUndefined();
  });
  it('rejects invalid contract patches, repeated fields, interrupted paths, reopened files and size overruns',async () => {
    const next = {path:'next.md',text:'next',complete:true};
    const invalid:unknown[][] = [
      ...fixture.invalidPatches.map((patch:unknown)=>[patch]),
      [patches[0],patches[0]], [{field:'skillType',value:'other'}], [{field:'name',value:'   '}],
      [{field:'name',value:'x'.repeat(121)}], [{field:'description',value:'x'.repeat(501)}],
      [patches[1],next], [patches[2],patches[2]], [patches[2],next,patches[2]],
      [{...next,text:'x'.repeat(50_001)}],
      [patches[1],{...next,path:'SKILL.md',text:'x'.repeat(50_000)}],
      [{...next,text:'x'.repeat(33_000)},{...next,path:'other.md',text:'x'.repeat(33_000)}],
    ];
    for (const sequence of invalid) {
      const body = insert(replied,...sequence.map(preview));
      await expect(skillReplyStream(body,key,()=>{})).rejects.toThrow('BUILDER_DELIVERY_RESULT_UNKNOWN');
    }
  });
  it('only accepts preview patches between submission and the reply',async () => {
    for (const index of [submitted,replied+1]) {
      await expect(skillReplyStream(insert(index,preview(patches[0])),key,()=>{})).rejects.toThrow();
    }
  });
  it('rejects invalid, late, repeated or inconsistent context counts',async () => {
    for (const counts of [{files:-1},{materials:7},{files:129},{materials:1.2},{files:undefined}]) {
      expect(()=>verifiedReply({...result,records:[records[0],{...context,...counts},...records.slice(1)]},key)).toThrow();
    }
    for (const trace of [[records[0],context,context,...records.slice(1)], [...records.slice(0,2),context,...records.slice(2)]]) {
      expect(()=>verifiedReply({...result,records:trace},key)).toThrow();
    }
    const live = [records[0],context,...records.slice(1)];
    const replay = [records[0],{...context,files:4},...records.slice(1)];
    expect(()=>verifiedReply({...result,records:replay},key,live)).toThrow();
  });
  it('rejects unverified tools, wrong identity, environment, partial and reordered receipts', () => {
    for (const invalid of fixture.invalidStream) expect(() => verifiedReply({...result,...invalid},key)).toThrow();
    for (const steps of [records.slice(1), records.slice(0,-1), records.filter(r=>r.step!=='sandbox_closed'),
      [...records,records[0]], [records[0],records[2],records[1],...records.slice(3)]]) {
      expect(() => verifiedReply({...result,records:steps},key)).toThrow();
    }
  });
  it('rejects a different final trace, text before submission and incomplete streams', async () => {
    const progress = {type:'progress', record:records[0]};
    for (const body of [response(progress, done),response({type:'delta',text:'过早'},done),response(progress)]) {
      await expect(skillReplyStream(body,key,()=>{})).rejects.toMatchObject({
        status:409, code:'BUILDER_DELIVERY_RESULT_UNKNOWN',
      });
    }
  });
});
