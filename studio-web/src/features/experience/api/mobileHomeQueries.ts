import {queryOptions,type QueryClient} from '@tanstack/react-query';
import {api,type Actor} from '@/shared/api/client';
import {defaultPageSize} from '@/shared/lib/pagination';
import type {MobileHomeRecord} from '@/features/experience/MobileHomePage';
import {directoryScope, readDirectory, type DirectoryParams} from './directory';

export const loadHomeList=(signal:AbortSignal)=>api<{items:MobileHomeRecord[]}>('/studio/design-documents?kind=mobile_home',{signal});

export const homeListKey=(actor?:Actor)=>['studio-design-documents','mobile_home',actor?.userId,actor?.workspaceId] as const;
export function homeList(client:QueryClient) {
  return queryOptions({queryKey:homeListKey(client.getQueryData<Actor>(['actor'])),
    queryFn:({signal})=>loadHomeList(signal),staleTime:30_000});
}

type CustomHomePage = {
  items: MobileHomeRecord[];
  total: number;
  page: number;
  pageSize: number;
  templateCount: number;
};

export function customHomeList(client: QueryClient, params: DirectoryParams = {
  search: '', status: 'all', page: 1, pageSize: defaultPageSize,
}) {
  return queryOptions({
    queryKey: [...homeListKey(client.getQueryData<Actor>(['actor'])), 'custom', params],
    queryFn: async ({ signal }) => {
      const result = await readDirectory<CustomHomePage>(
        '/studio/design-documents?kind=mobile_home&scope=custom', params, signal
      );
      if (!Number.isSafeInteger(result.templateCount) || result.templateCount < 0 ||
          result.items.some(item => item.builtinTemplateKey)) {
        throw new Error('首页列表数据无效，请刷新后重试。');
      }
      return result;
    },
    staleTime: 30_000,
    retry: false,
  });
}

export function homeDetail(client:QueryClient,id:string) {
  return queryOptions({queryKey:['mobile-home-record',...directoryScope(client),id],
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
