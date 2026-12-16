import {queryOptions,type QueryClient} from '@tanstack/react-query';
import {api,type Actor} from '@/shared/api/client';
import type {MobileHomeRecord} from '@/features/experience/MobileHomePage';

function scope(client:QueryClient) {
  const actor=client.getQueryData<Actor>(['actor']);
  return [actor?.userId,actor?.workspaceId];
}
export const loadHomeList=(signal:AbortSignal)=>api<{items:MobileHomeRecord[]}>('/studio/design-documents?kind=mobile_home',{signal});

export const homeListKey=(actor?:Actor)=>['studio-design-documents','mobile_home',actor?.userId,actor?.workspaceId] as const;
export function homeList(client:QueryClient) {
  return queryOptions({queryKey:homeListKey(client.getQueryData<Actor>(['actor'])),
    queryFn:({signal})=>loadHomeList(signal),staleTime:30_000});
}

export function homeDetail(client:QueryClient,id:string) {
  return queryOptions({queryKey:['mobile-home-record',...scope(client),id],
    queryFn:({signal})=>api<MobileHomeRecord>('/studio/mobile-homes/'+encodeURIComponent(id),{signal}),staleTime:30_000});
}

export function rememberHome(client:QueryClient,record:MobileHomeRecord) {
  client.setQueryData(homeDetail(client,record.id).queryKey,record);
  client.setQueryData(homeList(client).queryKey,previous=>{
    if(!previous)return previous;
    const exists=previous.items.some(item=>item.id===record.id);
    return {items:exists?previous.items.map(item=>item.id===record.id?record:item):[...previous.items,record]};
  });
}
