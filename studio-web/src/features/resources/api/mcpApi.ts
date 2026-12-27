import type {
  McpJson, McpOutputCandidate, McpSchema, McpWorkspaceConfiguration, McpWorkspaceDeleteReceipt,
  McpWorkspaceDetail, McpWorkspacePage, McpWorkspaceTestPage, McpWorkspaceTestReceipt,
  McpWorkspaceExample, McpWorkspaceExport, McpWorkspaceVersion, McpWorkspaceVersions,
} from '@agent-studio/contracts/mcp/workspace';
import {api} from '@/shared/api/client';
const base='/studio/mcp-workspaces',at=(id:string)=>base+'/'+encodeURIComponent(id);
const write=(body:unknown,key:string):RequestInit=>({method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify(body)});
export const listMcp=(search:string,sourceType:string,status:string,page:number,pageSize:number,signal?:AbortSignal)=>api<McpWorkspacePage>(base+'?'+new URLSearchParams({search,sourceType:sourceType==='all'?'':sourceType,status:status==='all'?'':status,page:String(page),pageSize:String(pageSize)}),{signal});
export const getMcp=(id:string,signal?:AbortSignal)=>api<McpWorkspaceDetail>(at(id),{signal});
export const deleteMcp = (id: string, revision: string, key: string) =>
  api<McpWorkspaceDeleteReceipt>(at(id), {
    method: 'DELETE',
    headers: { 'If-Match': revision, 'Idempotency-Key': key },
  });
export const saveMcp=(id:string,configuration:McpWorkspaceConfiguration,revision:string,key:string)=>api<McpWorkspaceDetail>(id?at(id):base,{...write(configuration,key),method:id?'PATCH':'POST',headers:{'Idempotency-Key':key,...(id?{'If-Match':revision}:{})}});
export const discoverMcp=(id:string,expectedRevision:string,key:string)=>api<McpWorkspaceDetail>(at(id)+'/discover',write({expectedRevision},key));
export const testMcp=(id:string,expectedRevision:string,tool:string,args:Record<string,McpJson>,key:string)=>api<McpWorkspaceTestReceipt>(at(id)+'/test-calls',write({expectedRevision,tool,arguments:args},key));
export const testHistory=(id:string)=>api<McpWorkspaceTestPage>(at(id)+'/test-calls');
export const readTest=(id:string,operation:string)=>api<McpWorkspaceTestReceipt>(at(id)+'/test-calls/'+encodeURIComponent(operation));
export const reconcileTest=(id:string,requestKey:string)=>api<McpWorkspaceTestReceipt>(at(id)+'/test-calls?'+new URLSearchParams({requestKey}));
export const saveExample=(id:string,expectedRevision:string,operationId:string,key:string)=>api<McpWorkspaceExample>(at(id)+'/examples',write({expectedRevision,operationId},key));
export const generateOutput=(id:string,expectedRevision:string,operationId:string,key:string)=>api<McpOutputCandidate>(at(id)+'/output-candidates',write({expectedRevision,operationId},key));
export const applyOutput=(id:string,expectedRevision:string,candidateId:string,schema:McpSchema,key:string)=>api<McpWorkspaceDetail>(at(id)+'/apply-output',write({expectedRevision,candidateId,schema},key));
export const publishMcp=(id:string,expectedRevision:string,key:string)=>api<McpWorkspaceDetail>(at(id)+'/publish',write({expectedRevision},key));
export const mcpVersions=(id:string)=>api<McpWorkspaceVersions>(at(id)+'/versions');
export const mcpVersion=(id:string,version:string)=>api<McpWorkspaceVersion>(at(id)+'/versions/'+encodeURIComponent(version));
export const exportMcp=(id:string,signal?:AbortSignal)=>api<McpWorkspaceExport>(at(id)+'/export',{signal});
export type McpCredentialOption={id:string;name:string;revision:string;mask:string;revoked:boolean};
export const mcpCredentials=()=>api<{items:McpCredentialOption[];limit:number;truncated:boolean}>('/studio/mcp-credentials');
