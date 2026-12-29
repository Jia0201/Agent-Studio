import { useId, useLayoutEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import { BookOpen, FileText, Hand, Minus, Orbit, Plus, Scan } from 'lucide-react';
import { Button, Tooltip } from '@/shared/ui';
import { home, names, nodeRadius, type Scene } from './graphScene';
import { graphCamera, limitZoom, type ViewState } from './graphCamera';
import { edgeStyles } from './graphRenderer';

type Location = {x:number;y:number};
type Props={scene:Scene; selected?:string; onPick:(id:string)=>void};

export default function GraphViewport({scene,selected,onPick}:Props) {
  const material=useId().replace(/:/g,'');
  const surface=useRef<SVGSVGElement>(null);
  const state=useRef<ViewState>({camera:home,overview:home});
  const view=useRef<ReturnType<typeof graphCamera> | null>(null);
  const [limit,setLimit]=useState(0);
  const [pan,toggle]=useState(false);
  const pointers=useRef(new Map<number,Location>());
  const gesture=useRef<{start:Location; pan:boolean; drag:boolean; id?:string} | null>(null);

  useLayoutEffect(()=>{
    const svg=surface.current!;
    const controller=graphCamera(svg,scene,selected,state.current,setLimit);
    view.current=controller;
    const active=pointers.current;
    return ()=>{
      controller.dispose();
      active.clear();
      gesture.current=null;
      delete svg.dataset.dragging;
      view.current=null;
    };
  },[scene,selected]);

  function adjust(step:number) {
    const old=state.current.camera;
    view.current?.goTo({...old,zoom:limitZoom(old.zoom*step)});
  }
  function start(e:PointerEvent<SVGSVGElement>) {
    if (e.button!==0 && e.button!==1) return;
    const pos={x:e.clientX,y:e.clientY};
    pointers.current.set(e.pointerId,pos);
    e.currentTarget.setPointerCapture?.(e.pointerId);
    const id=(e.target as Element).closest('[data-node]')?.getAttribute('data-node') ?? undefined;
    gesture.current={start:pos,pan:pan||e.shiftKey||e.button===1,drag:pointers.current.size>1,id};
  }
  function orbit(e:PointerEvent<SVGSVGElement>) {
    const action=gesture.current;
    const prev=pointers.current.get(e.pointerId);
    if (!action || !prev) return;
    const curr={x:e.clientX,y:e.clientY};
    if (!action.drag && Math.hypot(curr.x-action.start.x,curr.y-action.start.y)<4) return;
    if (!e.currentTarget.dataset.dragging) {
      e.currentTarget.dataset.dragging='true';
      view.current?.highlight('');
    }
    action.drag=true;
    pointers.current.set(e.pointerId,curr);
    const old=state.current.camera;
    const other=pointers.current.size>1 && [...pointers.current.values()].find(p=>p!==curr);
    if (other) {
      const before=Math.hypot(prev.x-other.x,prev.y-other.y);
      if (before>2) view.current?.move({...old,zoom:limitZoom(old.zoom*Math.hypot(curr.x-other.x,curr.y-other.y)/before)},true);
    } else {
      const dx=curr.x-prev.x, dy=curr.y-prev.y;
      view.current?.move(action.pan ? {...old,dx:old.dx+dx,dy:old.dy+dy} :
        {...old,yaw:old.yaw+dx*.008,pitch:old.pitch-dy*.008},true);
    }
  }
  function stop(e:PointerEvent<SVGSVGElement>) {
    if (!pointers.current.delete(e.pointerId) || pointers.current.size) return;
    const action=gesture.current;
    gesture.current=null;
    delete e.currentTarget.dataset.dragging;
    view.current?.settle();
    view.current?.highlight('');
    if (!action?.drag && action?.id && e.type==='pointerup') onPick(action.id);
  }
  function keys(e:KeyboardEvent<SVGSVGElement>) {
    const x=e.key==='ArrowLeft'?-1:e.key==='ArrowRight'?1:0;
    const y=e.key==='ArrowUp'?-1:e.key==='ArrowDown'?1:0;
    const camera=state.current.camera;
    if (x||y) view.current?.move(pan||e.shiftKey ?
      {...camera,dx:camera.dx+24*x,dy:camera.dy+24*y} :
      {...camera,yaw:camera.yaw+.16*x,pitch:camera.pitch-.16*y});
    else if (e.key==='-' || e.key==='+' || e.key==='=') adjust(e.key==='-' ? .8 : 1.25);
    else if (e.key==='Home') view.current?.goTo(home);
    else return;
    e.preventDefault();
  }
  const tools=[
    {label:'旋转',Icon:Orbit,run:()=>toggle(false),checked:!pan},
    {label:'平移',Icon:Hand,run:()=>toggle(true),checked:pan},
    {label:'缩小',Icon:Minus,run:()=>adjust(.8),disabled:limit===-1},
    {label:'放大',Icon:Plus,run:()=>adjust(1.25),disabled:limit===1},
    {label:'复位视角',Icon:Scan,run:()=>{view.current?.goTo(home);toggle(false);}},
  ];
  return <div className="kg-viewport">
    <svg ref={surface} className="kg-scene" tabIndex={0} role="group" aria-label="三维知识图谱，方向键旋转，按住 Shift 平移，加减键缩放"
      data-pan={pan} onPointerDown={start} onPointerMove={orbit} onKeyDown={keys}
      onPointerUp={stop} onPointerCancel={stop} onLostPointerCapture={stop}>
      <defs>
        {Object.keys(names).map(kind=><radialGradient key={kind} data-kind={kind} id={material+kind}
          cx=".42" cy=".38" r=".66" fx=".29" fy=".21">
          <stop offset="0" stopColor="var(--kg-light)"/>
          <stop offset=".38" stopColor="var(--kg-tone)"/>
          <stop offset=".86" stopColor="var(--kg-shade)"/>
          <stop offset="1" stopColor="var(--kg-tone)"/>
        </radialGradient>)}
        <radialGradient id={material+'shadow'}>
          <stop stopColor="var(--kg-base)" stopOpacity=".2"/>
          <stop offset="1" stopColor="var(--kg-base)" stopOpacity="0"/>
        </radialGradient>
      </defs>
      <g className="kg-links" pointerEvents="none">
        {edgeStyles.map(style=><path key={style} className={'kg-'+style}/>)}
      </g>
      {[...scene.nodes].reverse().map(dot=>{
        const radius=nodeRadius(dot,scene.nodes.length,selected);
        const main=dot.id===selected || dot.kind==='base';
        const Icon=dot.kind==='base' ? BookOpen : dot.kind==='document' ? FileText : null;
        const chars=Array.from(dot.name);
        const max=main || Icon ? 15 : 9;
        return <g key={dot.id} data-node={dot.id} data-kind={dot.kind} className="kg-dot" role="button" tabIndex={0}
          aria-label={names[dot.kind]+' '+dot.name} aria-pressed={dot.id===selected}
          onPointerEnter={e=>{if(!gesture.current && e.pointerType!=='touch') view.current?.highlight(dot.id);}}
          onPointerLeave={()=>view.current?.highlight('')} onFocus={()=>view.current?.highlight(dot.id)} onBlur={()=>view.current?.highlight('')}
          onClick={e=>{if (!e.detail) onPick(dot.id);}}
          onKeyDown={e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();onPick(dot.id);}}}>
          <title>{dot.name}</title>
          <g className="kg-symbol">
            <circle r={Math.max(radius+4,12)} fill="transparent"/>
            <ellipse cy={radius*.92} rx={radius*1.2} ry={radius*.38}
              fill={'url(#'+material+'shadow)'} pointerEvents="none"/>
            <circle className="kg-ring" r={radius+3}/>
            <circle className="kg-core" r={radius} fill={'url(#'+material+dot.kind+')'}/>
            {Icon && <Icon size={radius+2} x={-(radius+2)/2} y={-(radius+2)/2} pointerEvents="none" aria-hidden/>}
          </g>
          <text textAnchor="middle" dominantBaseline="central">{chars.length>max ? chars.slice(0,max).join('')+'…' : dot.name}</text>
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
