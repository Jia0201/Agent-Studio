import type { Base, Doc } from './api';

export type GraphSource = {
  id:string;
  chunkRevision:string;
  chunks:{index:number; entities:string[]; keywords:string[]}[];
};
type Kind = 'base' | 'document' | 'entity' | 'keyword';
export const names = { base:'知识库', document:'文档', entity:'实体', keyword:'关键词' };
export const normalize = (text:string) => text.normalize('NFKC').trim().toLowerCase();

export type GraphNode = {
  id:string; name:string; kind:Kind;
  // Store pointers into authorized documents, never retain passage text here.
  occurrences:Map<string,number[]>; count:number;
};
export type Point = {x:number; y:number; z:number};
export type Link = {from:string; to:string; shared?:number};
export type Scene = {nodes:(GraphNode & Point & {anchorId?:string})[]; links:Link[]};
type Reference = {index:number; terms:string[]};

function makeNode(id:string, kind:Kind, name:string):GraphNode {
  return {id, kind, name, occurrences:new Map(), count:0};
}

export function buildGraph(base:Base, documents:Doc[], sources:GraphSource[]) {
  const root = makeNode(base.id,'base',base.name);
  const docs = new Map(documents.map(doc => [doc.id,doc]));
  const nodes = new Map([[root.id,root]]);
  const files = documents.map(doc => makeNode(doc.id,'document',doc.name));
  const chunks = new Map<string,Reference[]>();
  for (const file of files) nodes.set(file.id,file);
  for (const source of sources) {
    const doc = docs.get(source.id);
    if (!doc || (doc.chunkRevision && source.chunkRevision !== doc.chunkRevision)) continue;
    const file = nodes.get(doc.id)!;
    const refs:Reference[] = [];
    chunks.set(doc.id,refs);
    for (const chunk of source.chunks) {
      const terms = new Set<string>();
      for (const kind of ['entity','keyword'] as const) {
        for (const term of (kind === 'entity' ? chunk.entities : chunk.keywords) ?? []) {
          const label = normalize(term);
          const id = kind + '/' + label;
          if (!label || terms.has(id)) continue;
          terms.add(id);
          const node = nodes.get(id) ?? makeNode(id,kind,term.trim());
          const rows = node.occurrences.get(doc.id) ?? [];
          rows.push(chunk.index);
          node.occurrences.set(doc.id,rows);
          node.count++;
          nodes.set(id,node);
        }
      }
      if (terms.size) {
        refs.push({index:chunk.index,terms:[...terms]});
        file.count++;
      }
    }
  }
  const terms = [...nodes.values()].filter(node => node.kind === 'entity' || node.kind === 'keyword')
    .sort((a,b) => b.count-a.count || b.occurrences.size-a.occurrences.size);
  return {root, docs, files, terms, nodes, chunks};
}
export type Graph = ReturnType<typeof buildGraph>;

// Compute only the chosen neighborhood. Two terms are adjacent only if at least one
// authorized chunk actually contains both, even when labels occur in the same file.
export function neighbors(graph:Graph, node?:GraphNode) {
  const counts = new Map<string,number>();
  if (!node || node.kind === 'base') return counts;
  const doc = node.kind === 'document';
  for (const id of doc ? [node.id] : node.occurrences.keys()) {
    for (const chunk of graph.chunks.get(id) ?? []) {
      if (!doc && !chunk.terms.includes(node.id)) continue;
      for (const key of chunk.terms) {
        if (key !== node.id) counts.set(key,(counts.get(key) ?? 0)+1);
      }
    }
  }
  return new Map([...counts].sort((a,b) => b[1]-a[1]));
}

// A spherical Fibonacci sequence avoids latitude clumping. Keep an even spread of
// projected positions for the first view while giving each cluster real depth.
function sphere(index:number, size:number, offset:number):Point {
  const z = 1-2*(index+.5)/size;
  const radial = Math.sqrt(1-z*z);
  const angle = index*2.3999632297+offset;
  return {x:Math.cos(angle)*radial, y:Math.sin(angle)*radial, z};
}

function cloud(items:GraphNode[], central:GraphNode):Scene['nodes'] {
  const placed:Scene['nodes'] = [{...central,x:0,y:0,z:0}];
  const docs = items.filter(n => n.kind === 'document');
  const anchorById = new Map<string,Point>();
  const focusDoc = central.kind === 'document';
  const radius = docs.length === 1 ? .48 : docs.length < 5 ? .64 : .72;
  docs.forEach((doc,i) => {
    const direction = sphere(i,docs.length,Math.PI*1.18);
    const anchor = {x:radius*direction.x, y:radius*direction.y, z:radius*direction.z};
    placed.push({...doc,...anchor});
    anchorById.set(doc.id,anchor);
  });
  const groups = new Map<string,GraphNode[]>();
  for (const node of items) {
    if (node.kind === 'document') continue;
    let key = '';
    if (central.kind === 'base' && node.kind !== 'base') {
      let count = 0;
      for (const [doc,rows] of node.occurrences) {
        if (!anchorById.has(doc)) continue;
        // For equally strong associations, spread terms across their documents.
        const lessCrowded=(groups.get(doc)?.length ?? 0)<(groups.get(key)?.length ?? 0);
        if (rows.length>count || (rows.length===count && lessCrowded)) {key=doc; count=rows.length;}
      }
    }
    if (!groups.has(key)) groups.set(key,[]);
    groups.get(key)!.push(node);
  }
  let offset = .45;
  for (const [key,group] of groups) {
    const anchor = anchorById.get(key);
    const spread = !anchor || docs.length === 1 ? .88 : docs.length < 5 ? .46 : .34;
    const pull = docs.length === 1 ? .24 : 1;
    group.forEach((node,i) => {
      const unit = sphere(i,group.length,offset);
      const r = spread*(.78+.22*(i%4)/3);
      placed.push({...node,anchorId:key || undefined,
        x:(anchor?.x ?? 0)*pull+r*unit.x, y:(anchor?.y ?? 0)*pull+r*unit.y,
        z:(anchor?.z ?? 0)*pull+r*unit.z});
    });
    offset += 1.45;
  }
  if (focusDoc && items.length === 1) placed[1].x = .65;
  return placed;
}

export function sceneFor(graph:Graph, focused?:GraphNode, linked = neighbors(graph,focused), limit=92):Scene {
  const central = focused ?? graph.root;
  const overview = central.kind === 'base';
  const isDocument = central.kind === 'document';
  const files = isDocument ? [central] : (overview ? graph.files :
    [...central.occurrences.keys()].map(id => graph.nodes.get(id)!))
    .slice(0,graph.terms.length ? Math.floor(limit/3) : limit-1);
  const shown = new Set(files.map(file => file.id));
  const budget = Math.max(0,limit-1-files.length-(overview || isDocument ? 0 : 1));
  const selected:GraphNode[] = [];
  if (overview) {
    // Round-robin keeps a smaller document represented beside much denser ones.
    const lists = files.map(file => {
      const counts = new Map<string, number>();
      for (const chunk of graph.chunks.get(file.id) ?? [])
        for (const term of chunk.terms) counts.set(term,(counts.get(term) ?? 0)+1);
      return [...counts].sort((a,b) => b[1]-a[1]).slice(0,budget);
    });
    const terms = new Set<string>();
    for (let i=0; i<budget && terms.size<budget; i++) {
      for (const list of lists) {
        if (list[i]) terms.add(list[i][0]);
        if (terms.size >= budget) break;
      }
    }
    for (const key of terms) selected.push(graph.nodes.get(key)!);
  } else {
    for (const key of linked.keys()) {
      selected.push(graph.nodes.get(key)!);
      if (selected.length >= budget) break;
    }
  }
  const links:Link[] = files.map(file => ({from:graph.root.id,to:file.id}));
  for (const node of selected) {
    if (overview) {
      for (const file of node.occurrences.keys()) {
        if (shown.has(file)) links.push({from:file,to:node.id});
      }
    } else links.push({from:central.id,to:node.id,...(!isDocument && {shared:linked.get(node.id)})});
  }
  const items = [...files,graph.root,...selected].filter(n => n.id!==central.id);
  if (!overview && !isDocument) {
    for (const file of files) links.push({from:file.id,to:central.id});
  }
  return {nodes:cloud(items,central),links};
}

export type Camera = {yaw:number; pitch:number; zoom:number; dx:number; dy:number};
export const home:Camera = {yaw:-.28,pitch:.18,zoom:1,dx:0,dy:0};
export function nodeRadius(node:GraphNode, total:number, selected?:string) {
  // Let a sparse graph breathe without making large clusters harder to read.
  const extra=Math.max(0,Math.min(4,(56-total)/10));
  if (node.id===selected) return 16+extra;
  if (node.kind==='base') return 17+extra;
  if (node.kind==='document') return 11+extra;
  return 5+extra+Math.min(5,Math.log2(1+node.count));
}

// Fit once in the home camera plane, then map the correction back to world XYZ
// at the same depth. Orbiting and panning always use those fixed 3D coordinates.
export function fitHome(nodes:Scene['nodes'],width:number,height:number,selected?:string) {
  const size = Math.min(width*.45,height*.43);
  if (!size) return nodes;
  const placed:{x:number;y:number;r:number}[] = [];
  const priority = (node:GraphNode) => node.id===selected ? 0 : node.kind==='base' ? 1 : node.kind==='document' ? 2 : 3;
  return [...nodes].sort((a,b)=>priority(a)-priority(b)).map(node=>{
    const pt=transform(node,home,width,height);
    const r=Math.max(13,nodeRadius(node,nodes.length,selected)*pt.perspective+(priority(node)<2 ? 12 : 5));
    // Use spare space on wide and tall screens without changing depth.
    const originX=width/2+(pt.x-width/2)*Math.min(1.32,width*.45/size);
    const originY=height/2+(pt.y-height/2)*Math.min(1.32,height*.43/size);
    let x=originX, y=originY;
    const fits=(x:number,y:number)=>x>=r && y>=r && x<=width-r && y<=height-r &&
      placed.every(p=>(x-p.x)**2+(y-p.y)**2 >= (r+p.r)**2);
    if (!fits(x,y)) {
      // Prefer the smallest displacement, starting radially away from the focus.
      const direction=Math.atan2(y-height/2,x-width/2);
      search: for (let offset=5;offset<=100;offset+=5) {
        for (let i=0;i<16;i++) {
          const angle=direction+i*Math.PI/8;
          const a=originX+Math.cos(angle)*offset, b=originY+Math.sin(angle)*offset;
          if (fits(a,b)) { x=a; y=b; break search; }
        }
      }
    }
    placed.push({x,y,r});
    const dx=(x-pt.x)/(pt.perspective*size);
    const dy=(y-pt.y)/(pt.perspective*size);
    const depth=-dy*Math.sin(home.pitch);
    return {...node,
      x:node.x+dx*Math.cos(home.yaw)-depth*Math.sin(home.yaw),
      y:node.y+dy*Math.cos(home.pitch),
      z:node.z+dx*Math.sin(home.yaw)+depth*Math.cos(home.yaw),
    };
  });
}

export function transform(point:Point, camera:Camera, width:number, height:number) {
  const {yaw,pitch,zoom,dx,dy} = camera;
  const x = point.x*Math.cos(yaw) + point.z*Math.sin(yaw);
  const depth = point.z*Math.cos(yaw) - point.x*Math.sin(yaw);
  const y = point.y*Math.cos(pitch) - depth*Math.sin(pitch);
  const z = point.y*Math.sin(pitch) + depth*Math.cos(pitch);
  const perspective = 3.1/(3.1-z);
  const size = Math.min(width*.45,height*.43)*zoom*perspective;
  return {x:width/2+dx+x*size, y:height/2+dy+y*size, z, perspective};
}
