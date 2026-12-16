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
const exportReceipt: SkillBuilderReply = {...result,runId:fixture.source.id,generatedFiles:[attachment],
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
  it('accepts a complete replay without repeating its progress events',async () => {
    expect(await skillReplyStream(response(done), key, () => {throw new Error('duplicate progress');})).toEqual(result);
    expect(verifiedReply({requestKey:key,reply:'追问'},key).reply).toBe('追问');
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
    expect(verifiedReply({...exportReceipt,records},key).records).toEqual(records);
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
    expect(updates.at(-1)).toEqual({reply:'整理中',records:trace,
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
      await expect(skillReplyStream(body,key,()=>{})).rejects.toThrow();
    }
  });
});
