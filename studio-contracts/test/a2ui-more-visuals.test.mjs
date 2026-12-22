import test from 'node:test';
import assert from 'node:assert/strict';
import { a2uiThemeCssVars } from '../typescript/a2ui.ts';
import { artworkStyle, barLayout, bindCardVisual, cardArtwork, studioVisualSchema } from '../typescript/a2ui-visual.ts';

test('four original illustrations use only local vectors and validated colors', () => {
  const colors = { primaryColor: '#7327cd', accentColor: '#f6b345' };
  const images = new Set();
  for (const visual of ['calendar', 'ticket', 'profile', 'notice']) {
    const design = { ...colors, visual };
    const vars = artworkStyle(design, a2uiThemeCssVars(undefined, design));
    const art = vars['--sv-art'];
    assert.equal(art, cardArtwork(visual, colors.primaryColor, colors.accentColor));
    assert.match(art, /^url\("data:image\/svg\+xml,/);
    assert.match(decodeURIComponent(art), /viewBox="0 0 320 208"/);
    assert.notEqual(art, cardArtwork(visual, '#000022', '#ddeeff'));
    const unsafe = decodeURIComponent(cardArtwork(visual, 'url(unsafe)', '#ee0000"><script/>'));
    assert.doesNotMatch(unsafe, /unsafe|<script|<image|<foreignObject|href=/i);
    images.add(art);
  }
  assert.equal(images.size, 4);
  assert.equal(cardArtwork('constructor', '#112233', '#456789'), 'none');
});

test('progress and bars bind to real data, not background illustrations', () => {
  for (const visual of ['progress', 'bars']) {
    assert.equal(typeof bindCardVisual({visual}, {}), 'function');
    assert.equal(artworkStyle({visual}, {})['--sv-art'], undefined);
  }
  assert.equal(studioVisualSchema.safeParse({ steps: ['已提交', '已完成'], activeStep: 0 }).success, true);
  assert.equal(studioVisualSchema.safeParse({ steps: ['已提交', '已完成'], activeStep: 2 }).success, false);
  assert.equal(studioVisualSchema.safeParse({ series: [0, -4], captions: ['本期', '上期'] }).success, true);
  assert.equal(studioVisualSchema.safeParse({ series: [1, 2, 3], captions: ['本期', '上期'] }).success, false);
  assert.equal(studioVisualSchema.safeParse({ series: [-Infinity, 2] }).success, false);
});

test('mixed bars use proportional heights around the same zero line', () => {
  assert.deepEqual(barLayout([-3, 0, 1]), {
    baseline: 25,
    bars: [{ top: 25, height: 75 }, { top: 25, height: 0 }, { top: 0, height: 25 }],
  });
  assert.deepEqual(barLayout([2, 4]).bars, [{ top: 50, height: 50 }, { top: 0, height: 100 }]);
  assert.deepEqual(barLayout([-2, -4]).bars, [{ top: 0, height: 50 }, { top: 0, height: 100 }]);
  assert.deepEqual(barLayout([0, 0]).bars, [{ top: 50, height: 0 }, { top: 50, height: 0 }]);
  assert.deepEqual(barLayout([-Number.MAX_VALUE, Number.MAX_VALUE]).bars,
    [{ top: 50, height: 50 }, { top: 0, height: 50 }]);
});
