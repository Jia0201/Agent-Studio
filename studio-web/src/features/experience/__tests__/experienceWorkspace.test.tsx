import {describe,expect,it,vi,afterEach} from 'vitest';
import {ApiError} from '@/shared/api/client';
import {isH5Notice,previewUrl} from '@/features/experience/H5Frame';
import {parseEmbedOrigins} from '@/features/experience/PublishDialog';
import {measuredDuration} from '@/features/experience/PreviewExecution';
import {saveExperience,toExperienceDetail,uncertainRequest,validateExperienceDraft} from '@/features/experience/api/experienceApi';
import type {ExperienceDetail,PreviewRun} from '@/features/experience/types';
const id='11111111-1111-4111-8111-111111111111',app='22222222-2222-4222-8222-222222222222';
const detail:ExperienceDetail={experience:{id,name:'体验',status:'draft',homeId:id,applicationId:app,updatedAt:'2026-11-01T00:00:00Z'},draft:{name:'体验',homeId:id,applicationId:app,revision:'9007199254740993'},publication:null};
afterEach(()=>vi.unstubAllGlobals());
describe('experience snapshot and preview boundaries',()=>{
 it('preview URL uses the H5 root with only experience identity and parent origin',()=>{
  const url=new URL(previewUrl('https://h5.example.com/',id,'https://studio.example.com'));
  expect(url.pathname).toBe(`/preview/${id}`);
  expect([...url.searchParams.keys()]).toEqual(['parentOrigin']);
  expect(()=>previewUrl('https://h5.example.com/chat/',id,'https://studio.example.com')).toThrow();
 });
 it.each(['https://user:secret@h5.example.com','https://h5.example.com?token=private','javascript:alert(1)','https://studio.test'])('rejects an unsafe preview base %s',base=>expect(()=>previewUrl(base,id,'https://studio.test')).toThrow());
 it('does not use unvalidated browser names as backend IDs',()=>{expect(()=>validateExperienceDraft({name:'test',homeId:'name',applicationId:app})).toThrow();expect(uncertainRequest(new ApiError('conflict',409,'RESOURCE_VERSION_CONFLICT'))).toBe(false);try{validateExperienceDraft({name:'',homeId:id,applicationId:app});}catch(cause){expect(uncertainRequest(cause)).toBe(false);}});
 it('preserves revisions above JavaScript safe integer as strings',async()=>{const fetch=vi.fn(async(_input:RequestInfo|URL,_init?:RequestInit)=>new Response(JSON.stringify(detail),{headers:{'Content-Type':'application/json'}}));vi.stubGlobal('fetch',fetch);await saveExperience(id,detail.draft,'original-key');const init=fetch.mock.calls[0][1]!;expect(new Headers(init.headers).get('If-Match')).toBe('9007199254740993');expect(JSON.parse(init.body as string)).not.toHaveProperty('revision');expect(new Headers(init.headers).get('Idempotency-Key')).toBe('original-key');});
 it.each(['0','01','9223372036854775808'])('rejects invalid fixed revision %s',revision=>expect(()=>toExperienceDetail({...detail,draft:{...detail.draft,revision}})).toThrow());
 it('unknown/network submissions retain uncertainty; explicit conflicts do not',()=>{expect(uncertainRequest(new TypeError('network failed'))).toBe(true);expect(uncertainRequest(new ApiError('timeout',504))).toBe(true);expect(uncertainRequest(new ApiError('unknown',409,'RESULT_UNKNOWN'))).toBe(true);});
 it('origin policy is exact, deduplicated and bounded',()=>{expect(parseEmbedOrigins('https://portal.example.com\nhttps://portal.example.com\nhttp://localhost:5180')).toEqual(['https://portal.example.com','http://localhost:5180']);for(const origin of ['https://*.example.com','https://example.com/path','http://outside.example.com','https://example.com:0'])expect(()=>parseEmbedOrigins(origin)).toThrow();expect(()=>parseEmbedOrigins(Array.from({length:33},(_,i)=>`https://a${i}.example.com`).join('\n'))).toThrow();});
 it('H5 notices have strict protocol/session IDs and cannot carry Debug evidence',()=>{const notice={type:'agent-studio.h5.run-changed',protocolVersion:1,nonce:'abcdefghijklmnop',sessionId:id,runId:'actual-run',status:'running'};expect(isH5Notice(notice)).toBe(true);expect(isH5Notice({...notice,sessionId:'exec_'+'a'.repeat(32)})).toBe(true);expect(isH5Notice({...notice,sessionId:'exec_123'})).toBe(false);expect(isH5Notice({...notice,sessionId:'other'})).toBe(false);expect(isH5Notice({...notice,prompt:'private internal model input'})).toBe(false);expect(isH5Notice({...notice,protocolVersion:2})).toBe(false);});
 it('does not invent duration from request creation or incomplete timestamps',()=>{const run={id:'run',sessionId:id,applicationId:app,input:'问询',status:'running',createdAt:'2026-11-01T00:00:00Z'} satisfies PreviewRun;expect(measuredDuration(run)).toBeNull();expect(measuredDuration({...run,startedAt:'2026-11-01T00:00:00Z',completedAt:'2026-11-01T00:00:02Z'})).toEqual({ms:2000,basis:'执行开始至结束'});expect(measuredDuration({...run,durationMs:0})?.ms).toBe(0);expect(measuredDuration({...run,durationMs:-1})).toBeNull();});
});
