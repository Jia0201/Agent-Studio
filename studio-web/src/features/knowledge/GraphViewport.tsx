import { useEffect, useId, useMemo, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import { Hand, Minus, Orbit, Plus, Scan } from 'lucide-react';
import { Button, Tooltip } from '@/shared/ui';
import { fitHome, home, names, nodeRadius, transform, type Camera, type GraphNode, type Scene } from './graphScene';

const palette = {
  base:['#36445f','#1b2437','#7384a2'], document:['#4b83de','#3465bd','#90bef5'],
  entity:['#23a493','#178174','#74d4c1'], keyword:['#e2a34b','#d28a30','#ffd894'],
};
const limitZoom = (v:number) => Math.max(.45,Math.min(5,v));
type Location = {x:number;y:number};
type Label = Location & {name:string;width:number};
type Dot = Location & {id:string; radius:number; name:string; kind:GraphNode['kind']};

// Place the highest-priority labels first. Never cover another node to fit a label.
function labels(dots:Dot[], width:number, height:number, active?:string) {
  const placed = new Map<string,Label>();
  const rank = (node:Dot) => node.id===active ? Infinity : node.radius;
  for (const dot of [...dots].sort((a,b) => rank(b)-rank(a))) {
    const chars = Array.from(dot.name);
    const limit = dot.kind==='document' || dot.id===active ? 15 : 9;
    const name = chars.length > limit ? chars.slice(0,limit).join('')+'…' : dot.name;
    const w = Array.from(name).reduce((px,c) => px+(/^[\x00-\x7f]$/.test(c)?7.6:13),4);
    const pad = dot.radius+5;
    for (const [x,y] of [[dot.x-w/2,dot.y+pad+7],[dot.x-w/2,dot.y-pad-7],
      [dot.x+pad,dot.y],[dot.x-pad-w,dot.y]]) {
      if (x<5 || y<10 || x+w>width-5 || y>height-10) continue;
      if ([...placed.values()].some(item => Math.abs(item.y-y)<20 && item.x+item.width+8>x && x+w+8>item.x)) continue;
      if (dots.some(other => other.id!==dot.id && Math.abs(other.y-y)<other.radius+9 &&
        other.x+other.radius>x && other.x-other.radius<x+w)) continue;
      placed.set(dot.id,{name,x,y,width:w});
      break;
    }
  }
  return placed;
}

type Props={scene:Scene; selected?:string; onPick:(id:string)=>void};
export default function GraphViewport({scene,selected,onPick}:Props) {
  const prefix = useId().replace(/:/g,'');
  const surface = useRef<SVGSVGElement>(null);
  const [size,resize] = useState({width:880,height:550});
  const [hover,point] = useState('');
  const [camera,move] = useState(home);
  const [pan,toggle] = useState(false);
  const [moving,drag] = useState(false);
  const pointers = useRef(new Map<number,Location>());
  const gesture = useRef<{start:Location; pan:boolean; drag:boolean; id?:string} | null>(null);
  useEffect(() => {
    const svg = surface.current!;
    const observer = new ResizeObserver(([entry]) => {
      if (entry.contentRect.width && entry.contentRect.height)
        resize({width:entry.contentRect.width,height:entry.contentRect.height});
    });
    observer.observe(svg);
    function wheel(event:WheelEvent) {
      if (event.ctrlKey || event.metaKey) return;
      event.preventDefault();
      const bounds = svg.getBoundingClientRect();
      const offsetX = event.clientX-bounds.left-bounds.width/2;
      const offsetY = event.clientY-bounds.top-bounds.height/2;
      move(old => {
        const zoom = limitZoom(old.zoom*Math.exp(-event.deltaY*(event.deltaMode===1 ? .035 : .0018)));
        return {...old,zoom,dx:offsetX-(offsetX-old.dx)*zoom/old.zoom,dy:offsetY-(offsetY-old.dy)*zoom/old.zoom};
      });
    }
    svg.addEventListener('wheel',wheel,{passive:false});
    return () => { observer.disconnect(); svg.removeEventListener('wheel',wheel); };
  },[]);
  function update(patch:Partial<Camera>) {move(old => ({...old,...patch}));}
  function adjust(step:number) {move(old => ({...old,zoom:limitZoom(old.zoom*step)}));}
  function start(e:PointerEvent<SVGSVGElement>) {
    if (e.button!==0 && e.button!==1) return;
    const pos={x:e.clientX,y:e.clientY};
    pointers.current.set(e.pointerId,pos);
    e.currentTarget.setPointerCapture?.(e.pointerId);
    const id=(e.target as Element).closest('[data-node]')?.getAttribute('data-node') ?? undefined;
    gesture.current={start:pos,pan:pan||e.shiftKey||e.button===1,drag:pointers.current.size>1,id};
  }
  function orbit(e:PointerEvent<SVGSVGElement>) {
    const state=gesture.current;
    const prev=pointers.current.get(e.pointerId);
    if (!state || !prev) return;
    const curr={x:e.clientX,y:e.clientY};
    if (!state.drag && Math.hypot(curr.x-state.start.x,curr.y-state.start.y)<4) return;
    state.drag=true;
    drag(true);
    point('');
    pointers.current.set(e.pointerId,curr);
    const other=[...pointers.current.values()].find(p=>p!==curr);
    if (other) {
      const before=Math.hypot(prev.x-other.x,prev.y-other.y);
      if (before>2) adjust(Math.hypot(curr.x-other.x,curr.y-other.y)/before);
    } else {
      const dx=curr.x-prev.x, dy=curr.y-prev.y;
      move(old => state.pan ? {...old,dx:old.dx+dx,dy:old.dy+dy} :
        {...old,yaw:old.yaw+dx*.008,pitch:old.pitch-dy*.008});
    }
  }
  function stop(e:PointerEvent<SVGSVGElement>) {
    pointers.current.delete(e.pointerId);
    if (pointers.current.size) return;
    const state=gesture.current;
    gesture.current=null;
    drag(false);
    point('');
    if (!state?.drag && state?.id && e.type==='pointerup') onPick(state.id);
  }
  function keys(e:KeyboardEvent<SVGSVGElement>) {
    const x=e.key==='ArrowLeft'?-1:e.key==='ArrowRight'?1:0;
    const y=e.key==='ArrowUp'?-1:e.key==='ArrowDown'?1:0;
    if (x||y) update(pan||e.shiftKey ? {dx:camera.dx+24*x,dy:camera.dy+24*y} :
        {yaw:camera.yaw+.16*x,pitch:camera.pitch-.16*y});
    else if (e.key==='-' || e.key==='+' || e.key==='=') adjust(e.key==='-' ? .8 : 1.25);
    else if (e.key==='Home') move(home);
    else return;
    e.preventDefault();
  }
  const {width,height}=size;
  const active=hover || selected;
  const fitted=useMemo(()=>fitHome(scene.nodes,width,height,selected),[scene.nodes,width,height,selected]);
  const dots=fitted.map(node=>{
    const pt=transform(node,camera,width,height);
    const radius=nodeRadius(node,selected)*pt.perspective*Math.pow(camera.zoom,.42);
    return {id:node.id,name:node.name,kind:node.kind,...pt,radius};
  }).sort((a,b)=>a.z-b.z);
  const byId=new Map(dots.map(item=>[item.id,item]));
  const nearby=new Set([active]);
  if (hover) {
    for (const edge of scene.links) {
      if (edge.from===hover) nearby.add(edge.to);
      if (edge.to===hover) nearby.add(edge.from);
    }
  }
  const layout=labels(dots,width,height,active);
  const tools=[
    {label:'旋转',Icon:Orbit,run:()=>toggle(false),checked:!pan},
    {label:'平移',Icon:Hand,run:()=>toggle(true),checked:pan},
    {label:'缩小',Icon:Minus,run:()=>adjust(.8),disabled:camera.zoom<=.45},
    {label:'放大',Icon:Plus,run:()=>adjust(1.25),disabled:camera.zoom>=5},
    {label:'复位视角',Icon:Scan,run:()=>{move(home);toggle(false);}},
  ];
  return <div className="kg-viewport">
    <svg ref={surface} className="kg-scene" tabIndex={0} role="group" aria-label="三维知识图谱，方向键旋转，按住 Shift 平移，加减键缩放"
      data-moving={moving} data-pan={pan} onPointerDown={start} onPointerMove={orbit} onKeyDown={keys}
      onPointerUp={stop} onPointerCancel={stop} onLostPointerCapture={stop}>
      <defs>
        {Object.entries(palette).map(([key,[main,dark,light]])=>
          <radialGradient key={key} id={prefix+key} cx=".32" cy=".24" r=".81">
            <stop stopColor={light}/><stop offset=".52" stopColor={main}/><stop offset="1" stopColor={dark}/>
          </radialGradient>)}
      </defs>
      <g pointerEvents="none">
        {scene.links.map(edge=>{
          const a=byId.get(edge.from)!, b=byId.get(edge.to)!;
          const over=hover && (a.id===hover || b.id===hover);
          return <line key={JSON.stringify([a.id,b.id])} x1={a.x} y1={a.y} x2={b.x} y2={b.y}
            stroke={over ? palette[b.kind][0] : edge.shared?'#7b89ac':'#9fadc4'}
            strokeWidth={over?1.7:a.kind==='base'?1.45:1}
            strokeDasharray={edge.shared?'4 4':undefined}
            opacity={over ? .95 : hover ? .12 : .46+.13*(a.z+b.z)}/>;
        })}
      </g>
      {dots.map(dot=>{
        const main=dot.id===active || dot.kind==='base';
        const show=!hover || nearby.has(dot.id);
        const box=layout.get(dot.id);
        return <g key={dot.id} data-node={dot.id} className="kg-dot" role="button" tabIndex={0}
          aria-label={names[dot.kind]+' '+dot.name} aria-pressed={dot.id===selected}
          onPointerEnter={e=>{if(!gesture.current && e.pointerType!=='touch') point(dot.id);}}
          onPointerLeave={()=>point('')} onFocus={()=>point(dot.id)} onBlur={()=>point('')}
          onClick={e=>{if (!e.detail) onPick(dot.id);}}
          onKeyDown={e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();onPick(dot.id);}}}
          opacity={!show ? .29 : main ? 1 : Math.min(1,.87+.17*dot.z)}>
          <title>{dot.name}</title>
          <circle cx={dot.x} cy={dot.y} r={Math.max(dot.radius+4,12)} fill="transparent"/>
          {(main || dot.kind==='document') && <circle cx={dot.x} cy={dot.y} r={dot.radius+(main?7:4)}
            fill={palette[dot.kind][0]} fillOpacity=".12" stroke={palette[dot.kind][0]} strokeOpacity=".25"/>}
          <circle cx={dot.x} cy={dot.y} r={dot.radius} fill={'url(#'+prefix+dot.kind+')'} stroke="white" strokeWidth="1.3"/>
          {box && <text x={box.x+box.width/2} y={box.y} textAnchor="middle" dominantBaseline="central"
            fontWeight={main||dot.kind==='document'?600:450} fontSize={main?13:12} fill={main?'#131923':'#273448'}
            stroke="white" strokeWidth={4} paintOrder="stroke" strokeLinejoin="round">{box.name}</text>}
        </g>;
      })}
    </svg>
    <div className="kg-controls" role="group" aria-label="图谱视角">
      {tools.map(({label,Icon,run,checked,disabled})=><Tooltip key={label} content={label}>
        <Button size="icon" variant="ghost" aria-label={label} aria-pressed={checked} onClick={run} disabled={disabled}><Icon/></Button>
      </Tooltip>)}
    </div>
  </div>;
}
