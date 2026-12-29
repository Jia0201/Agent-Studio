import { useRef } from 'react';
import { useQuery } from '@tanstack/react-query';
import { api, ApiError } from '@/shared/api/client';
import { docPath, useScopeKey, type Doc } from './api';
import type { GraphSource } from './graphScene';

function identity(doc:Doc) {
  return [doc.id,doc.revision,doc.chunkRevision].join('/');
}

// The server projects one authorized document at a time. Limit concurrent work even
// when a library holds hundreds of files; abort before claiming another document.
export async function loadSources(base:string, docs:Doc[], signal:AbortSignal, cached:Map<string,GraphSource>) {
  const sources = new Map<string,GraphSource>();
  const failed = new Map<string,unknown>();
  let next=0;
  async function run() {
    while (next<docs.length && !signal.aborted) {
      const doc=docs[next++];
      const key=identity(doc);
      const previous=cached.get(key);
      if (previous) {sources.set(key,previous);continue;}
      try {
        const data=await api<GraphSource>(docPath(base,doc.id)+'/graph',{signal});
        if (signal.aborted) return;
        if (data.id!==doc.id || !data.chunkRevision || (doc.chunkRevision && data.chunkRevision!==doc.chunkRevision)
          || !Array.isArray(data.chunks) || data.chunks.some(c=>!Number.isInteger(c.index) || c.index<0
            || c.index>=doc.chunkCount || ![c.entities,c.keywords].every(terms=>Array.isArray(terms)
            && terms.every(term=>typeof term==='string'))))
          throw new ApiError('',409,'KNOWLEDGE_VERSION_CONFLICT');
        sources.set(key,data);
      } catch (error) {
        if (signal.aborted) return;
        if (error instanceof ApiError && [401,403].includes(error.status)) {
          next=docs.length;
          throw error;
        }
        failed.set(doc.id,error);
      }
    }
  }
  await Promise.all(Array.from({length:Math.min(4,docs.length)},run));
  signal.throwIfAborted();
  return {sources,failed};
}

// This cache is local to a mounted library and cleared on space/identity changes.
// An updated document invalidates only its own projection, even during polling.
export function useGraph(base:string, docs:Doc[]) {
  const cache=useRef(new Map<string,GraphSource>());
  return useQuery({
    queryKey:[...useScopeKey(),'graph',base,docs.map(identity)],
    queryFn:async({signal})=>{
      const result=await loadSources(base,docs,signal,cache.current);
      if (!signal.aborted) cache.current=result.sources;
      return {
        sources:docs.flatMap(doc=>result.sources.get(identity(doc)) ?? []),
        failed:result.failed,
      };
    },
    retry:false, gcTime:0, refetchOnWindowFocus:false,
  });
}
