import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { a2uiLicenses } from '../typescript/a2ui-licenses.ts';

const apache = 'Apache License\nVersion 2.0, January 2004\nEND OF TERMS AND CONDITIONS\nAdditional attribution';
const renderer = { name: '@a2ui/react', version: '1.0.3', identifier: 'Apache-2.0', text: apache };
const core = { ...renderer, name: '@a2ui/web_core', version: '2.0.1' };
const zod = { name: 'zod', version: '3.1.0', identifier: 'MIT', text: 'Copyright schema authors' };

function render(packages, kind = 'a2ui') {
  const manifest = a2uiLicenses.config().build.license.fileName;
  const bundle = { [manifest]: { type: 'asset', source: JSON.stringify(packages) } };
  const files = [];
  a2uiLicenses.generateBundle.handler.call({ emitFile: file => files.push(file) }, {}, bundle);
  assert.equal(bundle[manifest], undefined);
  assert.deepEqual(files.map(file => file.fileName), ['assets/a2ui-licenses.txt', 'assets/client-licenses.txt']);
  return files.find(file => file.fileName === `assets/${kind}-licenses.txt`).source;
}

test('card builds retain bundled versions, source attribution and distinct upstream terms', () => {
  const output = render([
    renderer, core, zod, { ...zod, version: '4.0.2' },
    { ...zod, name: 'clsx', text: 'Copyright another author' },
    { ...zod, name: 'unrelated' },
  ]);
  assert.match(output, /@a2ui\/react@1\.0\.3.*Apache-2\.0/);
  assert.match(output, /@a2ui\/web_core@2\.0\.1/);
  assert.match(output, /Copyright 2024 Google LLC/);
  assert.match(output, /zod@3\.1\.0/);
  assert.match(output, /zod@4\.0\.2/);
  assert.equal(output.split(apache).length, 2);
  assert.equal(output.split(zod.text).length, 2);
  assert.match(output, /Copyright another author/);
  assert.doesNotMatch(output, /unrelated/);
});

test('client notices keep PDF.js and only reuse reviewed sibling terms for the pinned packages', () => {
  const dialog = {name: '@radix-ui/react-dialog', version: '1.1.15', identifier: 'MIT',
    text: 'Copyright (c) 2022 WorkOS\nPermission is hereby granted'};
  const context = {name: '@radix-ui/react-context', version: '1.1.2', identifier: 'MIT'};
  const scroll = {name: 'react-remove-scroll', version: '2.7.2', identifier: 'MIT',
    text: 'Copyright (c) 2017 Anton Korzunov\nPermission is hereby granted'};
  const bar = {name: 'react-remove-scroll-bar', version: '2.3.8', identifier: 'MIT'};
  const packages = [renderer, core, { ...core, name: 'pdfjs-dist', version: '6.2.108' },
    { name: '@agent-studio/contracts' }, context, dialog, scroll, bar];
  const output = render(packages, 'client');
  for (const name of ['NOTICE', 'LICENSE']) {
    const original = readFileSync(new URL(`../../${name}`, import.meta.url), 'utf8');
    assert.ok(original.trim() && output.includes(original), `Missing project ${name}`);
  }
  assert.match(output, /pdfjs-dist@6\.2\.108/);
  assert.match(output, /@radix-ui\/react-context@1\.1\.2/);
  assert.match(output, /react-remove-scroll-bar@2\.3\.8/);
  assert.match(output, /2022 WorkOS/);
  assert.match(output, /Anton Korzunov/);
  assert.doesNotMatch(output, /@agent-studio|@a2ui/);
  assert.throws(() => render([...packages, { ...bar, version: '2.3.9' }]), /react-remove-scroll-bar/);
  assert.throws(() => render([renderer, core, context]), /react-context/);
});

test('missing core packages and incomplete card license data stop the build', () => {
  assert.throws(() => render([renderer]), /@a2ui\/web_core/);
  assert.throws(() => render([core]), /@a2ui\/react/);
  const incomplete = { ...renderer, version: '1.0.4', text: 'Apache-2.0' };
  assert.throws(() => render([renderer, incomplete, core]), /@a2ui\/react/);
  for (const field of ['version', 'identifier', 'text']) {
    assert.throws(() => render([renderer, core, { ...zod, [field]: ' ' }]), /zod/);
  }
});
