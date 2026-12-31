import { readFileSync } from 'node:fs';

// Split actual bundled modules into card notices and the rest of this client.
// Vite supplies their installed versions and original LICENSE text, including
// embedded third-party notices. The Google attribution is in A2UI source headers.
const rendererPackages = new Set([
  '@preact/signals-core', 'clsx', 'lit', 'lit-element', 'lit-html',
  'react', 'react-dom', 'scheduler', 'validate-color', 'zod', 'zod-to-json-schema',
]);
const manifest = 'a2ui-license-input.json';
const required = ['@a2ui/react', '@a2ui/web_core'];

type License = { name: string; version?: string; identifier?: string; text?: string };

// Package gitHead matches github.com/radix-ui/primitives at fcef0668a5c827e5a4baac405474d75680f9a4eb.
const radixWithSharedLicense = new Set([
  '@radix-ui/number@1.1.1', '@radix-ui/react-compose-refs@1.1.2', '@radix-ui/react-context@1.1.2',
  '@radix-ui/react-direction@1.1.1', '@radix-ui/react-id@1.1.1', '@radix-ui/react-use-callback-ref@1.1.1',
  '@radix-ui/react-use-escape-keydown@1.1.1', '@radix-ui/react-use-layout-effect@1.1.1',
  '@radix-ui/react-use-previous@1.1.1', '@radix-ui/react-use-size@1.1.1',
]);

function bundledText(entry: License, entries: License[]) {
  if (entry.text?.trim() || entry.identifier !== 'MIT') return entry.text;
  const { name, version } = entry;
  const sibling = radixWithSharedLicense.has(`${name}@${version}`)
    ? { name: '@radix-ui/react-dialog', version: '1.1.15', author: '2022 WorkOS' }
    : name === 'react-remove-scroll-bar' && version === '2.3.8'
      ? { name: 'react-remove-scroll', version: '2.7.2', author: 'Anton Korzunov' }
      : undefined;
  if (!sibling) return;
  const terms = entries.find(other => other.name === sibling.name && other.version === sibling.version &&
    other.identifier === 'MIT' && other.text?.includes(sibling.author) &&
    other.text.includes('Permission is hereby granted'))?.text;
  // The bar package declares its author and MIT in package.json but ships no LICENSE.
  // Attribute that author and use the MIT grant from the same author's companion package.
  if (terms && name === 'react-remove-scroll-bar') {
    return `MIT License\n\nAuthor: Anton Korzunov (react-remove-scroll-bar@2.3.8)\n\n${terms.slice(terms.indexOf('Permission is hereby granted'))}`;
  }
  return terms;
}

function notices(entries: License[], cards: boolean) {
  const index = cards ? ['A2UI card renderer and dependencies', 'A2UI: Copyright 2024 Google LLC', '']
    : ['Other bundled dependencies', 'See also a2ui-licenses.txt.', ''];
  const sections = new Map<string, number>();
  const missing = new Set(cards ? required : []);
  for (const entry of entries) {
    const { name, version, identifier } = entry;
    const renderer = name.startsWith('@a2ui/') || name.startsWith('@lit/') || rendererPackages.has(name);
    if (name === '@agent-studio/contracts' || renderer !== cards) continue;
    const text = bundledText(entry, entries);
    if (!version?.trim() || version === '0.0.0' || !identifier?.trim() || !text?.trim()) {
      throw new Error(`Incomplete license metadata for ${name}`);
    }
    if (required.includes(name) && (identifier !== 'Apache-2.0' || !text.includes('END OF TERMS AND CONDITIONS'))) {
      throw new Error(`Review the upstream Apache license for ${name}`);
    }
    missing.delete(name);
    if (!sections.has(text)) sections.set(text, sections.size + 1);
    index.push(`[${sections.get(text)}] ${name}@${version} (${identifier})`);
  }
  if (missing.size) throw new Error(`Missing card licenses for ${[...missing].join(', ')}`);

  for (const [text, id] of sections) index.push('', `[${id}]`, '', text);
  return index.join('\n') + '\n';
}

// Keep this shared build hook independent of either client's Vite installation.
type Asset = { type: 'asset'; fileName: string; source: string };
type Bundle = Record<string, { type: string; source?: string | Uint8Array }>;

export const a2uiLicenses = {
  name: 'studio-a2ui-licenses',
  apply: 'build',
  config: () => ({ build: { license: { fileName: manifest } } }),
  generateBundle: {
    order: 'post',
    handler(this: { emitFile(asset: Asset): string }, _options: unknown, bundle: Bundle) {
      const input = bundle[manifest];
      if (input?.type !== 'asset' || input.source == null) throw new Error('Missing Vite license manifest');
      const json = typeof input.source === 'string' ? input.source : new TextDecoder().decode(input.source);
      const entries: License[] = JSON.parse(json);
      const source = notices(entries, true);
      const rest = [
        readFileSync(new URL('../../NOTICE', import.meta.url), 'utf8'),
        readFileSync(new URL('../../LICENSE', import.meta.url), 'utf8'),
        notices(entries, false),
      ].join('\n');
      delete bundle[manifest];
      this.emitFile({ type: 'asset', fileName: 'assets/a2ui-licenses.txt', source });
      this.emitFile({ type: 'asset', fileName: 'assets/client-licenses.txt', source: rest });
    },
  },
} as const;
