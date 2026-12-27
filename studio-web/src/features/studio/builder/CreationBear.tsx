import { memo, useEffect, useId, useRef, useState } from 'react';
import { CubFace, CubPalette, CubPaw, CubScarf } from './HomeCub';
import { cubPose } from './cubMotion';
import './CreationBear.css';

export const CreationBear = memo(function CreationBear({ home = false, maxTravel = 108 }: { home?: boolean; maxTravel?: number }) {
  const ref = useRef<HTMLButtonElement>(null);
  const headRef = useRef<SVGGElement>(null);
  const id = useId();
  const [pat, setPat] = useState(0);

  useEffect(() => {
    if (!home || !pat) return;
    const timer = window.setTimeout(() => setPat(0), 1300);
    return () => window.clearTimeout(timer);
  }, [home, pat]);

  useEffect(() => {
    const bear = ref.current;
    const hero = bear?.closest<HTMLElement>('.ab-hero');
    const head = headRef.current;
    if (!bear || !head || !hero || typeof matchMedia !== 'function' ||
      typeof requestAnimationFrame !== 'function') return;
    const reduced = matchMedia('(prefers-reduced-motion: reduce)');
    let visible = true;
    let frame = 0;
    let last = 0;
    let elapsed = 0;
    let scale = 1;
    let distance = 0;
    let returning = false;
    const measure = () => {
      const width = hero.clientWidth;
      if (!width || !bear.offsetWidth) return;
      scale = bear.offsetWidth / 88;
      const travel = width <= 560 ? Math.min(72, width * .18) : Math.min(108, width / 2 - 242);
      distance = Math.min(maxTravel, travel) / scale;
    };
    const paint = (seconds: number) => {
      const pose = cubPose(seconds, distance);
      returning = pose.returning;
      bear.style.transform = 'translateX(' + pose.x * scale + 'px)';
      const css = bear.style;
      css.setProperty('--heading', returning ? '-1' : '1');
      css.setProperty('--turn', String(pose.turn));
      if (home) {
        css.setProperty('--wave', String(pose.wave));
        css.setProperty('--wag', String(pose.wag));
      }
      css.setProperty('--rise', String(pose.rise));
      css.setProperty('--lift', pose.lift + 'px');
      css.setProperty('--bob', pose.bob + 'px');
      css.setProperty('--swing', String(pose.swing));
      css.setProperty('--near-x', pose.near.x + 'px');
      css.setProperty('--near-y', pose.near.y + 'px');
      css.setProperty('--far-x', pose.far.x + 'px');
      css.setProperty('--far-y', pose.far.y + 'px');
    };
    const tick = (now: number) => {
      if (last) elapsed = (elapsed + Math.min(64, now - last)) % 20_000;
      last = now;
      paint(elapsed / 1000);
      frame = requestAnimationFrame(tick);
    };
    const reset = () => {
      bear.style.setProperty('--look-x', '0');
      bear.style.setProperty('--look-y', '0');
    };
    const follow = (event: PointerEvent) => {
      if (event.pointerType === 'touch') return;
      const box = head.getBoundingClientRect();
      const dx = event.clientX - box.left - box.width / 2;
      const dy = event.clientY - box.top - box.height / 2;
      const length = Math.max(55, Math.hypot(dx, dy));
      bear.style.setProperty('--look-x', String((returning ? -dx : dx) / length));
      bear.style.setProperty('--look-y', String(dy / length));
    };
    const sync = () => {
      cancelAnimationFrame(frame);
      last = 0;
      const still = reduced.matches || !!hero.closest('.studio-reduced-motion');
      const paused = !visible || document.hidden || still;
      bear.toggleAttribute('data-paused', paused);
      if (paused) {
        hero.removeEventListener('pointermove', follow);
        reset();
        if (still) {
          elapsed = 0;
          paint(0);
        }
      } else {
        hero.addEventListener('pointermove', follow);
        const interacting = bear.matches(':focus-visible') || (matchMedia('(hover: hover)').matches && bear.matches(':hover'));
        if (!interacting) frame = requestAnimationFrame(tick);
      }
    };
    measure();
    const resize = typeof ResizeObserver !== 'undefined' && new ResizeObserver(measure);
    if (resize) resize.observe(hero);
    const events = ['pointerenter', 'pointerleave', 'focus', 'blur'];
    events.forEach(name => bear.addEventListener(name, sync));
    const observer = typeof IntersectionObserver !== 'undefined' && new IntersectionObserver(([entry]) => {
      visible = entry.isIntersecting;
      sync();
    });
    if (observer) observer.observe(bear);
    sync();
    hero.addEventListener('pointerleave', reset);
    reduced.addEventListener('change', sync);
    document.addEventListener('visibilitychange', sync);
    return () => {
      if (observer) observer.disconnect();
      if (resize) resize.disconnect();
      events.forEach(name => bear.removeEventListener(name, sync));
      cancelAnimationFrame(frame);
      hero.removeEventListener('pointermove', follow);
      hero.removeEventListener('pointerleave', reset);
      reduced.removeEventListener('change', sync);
      document.removeEventListener('visibilitychange', sync);
    };
  }, [home, maxTravel]);

  const fur = 'url(#' + id + '-fur)';
  const farPaw = <g className="cub-paw cub-paw-far">
    {home ? <CubPaw /> : <>
      <ellipse cx="67" cy="65" rx="10" ry="8.3"/>
      <path d="M64 69.5v3m6-3v3" stroke="#ab653d" strokeWidth="1.4" strokeLinecap="round"/>
    </>}
  </g>;
  return <button type="button" className="creation-bear" data-home={home || undefined}
    data-happy={home && pat ? true : undefined} ref={ref} aria-label="摸摸小熊"
    onMouseDown={event => event.preventDefault()} onClick={() => setPat(n => n + 1)}>
    <svg viewBox="0 0 88 66" aria-hidden="true" fill={fur} stroke={home ? 'none' : '#8d5234'} strokeWidth={1.8} strokeLinejoin="round">
      <defs>
        {home ? <CubPalette id={id} /> : <>
          <radialGradient id={id + '-fur'} cx=".43" cy=".32" r=".68">
            <stop stopColor="#ffe0aa" />
            <stop offset=".65" stopColor="#edac70" />
            <stop offset="1" stopColor="#c77a4b" />
          </radialGradient>
          <linearGradient id={id + '-ear'} x2="0" y2="1">
            <stop stopColor="#c97554" /><stop offset="1" stopColor="#ffbd9a" />
          </linearGradient>
        </>}
        <clipPath id={id + '-ledge'}><rect x="-8" y="-88" width="104" height="154"/></clipPath>
      </defs>
      <ellipse cx="44" cy="66" rx="33" ry="2.2" fill="#784320" opacity=".13" stroke="none"/>
      {farPaw}
      <g clipPath={'url(#' + id + '-ledge)'}>
        <g className="cub-lift">
          {['far', 'near'].map(side => <g className={'cub-foot cub-foot-' + side} key={side}
            fill={home && side === 'far' ? 'url(#' + id + '-far-foot)' : undefined}>
            <path d="M-8 -14Q0 -18 7 -14L8 -6C14 -5 15 3 9 5Q0 8 -7 5Q-12 3 -8 -14Z"/>
            {!home && <path d="M5 2v3m4-4v3" stroke="#af693d" strokeWidth="1.2" strokeLinecap="round"/>}
          </g>)}
          <g className="cub-bob">
            <circle className="cub-tail" cx="18" cy="92" r="7.5"/>
            <path d="M21 87Q23 63 44 63Q65 63 67 87Q69 105 44 105T21 87Z"/>
            <ellipse className="cub-belly" cx="44" cy="91" rx="13" ry="11" fill="#fff0cb" stroke="none"/>
            {home ? <CubScarf id={id} /> : <>
              <path className="cub-scarf" d="M24 72L9 76L16 80L9 85Q22 87 30 76Z" fill="#55abef" stroke="#346da4"/>
              <path d="M21 69Q44 78 67 69L63 78L55 80L60 89L50 88L46 81Q29 81 22 77Z"
                fill="#55abef" stroke="#346da4"/>
              <path d="M51 76l1.4 3 3 1.3-3 1.3-1.4 3-1.4-3-3-1.3 3-1.3Z" stroke="none" fill="white"/>
            </>}
            <g className="cub-head" ref={headRef}>
              {home ? <CubFace id={id}/> : <ClassicFace id={id}/>}
            </g>
          </g>
          {pat > 0 && <path key={pat} className="cub-heart" fill="#fa6376" stroke="white" strokeWidth="1.8"
            d="M44 5C33 -2 32 -11 39 -11Q42 -11 44 -8Q46 -11 49 -11C56 -11 55 -2 44 5Z" />}
        </g>
      </g>
      {/* When peeking, the far paw grips the front of the rim too. */}
      {home && <g opacity="calc(1 - var(--rise))">{farPaw}</g>}
      <g className="cub-paw cub-paw-near">
        {home ? <CubPaw wave /> : <>
          <ellipse cx="21" cy="65" rx="10" ry="8.3"/>
          <path d="M18 69.5v3m6-3v3" stroke="#ab653d" strokeWidth="1.4" strokeLinecap="round"/>
        </>}
      </g>
    </svg>
  </button>;
});

function ClassicFace({id}: {id: string}) {
  return <>
    {[17, 71].map(x => <g className="cub-ear" key={x}>
      <circle cx={x} cy="21" r="13.5"/>
      <circle cx={x} cy="22" r="8.4" stroke="none" fill={'url(#' + id + '-ear)'}/>
    </g>)}
    <path d="M8 52C8 32 20 15 37 14Q31 8 44 12Q54 5 50 13C69 16 80 32 80 52Q80 76 44 76T8 52Z"/>
    <path d="M20 31Q23 26 29 23" fill="none" stroke="#ffdfb0" strokeWidth="3.4" strokeLinecap="round"/>
    <g className="cub-face" stroke="none">
      <g className="cub-cheeks" fill="#fa887b">
        <ellipse cx="20" cy="52" rx="6.5" ry="3.4"/>
        <ellipse cx="68" cy="52" rx="6.5" ry="3.4"/>
      </g>
      <g className="cub-eyes" fill="#382421">
        {[27, 61].map(x => <g key={x}>
          <ellipse cx={x} cy="43" rx="4.2" ry="5.3"/>
          <circle cx={x - 1.1} cy="41.4" r="1.55" fill="#fff"/>
          <circle cx={x + 1.2} cy="45.4" r=".8" fill="#efbe9c"/>
        </g>)}
      </g>
      <g className="cub-muzzle">
        <path d="M30 56C30 49 38 45 44 45S58 49 58 56Q58 65 44 65T30 56Z" fill="#fff2d8"/>
        <path d="M39 51C38 47 50 47 49 51Q44 58 39 51Z" fill="#472b24"/>
        <path d="M44 54V56M38 56Q41 61 44 56Q47 61 50 56" stroke="#603923" strokeWidth="1.8" strokeLinecap="round" fill="none"/>
      </g>
    </g>
  </>;
}
