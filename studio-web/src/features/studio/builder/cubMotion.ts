// Positions are in the bear's 88-unit SVG coordinate system, with the rim at y=66.
const tau = Math.PI * 2;
function smooth(x: number) {
  const t = Math.max(0, Math.min(1, x));
  return t * t * (3 - 2 * t);
}

// A short acceleration at either end, with constant walking speed between them.
function progress(t: number) {
  const ramp = 0.14;
  const start = Math.min(t, 1 - t);
  const distance = start < ramp ? start * start / (2 * ramp) : start - ramp / 2;
  return t < .5 ? distance / (1 - ramp) : 1 - distance / (1 - ramp);
}

export function cubPose(seconds: number, distance: number) {
  const returning = seconds % 20 >= 10;
  const t = seconds % 10;
  const edge = Math.min(t, 10 - t);
  const turn = smooth((edge - 1.55) / .95);
  // Greet the user while both paws are still on the ledge.
  const wave = smooth((t - .16) / .34) * smooth((1.55 - t) / .34);
  const rise = smooth((edge - 1.95) / .85);
  const walk = progress(Math.max(0, Math.min(1, (t - 2.8) / 4.4)));
  const pace = smooth((edge - 2.8) / .55);
  const strides = Math.max(2, Math.round(distance / 38));
  const cycle = walk * strides;
  const angle = cycle * tau;
  // During stance the foot travels backwards by exactly the body's advance.
  // Only the returning foot lifts, slowing again before it meets the ledge.
  const foot = (side: number) => {
    const phase = (cycle + (side < 0 ? 0 : .5)) % 1;
    const swing = Math.max(0, phase * 2 - 1);
    const step = (.25 - phase + smooth(swing)) * distance / strides;
    return {
      x: 44 + side * (13 - 8 * rise) + step * pace,
      y: 108 - 7 * Math.sin(swing * Math.PI) ** 2 * pace,
    };
  };
  const swing = Math.cos(angle) * pace;
  return {
    returning, turn, rise, swing, wave,
    wag: wave * Math.sin((t - .35) * tau * 2),
    x: (returning ? 1 - walk : walk) * distance,
    lift: -48 * rise + 4 * Math.sin(Math.PI * smooth((edge - 1.3) / .8)),
    bob: -2.8 * Math.sin(angle) ** 2 * pace - (1 - rise) * (1 - Math.cos(t * Math.PI)),
    near: foot(-1), far: foot(1),
  };
}
