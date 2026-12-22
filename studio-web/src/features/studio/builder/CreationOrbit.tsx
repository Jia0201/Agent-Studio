import { memo, useEffect, useRef } from 'react';
import './CreationOrbit.css';

const turn = Math.PI * 2;
const period = 24_000;
const segments = 120;
const points = Array.from({ length: segments + 1 }, (_, i) => {
  const angle = turn * i / segments;
  return { x: Math.cos(angle), y: Math.sin(angle), wave: angle * 3 };
});

// Sweep from the rim of the composer into the rotating band. The ribbon
// fades out at both ends so it can cross behind the orbit as it turns.
function drawRibbon(ctx: CanvasRenderingContext2D, phase: number, length: number, scale: number) {
  const ink = ctx.createLinearGradient(0, 0, length, 0);
  ink.addColorStop(0, '#40c7eb00');
  ink.addColorStop(0.35, '#29bde1');
  ink.addColorStop(0.73, '#3484f6');
  ink.addColorStop(1, '#7666f500');
  ctx.strokeStyle = ctx.fillStyle = ink;
  ctx.lineWidth = 0.75;
  for (let i = 0; i <= 20; i++) {
    const lane = i / 10 - 1;
    const head = (i * 0.37 + 3 * phase / turn) % 1;
    const y = (t: number) => {
      const twist = t * 8 - phase * 2;
      // Keep the start of the wave below the centered subtitle.
      const arch = Math.sin(Math.PI * t) * Math.min(1, t * length / 190);
      return scale * arch * (12 * Math.sin(twist) - 27 * t +
        lane * (23 * Math.cos(twist * 0.5 + t * 4) + 8));
    };
    ctx.beginPath();
    for (let j = 0; j <= 72; j++) {
      const t = j / 72;
      const x = t * length;
      const v = y(t);
      ctx.lineTo(x, v);
      if (i % 4 === 0 && j % 2 === 0) {
        ctx.globalAlpha = 0.46;
        ctx.fillRect(x, v, 1.25, 1.25);
      }
    }
    ctx.globalAlpha = 0.15 + 0.13 * Math.abs(lane);
    ctx.stroke();
    if (i % 4 === 0) {
      for (const radius of [5, 1.7]) {
        ctx.globalAlpha = radius === 5 ? 0.1 : 0.9;
        ctx.beginPath();
        ctx.arc(head * length, y(head), radius, 0, turn);
        ctx.fill();
      }
    }
  }
}

// A second, tilted orbit behind the mesh. All markers share its 24 s clock.
function drawMarkers(ctx: CanvasRenderingContext2D, phase: number) {
  ctx.save();
  ctx.strokeStyle = '#528ff7';
  ctx.lineWidth = .85;
  ctx.globalAlpha = .23;
  ctx.beginPath();
  ctx.ellipse(0, 0, 108, 88, 0, 0, turn);
  ctx.stroke();
  ctx.beginPath();
  for (let i = 0; i < 72; i++) {
    const a = turn * i / 72 + phase;
    const n = i % 6 === 0 ? 6 : 2;
    ctx.moveTo(108 * Math.cos(a), 88 * Math.sin(a));
    ctx.lineTo((108 - n) * Math.cos(a), (88 - n) * Math.sin(a));
  }
  ctx.globalAlpha = .42;
  ctx.stroke();
  for (const angle of [phase - .5, phase + 2.8]) {
    const x = 108 * Math.cos(angle);
    const y = 88 * Math.sin(angle);
    ctx.globalAlpha = .68;
    ctx.beginPath();
    ctx.ellipse(0, 0, 108, 88, 0, angle - .44, angle);
    ctx.stroke();
    ctx.beginPath();
    ctx.arc(x, y, 3, 0, turn);
    ctx.fillStyle = '#438dff';
    ctx.fill();
    ctx.globalAlpha = .18;
    ctx.beginPath();
    ctx.arc(x, y, 7, 0, turn);
    ctx.fill();
  }
  ctx.restore();
}

// Both animations share the same clock and the same 24-second period.
function drawOrbit(ctx: CanvasRenderingContext2D, phase: number) {
  const tilt = 0.75 + 0.28 * Math.sin(phase);
  const cos = Math.cos(tilt);
  const sin = Math.sin(tilt);
  const ink = ctx.createLinearGradient(-70, -70, 70, 70);
  ink.addColorStop(0, '#15b6c2');
  ink.addColorStop(0.46, '#2682ef');
  ink.addColorStop(1, '#6259d7');
  ctx.fillStyle = ctx.strokeStyle = ink;
  ctx.lineWidth = 0.65;
  const lights = [];
  for (let i = 0; i <= 32; i++) {
    const offset = i / 16 - 1;
    const head = (i * 13 + 2 * segments * phase / turn) % segments;
    let prevX = 0;
    let prevY = 0;
    ctx.beginPath();
    for (let j = 0; j < points.length; j++) {
      const p = points[j];
      const twist = p.wave + phase * 2 + offset * 1.2;
      const radius = 72 + 20 * offset + 11 * Math.sin(twist);
      const height = 29 * Math.cos(twist) + 9 * Math.sin(phase + offset);
      const depth = radius * p.y * sin + height * cos;
      const x = radius * p.x;
      const y = radius * p.y * cos - height * sin;
      ctx.lineTo(x, y);
      if (i % 3 === 0 && j % 2 === 0) {
        const size = 1.25 + depth * 0.007;
        ctx.globalAlpha = 0.55 + depth * 0.003;
        ctx.fillRect(x - size / 2, y - size / 2, size, size);
      }
      if (i % 5 === 0 && j === Math.floor(head) + 1) {
        const t = head % 1;
        lights.push({ x: prevX + t * (x - prevX), y: prevY + t * (y - prevY) });
      }
      prevX = x;
      prevY = y;
    }
    ctx.globalAlpha = 0.16 + 0.14 * Math.abs(offset);
    ctx.stroke();
  }
  for (const { x, y } of lights) {
    for (const r of [6, 2]) {
      ctx.globalAlpha = r === 6 ? 0.12 : 0.9;
      ctx.beginPath();
      ctx.arc(x, y, r, 0, turn);
      ctx.fill();
    }
  }
}

export const CreationOrbit = memo(function CreationOrbit({ home = false }: { home?: boolean }) {
  const ref = useRef<HTMLCanvasElement>(null);
  useEffect(() => {
    if (typeof IntersectionObserver === 'undefined' || typeof ResizeObserver === 'undefined' ||
      typeof matchMedia !== 'function' || typeof requestAnimationFrame !== 'function') return;
    const canvas = ref.current;
    const ctx = canvas?.getContext('2d');
    if (!canvas || !ctx) return;
    const reduced = matchMedia('(prefers-reduced-motion: reduce)');
    let frame = 0;
    let visible = false;
    let last = 0;
    let elapsed = 0;
    let width = 0;
    let height = 0;
    const draw = () => {
      const phase = elapsed / period * turn;
      const scale = Math.min(0.9, width / 540);
      const cx = width - 119 * scale;
      ctx.clearRect(0, 0, width, height);
      ctx.save();
      ctx.translate(0, height * 0.44);
      drawRibbon(ctx, phase, cx, scale);
      ctx.translate(cx, 32 * scale - 12);
      ctx.scale(scale, scale);
      ctx.rotate(-0.46);
      if (home) drawMarkers(ctx, phase);
      drawOrbit(ctx, phase);
      ctx.restore();
    };
    const tick = (now: number) => {
      if (now - last >= 1000 / 30) {
        elapsed = (elapsed + (last ? now - last : 0)) % period;
        last = now;
        draw();
      }
      frame = requestAnimationFrame(tick);
    };
    const sync = () => {
      cancelAnimationFrame(frame);
      last = 0;
      if (!visible || document.hidden || canvas.clientWidth < 48) return;
      width = canvas.clientWidth;
      height = canvas.clientHeight;
      const density = Math.min(window.devicePixelRatio, 2);
      canvas.width = Math.round(width * density);
      canvas.height = Math.round(height * density);
      ctx.scale(density, density);
      draw();
      if (!reduced.matches && !canvas.closest('.studio-reduced-motion')) frame = requestAnimationFrame(tick);
    };
    const intersection = new IntersectionObserver(([entry]) => {
      visible = entry.isIntersecting;
      sync();
    });
    const resize = new ResizeObserver(sync);
    intersection.observe(canvas);
    resize.observe(canvas);
    reduced.addEventListener('change', sync);
    document.addEventListener('visibilitychange', sync);
    return () => {
      cancelAnimationFrame(frame);
      intersection.disconnect();
      resize.disconnect();
      reduced.removeEventListener('change', sync);
      document.removeEventListener('visibilitychange', sync);
    };
  }, [home]);
  return <canvas className="creation-orbit" data-home={home || undefined} ref={ref} aria-hidden="true" />;
});
