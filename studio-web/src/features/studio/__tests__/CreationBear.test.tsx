import { describe, expect, it } from 'vitest';
import { cubPose } from '../builder/cubMotion';

describe('首页小熊沿输入框往返', () => {
  it('在两端趴稳后挥爪，起身走动前收回爪子', () => {
    for (const start of [0, 10]) {
      expect(cubPose(start, 124).wave).toBe(0);
      expect(cubPose(start + .6, 124)).toMatchObject({ wave: 1, turn: 0, rise: 0 });
      expect(cubPose(start + .5, 124).wag).toBeGreaterThan(0);
      expect(cubPose(start + .7, 124).wag).toBeLessThan(0);
      for (const t of [1.6, 2.5, 5, 9.5]) {
        expect(cubPose(start + t, 124)).toMatchObject({ wave: 0, wag: expect.closeTo(0) });
      }
    }
  });

  it.each([65, 124, 153])('路程 %i 时先转向再走，停稳后再趴下', distance => {
    let previous = cubPose(0, distance);
    for (let i = 1; i <= 400; i++) {
      const pose = cubPose(i / 20, distance);
      const delta = pose.x - previous.x;
      if (Math.abs(delta) > 0.001) {
        expect(pose.turn).toBe(1);
        expect(pose.rise).toBe(1);
        expect(pose.returning).toBe(delta < 0);
      }
      expect(Math.abs(delta)).toBeLessThan(distance * .014);
      previous = pose;
    }
    expect(cubPose(10, distance)).toMatchObject({x:distance, turn:0, rise:0});
    expect(previous).toEqual(cubPose(0, distance));
  });

  it('匀速时交替抬脚，支撑脚在边框上的落点保持固定', () => {
    const distance = 152;
    for (const start of [0, 10]) {
      const planted = new Set<string>();
      for (let i = 0; i < 200; i++) {
        const time = start + 4 + i / 100;
        const a = cubPose(time, distance);
        const b = cubPose(time + .01, distance);
        expect(Math.max(a.near.y, a.far.y)).toBe(108);
        for (const foot of ['near', 'far'] as const) {
          if (a[foot].y < 108 || b[foot].y < 108) continue;
          const heading = a.returning ? -1 : 1;
          expect(a.x + heading * a[foot].x).toBeCloseTo(b.x + heading * b[foot].x, 6);
          planted.add(foot);
        }
      }
      expect(planted.size).toBe(2);
    }
  });
});
