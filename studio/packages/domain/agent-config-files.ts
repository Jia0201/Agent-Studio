import { mkdir, readFile, rename, writeFile, lstat } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { z } from 'zod';
import { agentApplicationHash } from './agent-applications';

/** Regenerable mirror only. Never imported by the runtime as configuration truth. */
export async function writeAgentConfigurationFiles(input:{tenantId:string|null;workspaceId:string;applicationId:string;versionId:string;stage:'draft'|'versions';definition:{members:{key:string}[];[key:string]:unknown}},root=resolve('data/agent-configurations')) {
  const ids=[input.workspaceId,input.applicationId];ids.forEach(id=>z.uuid().parse(id));
  if(input.stage==='draft')z.string().regex(/^r[1-9][0-9]*$/).parse(input.versionId);else z.uuid().parse(input.versionId);
  if(input.tenantId)z.uuid().parse(input.tenantId);
  const definition=JSON.stringify(input.definition);
  // Definitions must contain references, never materialized credentials.
  if(/"(?:apiKey|api_key|authorization|ciphertext|password)"\s*:/i.test(definition))throw new Error('CONFIGURATION_CONTAINS_SECRET');
  const segments=[input.tenantId??'unassigned',input.workspaceId,input.applicationId,input.stage,input.versionId];
  let directory=root;
  await mkdir(directory,{recursive:true,mode:0o700});
  if((await lstat(directory)).isSymbolicLink())throw new Error('CONFIGURATION_SYMLINK_DENIED');
  for(const segment of segments){directory=join(directory,segment);await mkdir(directory,{recursive:true,mode:0o700});if((await lstat(directory)).isSymbolicLink())throw new Error('CONFIGURATION_SYMLINK_DENIED');}
  const fingerprints:Record<string,string>={};
  const files:[string,unknown][]=[['team.json',input.definition],...input.definition.members.map(member=>{
    if(!/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/.test(member.key))throw new Error('CONFIGURATION_MEMBER_KEY_INVALID');
    return [`member-${member.key}.json`,member] as [string,unknown];
  })];
  for(const [name,value] of files){
    const path=join(directory,name),temporary=join(directory,`.${name}.${randomUUID()}.tmp`);
    await writeFile(temporary,JSON.stringify(value,null,2)+'\n',{flag:'wx',mode:0o600});
    const actual=JSON.parse(await readFile(temporary,'utf8'));
    if(agentApplicationHash(actual)!==agentApplicationHash(value))throw new Error('CONFIGURATION_FILE_HASH_MISMATCH');
    await rename(temporary,path);fingerprints[name]=agentApplicationHash(value);
  }
  const {definition:_definition,...identity}=input;
  const manifest={schemaVersion:'agent-configuration-files/1',source:'mysql',...identity,files:fingerprints};
  const path=join(directory,'manifest.json'),temporary=join(directory,`.manifest.${randomUUID()}.tmp`);
  await writeFile(temporary,JSON.stringify(manifest,null,2)+'\n',{flag:'wx',mode:0o600});await rename(temporary,path);
  return {directory,files:fingerprints,manifestHash:agentApplicationHash(manifest)};
}
