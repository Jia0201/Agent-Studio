import { home, type Camera, type Scene } from './graphScene';
import { graphRenderer, type Positions } from './graphRenderer';

export type ViewState = { camera:Camera; overview:Camera; selected?:string; positions?:Positions };
export const limitZoom = (v:number) => Math.max(.45,Math.min(5,v));

function motionEnabled() {
  return document.documentElement.dataset.studioMotion!=='off' &&
    !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
}

export function graphCamera(svg:SVGSVGElement, scene:Scene, selected:string|undefined,
  state:ViewState, zoomLimit:(limit:number)=>void) {
  const view=graphRenderer(svg,scene,selected);
  const changed=state.selected!==selected;
  if (changed) {
    if (!state.selected) state.overview=state.camera;
    state.camera=selected ? home : state.overview;
    state.selected=selected;
  }
  let frame=0;
  let needsProjection=true;
  let idle=0;
  let moving=false;
  let hover='';
  let lastLimit:number|undefined;
  let transition:{from:Positions;start:number}|undefined;

  function paint(now:number) {
    frame=0;
    if (!needsProjection) {
      view.highlight(hover);
      return;
    }
    needsProjection=false;
    const t=transition ? Math.min(1,Math.max(0,now-transition.start)/180) : 1;
    if (t===1) {
      transition=undefined;
      delete svg.dataset.transition;
    }
    const settled=!moving && !transition;
    svg.classList.toggle('kg-interacting',!settled);
    view.highlight(settled ? hover : '',false);
    view.draw(state.camera,settled,transition?.from,1-(1-t)**3);
    const limit=state.camera.zoom<=.45 ? -1 : state.camera.zoom>=5 ? 1 : 0;
    if (lastLimit!==limit) { lastLimit=limit; zoomLimit(limit); }
    if (transition) schedule();
  }
  function schedule(project=true) {
    needsProjection ||= project;
    if (!frame) frame=requestAnimationFrame(paint);
  }
  function settle() {
    window.clearTimeout(idle);
    if (!moving) return;
    moving=false;
    schedule();
  }
  // Integrate every input delta, but project and paint at most once per frame.
  function move(camera:Camera, dragging=false) {
    transition=undefined;
    moving=true;
    state.camera=camera;
    window.clearTimeout(idle);
    if (!dragging) idle=window.setTimeout(settle,100);
    schedule();
  }
  function goTo(camera:Camera) {
    settle();
    transition=motionEnabled() ? {from:view.snapshot(),start:performance.now()} : undefined;
    state.camera=camera;
    schedule();
  }
  function highlight(id:string) {
    hover=id;
    if (!moving && !transition) schedule(false);
  }
  function wheel(event:WheelEvent) {
    if (event.ctrlKey || event.metaKey) return;
    event.preventDefault();
    const bounds=svg.getBoundingClientRect();
    const x=event.clientX-bounds.left-bounds.width/2, y=event.clientY-bounds.top-bounds.height/2;
    const old=state.camera;
    const zoom=limitZoom(old.zoom*Math.exp(-event.deltaY*(event.deltaMode===1 ? .035 : .0018)));
    if (old.zoom!==zoom) move({...old,zoom,dx:x-(x-old.dx)*zoom/old.zoom,dy:y-(y-old.dy)*zoom/old.zoom});
  }
  view.resize();
  if (changed && state.positions && motionEnabled()) {
    transition={from:state.positions,start:performance.now()};
    svg.dataset.transition='focus';
  }
  state.positions=undefined;
  paint(performance.now());
  const observer=new ResizeObserver(()=>{ if (view.resize()) schedule(); });
  observer.observe(svg);
  svg.addEventListener('wheel',wheel,{passive:false});
  function dispose() {
    observer.disconnect();
    svg.removeEventListener('wheel',wheel);
    cancelAnimationFrame(frame);
    window.clearTimeout(idle);
    state.positions=view.snapshot();
    view.highlight('',false);
  }
  return {move,goTo,highlight,settle,dispose};
}
