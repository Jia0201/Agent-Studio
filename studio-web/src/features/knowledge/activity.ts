import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/shared/api/client';
import { bases, docPath, useRequest, useScopeKey } from './api';

export function useActivity<T>(kind:'tasks'|'recalls', body:object, live:boolean, enabled=true) {
  return useQuery({
    queryKey:[...useScopeKey(),kind,body],
    queryFn:({signal})=>api<T>(bases+'/'+kind,{method:'POST',body:JSON.stringify(body),signal}),
    retry:false,gcTime:0,refetchInterval:live ? 5000 : false,enabled,
  });
}


export function useResumeTask() {
  const scope=useScopeKey();
  const client=useQueryClient();
  const request=useRequest<{accepted:boolean}>();
  const start=async (base:string,doc:string,generation:string,revision:string)=>{
    await request.submit(docPath(base,doc)+'/resume',{generation,revision});
    await Promise.all(['tasks','base'].map(kind=>client.invalidateQueries({queryKey:[...scope,kind]})));
  };
  return {...request,start};
}
