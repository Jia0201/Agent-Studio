import {queryOptions, type QueryClient} from '@tanstack/react-query';
import type {Actor} from '@/shared/api/client';
import {listMcp} from './mcpApi';
import {listSkills} from './skillApi';

export const skillsKey=(actor?:Actor,search='',type='all',page=1,size=12)=>
  ['skill-workspaces',actor?.userId,actor?.workspaceId,search,type,page,size] as const;
export const mcpKey=(actor?:Actor,search='',source='all',status='all',page=1,size=12)=>
  ['mcp-workspaces',actor?.userId,actor?.workspaceId,search,source,status,page,size] as const;

export function skillsQuery(client:QueryClient,search='',type='all',page=1,size=12) {
  return queryOptions({
    queryKey:skillsKey(client.getQueryData<Actor>(['actor']),search,type,page,size),
    queryFn:({signal})=>listSkills(search,type,page,size,signal),
    staleTime:30_000,retry:false,
  });
}

export function mcpQuery(client:QueryClient,search='',source='all',status='all',page=1,size=12) {
  return queryOptions({
    queryKey:mcpKey(client.getQueryData<Actor>(['actor']),search,source,status,page,size),
    queryFn:({signal})=>listMcp(search,source,status,page,size,signal),
    staleTime:30_000,retry:false,
  });
}
