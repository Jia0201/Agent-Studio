import { expect, it, vi } from 'vitest';
import { api } from '@/shared/api/client';
import type { Base, Doc } from './api';
import { buildGraph, fitHome, home, neighbors, sceneFor, transform, type GraphSource } from './graphScene';
import { loadSources } from './useGraph';

vi.mock('@/shared/api/client', async importActual => ({
  ...await importActual<typeof import('@/shared/api/client')>(),
  api:vi.fn(),
}));
const base={id:'00000000-0000-4000-8000-000000000000',name:'资料'} as Base;
const files=Array.from({length:7},(_,i)=>({
  id:'00000000-0000-4000-8000-00000000000'+(i+1),name:'文件 '+i,chunkRevision:'cr1',chunkCount:2,revision:'1',
} as Doc));
const parts:GraphSource[]=[
  {id:files[0].id,chunkRevision:'cr1',chunks:[
    {index:0,entities:['ＰＤＦ','PDF'],keywords:['归档']},
    {index:1,entities:['图表'],keywords:['Excel']},
  ]},
  {id:files[1].id,chunkRevision:'cr1',chunks:[{index:1,entities:['pdf'],keywords:['归档']}]},
  {id:files[2].id,chunkRevision:'cr0',chunks:[{index:1,entities:['过期'],keywords:[]}]},
];

it('merges normalized occurrences, retains document nodes and only links terms in the same chunk',()=>{
  const graph=buildGraph(base,files,parts);
  const node=graph.nodes.get('entity/pdf')!;
  expect(node.count).toBe(2);
  expect(node.occurrences.get(files[0].id)).toEqual([0]);
  expect(graph.nodes.has('entity/过期')).toBe(false);
  expect([...neighbors(graph,node)]).toEqual([['keyword/归档',2]]);
  expect(sceneFor(graph,node).links.filter(e=>e.shared)).toEqual([{from:node.id,to:'keyword/归档',shared:2}]);
  expect(sceneFor(graph).nodes.filter(n=>n.kind==='document')).toHaveLength(files.length);
});

it('uses genuine depth, perspective and rotation while keeping low-frequency terms reachable',()=>{
  const entities=Array.from({length:220},(_,i)=>'编号 '+i);
  const graph=buildGraph(base,files,[{...parts[0],chunks:[{index:0,entities,keywords:[]}]}]);
  const scene=sceneFor(graph);
  expect(scene.nodes.length).toBeLessThanOrEqual(92);
  expect(new Set(scene.nodes.map(n=>n.z)).size).toBeGreaterThan(10);
  expect(sceneFor(graph,graph.nodes.get('entity/编号 219')).nodes[0].name).toBe('编号 219');
  const point={x:0,y:0,z:1};
  const camera={...home,yaw:0,pitch:0};
  const front=transform(point,camera,800,500);
  const back=transform({...point,z:-1},camera,800,500);
  expect(front.perspective).toBeGreaterThan(back.perspective);
  expect(transform(point,{...camera,yaw:Math.PI/2},800,500).x).toBeGreaterThan(front.x);
});

it('separates the selected term and library in the reset view without flattening their depth',()=>{
  const entities=Array.from({length:12},(_,i)=>'节点 '+i);
  const graph=buildGraph(base,files.slice(0,1),[{...parts[0],chunks:[{index:0,entities,keywords:[]}]}]);
  const selected=graph.terms[0];
  const scene=sceneFor(graph,selected);
  const width=558,height=600;
  const fitted=fitHome(scene.nodes,width,height,selected.id);
  const points=fitted.map(n=>transform(n,home,width,height));
  expect(points[0]).toMatchObject({x:width/2,y:height/2});
  expect(fitted[1].id).toBe(base.id);
  expect(Math.hypot(points[1].x-points[0].x,points[1].y-points[0].y)).toBeGreaterThan(55);
  for (const [i,node] of fitted.entries()) {
    const original=scene.nodes.find(n=>n.id===node.id)!;
    expect(points[i].z).toBeCloseTo(transform(original,home,width,height).z);
    for (const before of points.slice(0,i))
      expect(Math.hypot(points[i].x-before.x,points[i].y-before.y)).toBeGreaterThan(25);
  }
});

it('spreads tied terms across documents without dropping cross-document links',()=>{
  const entities=Array.from({length:21},(_,i)=>'门店 '+i);
  const graph=buildGraph(base,files,files.map(doc=>({
    id:doc.id,chunkRevision:'cr1',chunks:[{index:0,entities,keywords:[]}],
  })));
  const scene=sceneFor(graph);
  for (const doc of files) {
    expect(scene.nodes.filter(n=>n.anchorId===doc.id)).toHaveLength(3);
    expect(scene.links.filter(link=>link.from===doc.id)).toHaveLength(entities.length);
  }
});

it('limits parallel reads, retries only incomplete files and drops mismatched revisions',async()=>{
  let inflight=0,peak=0;
  const read=vi.mocked(api);
  read.mockImplementation(async path=>{
    peak=Math.max(peak,++inflight);
    await Promise.resolve();
    inflight--;
    if (path?.includes(files[1].id)) throw new Error('network');
    const id=String(path).split('/').at(-2);
    return {id,chunkRevision:id===files[2].id?'cr0':'cr1',chunks:[]};
  });
  const controller=new AbortController();
  const result=await loadSources(base.id,files,controller.signal,new Map());
  expect(peak).toBe(4);
  expect([...result.failed.keys()]).toEqual([files[1].id,files[2].id]);
  read.mockClear();
  await loadSources(base.id,files,controller.signal,result.sources);
  expect(read).toHaveBeenCalledTimes(2);
  read.mockClear().mockImplementation(async()=>{controller.abort();return {};});
  await expect(loadSources(base.id,files,controller.signal,new Map())).rejects.toMatchObject({name:'AbortError'});
  expect(read).toHaveBeenCalledTimes(1);
});
