import type {QueryClient} from '@tanstack/react-query';
import {takeInitialEntry} from '@/shared/api/initialEntry';
import {api,ApiError,type Actor} from '@/shared/api/client';
import {defaultPageSize} from '@/shared/lib/pagination';
import {homeList,homeListKey,loadHomeList} from '@/features/experience/api/mobileHomeQueries';
import {skillsKey,skillsQuery,mcpKey,mcpQuery} from '@/features/resources/api/directoryQueries';
import {listSkills} from '@/features/resources/api/skillApi';
import {listMcp} from '@/features/resources/api/mcpApi';
import type {MobileHomeRecord} from '@/features/experience/MobileHomePage';
import type {SkillWorkspacePage} from '@agent-studio/contracts/skill-workspace';
import type {McpWorkspacePage} from '@agent-studio/contracts/mcp/workspace';

export type Entry={actor:Actor;skills:SkillWorkspacePage;mcp:McpWorkspacePage;homes?:{items:MobileHomeRecord[]}};
const readEntry=(signal?:AbortSignal)=>api<Entry>('/studio/resource-entry',{signal});

// Never reuse a snapshot with different page boundaries under the default query key.
function completeFirstPage(value: SkillWorkspacePage | McpWorkspacePage) {
  // Older snapshots may have page data without resource creation dates.
  return value?.page === 1 && value.pageSize === defaultPageSize && value.items.length <= defaultPageSize
    && value.items.every(item => Number.isFinite(Date.parse(item.createdAt)));
}

export function seedEntry(client:QueryClient,entry:Entry) {
  if(completeFirstPage(entry.skills))client.setQueryData(skillsKey(entry.actor),entry.skills);
  if(completeFirstPage(entry.mcp))client.setQueryData(mcpKey(entry.actor),entry.mcp);
  if(entry.homes)client.setQueryData(homeListKey(entry.actor),entry.homes);
}

// Read the actor and the default lists under the same session and SQL snapshot.
export async function restoreWorkbench(client:QueryClient,signal:AbortSignal) {
  try {
    const entry=await (takeInitialEntry<Entry>()??readEntry(signal));
    signal.throwIfAborted();
    seedEntry(client,entry);
    return entry.actor;
  } catch(cause) {
    if(signal.aborted||cause instanceof ApiError&&cause.status===401)throw cause;
    // The ordinary sign-in flow also supports platforms without resource directories.
    return api<Actor>('/auth/me',{signal});
  }
}

export function warmAfterLogin(client:QueryClient,actor:Actor) {
  let pending:Promise<Entry>|undefined;
  const read=()=>pending??=readEntry().then(entry=>{
    if(entry.actor.userId!==actor.userId||entry.actor.workspaceId!==actor.workspaceId)throw Error('工作空间已切换');
    return entry;
  });
  // Navigation and prefetch share these in-flight queries.
  void client.prefetchQuery({...skillsQuery(client),queryFn:({signal})=>read().then(entry=>
    completeFirstPage(entry.skills) ? entry.skills : listSkills('', 1, defaultPageSize, signal))});
  void client.prefetchQuery({...mcpQuery(client),queryFn:({signal})=>read().then(entry=>
    completeFirstPage(entry.mcp) ? entry.mcp : listMcp('', 'all', 'all', 1, defaultPageSize, signal))});
  void client.prefetchQuery({...homeList(client),queryFn:({signal})=>read().then(entry=>entry.homes??loadHomeList(signal))});
}
