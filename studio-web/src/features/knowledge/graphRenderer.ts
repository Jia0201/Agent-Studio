import { fitHome, nodeRadius, transform, type Camera, type Scene } from './graphScene';

export const edgeStyles = ['branch','leaf','context','shared','highlight','highlight-shared'] as const;
type EdgeStyle = typeof edgeStyles[number];
type Position = { x:number; y:number; scale:number };
export type Positions = Map<string,{x:number; y:number; radius:number}>;

type LabelBox = { x:number; y:number; width:number };
type Dot = Position & {
  id:string; radius:number; width:number; xy:string;
  element:SVGGElement; symbol:SVGGElement; text:SVGTextElement;
};

// Labels keep their local offsets throughout a gesture. Only resolve collisions
// when the camera stops, in focus/document/term priority order.
function placeLabels(dots:Dot[], width:number, height:number) {
  const placed:LabelBox[] = [];
  for (const dot of dots) {
    const w = dot.width;
    const pad = dot.radius*dot.scale+5;
    let visible = false;
    for (const [x,y] of [[dot.x-w/2,dot.y+pad+7],[dot.x-w/2,dot.y-pad-7],
      [dot.x+pad,dot.y],[dot.x-pad-w,dot.y]]) {
      if (x<5 || y<10 || x+w>width-5 || y>height-10) continue;
      if (placed.some(item=>Math.abs(item.y-y)<20 && item.x+item.width+8>x && x+w+8>item.x)) continue;
      if (dots.some(other=>other!==dot && Math.abs(other.y-y)<other.radius*other.scale+9 &&
        other.x+other.radius*other.scale>x && other.x-other.radius*other.scale<x+w)) continue;
      placed.push({x,y,width:w});
      dot.text.setAttribute('x',String(x+w/2-dot.x));
      dot.text.setAttribute('y',String(y-dot.y));
      visible = true;
      break;
    }
    dot.text.style.visibility = visible ? 'visible' : 'hidden';
  }
}

// React owns the accessible node tree. Only the renderer writes SVG geometry;
// pointer events never reconcile a component per node or per relationship.
export function graphRenderer(svg:SVGSVGElement, scene:Scene, selected?:string) {
  const edges = svg.querySelector<SVGGElement>('.kg-links')!;
  const paths = edges.querySelectorAll('path');
  const elements = new Map(Array.from(svg.querySelectorAll<SVGGElement>('[data-node]'),
    group=>[group.dataset.node!,group]));
  const byId = new Map<string,Dot>();
  for (const node of scene.nodes) {
    const element = elements.get(node.id)!;
    const text = element.querySelector('text')!;
    byId.set(node.id,{
      id:node.id, element, text, symbol:element.querySelector<SVGGElement>('.kg-symbol')!,
      width:text.getComputedTextLength()+4, radius:nodeRadius(node,scene.nodes.length,selected), x:0,y:0,scale:0,xy:'',
    });
  }
  const dots = [...byId.values()].sort((a,b)=>a.id===selected ? -1 : b.id===selected ? 1 : b.radius-a.radius);
  const anchors=new Map(scene.nodes.map(n=>[n.id,n.anchorId]));
  const root=scene.nodes.find(n=>n.kind==='base');
  const dense=scene.links.length>scene.nodes.length*3;
  const links = scene.links.map(link=>({
    a:byId.get(link.from)!, b:byId.get(link.to)!,
    style:link.shared ? 'shared' : root?.id===link.from ? 'branch' :
      dense && anchors.get(link.to) && anchors.get(link.to)!==link.from ? 'context' : 'leaf',
  } as const));
  const primary=dense ? links.filter(link=>link.style!=='context') : links;
  let width=0, height=0;
  let points=scene.nodes;
  let hover='';
  function resize() {
    const w=svg.clientWidth, h=svg.clientHeight;
    if (!w || !h || (w===width && h===height)) return false;
    width=w;
    height=h;
    points=fitHome(scene.nodes,w,h,selected);
    return true;
  }
  function drawLinks(settled=true) {
    const groups:Record<EdgeStyle,string>={branch:'',leaf:'',context:'',shared:'',highlight:'','highlight-shared':''};
    // Dense cross-document links return on the first frame at rest.
    for (const {a,b,style} of settled ? links : primary) {
      const over=hover && (a.id===hover || b.id===hover);
      const key=over ? (style==='shared' ? 'highlight-shared' : 'highlight') : style;
      groups[key]+='M'+a.xy+'L'+b.xy;
    }
    edgeStyles.forEach((style,i)=>paths[i].setAttribute('d',groups[style]));
  }
  function highlight(id:string, redraw=true) {
    if (id===hover) return;
    hover=id;
    const nearby=new Set([id]);
    if (id) {
      for (const {a,b} of links) {
        if (a.id===id) nearby.add(b.id);
        if (b.id===id) nearby.add(a.id);
      }
    }
    svg.classList.toggle('kg-highlighting',!!id);
    if (id) edges.dataset.kind=byId.get(id)?.element.dataset.kind;
    else delete edges.dataset.kind;
    for (const dot of dots) {
      dot.element.classList.toggle('kg-dim',!!id && !nearby.has(dot.id));
      dot.element.classList.toggle('kg-over',id===dot.id);
    }
    if (redraw) drawLinks();
  }
  function draw(camera:Camera, settled:boolean, from?:Positions, progress=1) {
    const zoom=Math.pow(camera.zoom,.42);
    for (const point of points) {
      const dot=byId.get(point.id)!;
      const pt=transform(point,camera,width,height);
      const start=from?.get(point.id);
      const x=start ? start.x+(pt.x-start.x)*progress : pt.x;
      const y=start ? start.y+(pt.y-start.y)*progress : pt.y;
      const scale=pt.perspective*zoom;
      dot.x=Math.round(x*10)/10;
      dot.y=Math.round(y*10)/10;
      dot.xy=dot.x+' '+dot.y;
      const previous=start ? start.radius/dot.radius : scale;
      const next=Math.round((previous+(scale-previous)*progress)*1000)/1000;
      dot.element.setAttribute('transform','translate('+dot.xy+')');
      dot.element.setAttribute('opacity',Math.min(1,Math.max(.64,.94+pt.z*.34)).toFixed(2));
      if (next!==dot.scale) dot.symbol.setAttribute('transform','scale('+next+')');
      dot.scale=next;
    }
    drawLinks(settled);
    if (settled) placeLabels(dots,width,height);
  }
  function snapshot():Positions {
    return new Map(dots.map(({id,x,y,radius,scale})=>[id,{x,y,radius:radius*scale}]));
  }
  return {resize,draw,highlight,snapshot};
}
