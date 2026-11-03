import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

test('the historical deployment entry is disabled before any network or database command', () => {
  const entry = readFileSync(new URL('../../deploy-ai-studio.sh', import.meta.url), 'utf8');
  assert.match(entry, /LEGACY_DEPLOYMENT_DISABLED/);
  assert.match(entry, /exit 64/);
  assert.doesNotMatch(entry, /\b(?:ssh|scp|curl|pnpm|git fetch)\b/);
});

test('current local startup instructions use the relocated application directory', () => {
  for (const name of ['README.md', 'docs/PROMPTS-ACCOUNT.md']) {
    const source = readFileSync(new URL(`../../studio/${name}`, import.meta.url), 'utf8');
    assert.doesNotMatch(source, /cd \/Users\/ahs\/project\/Agents\/AI-Studio\/studio\b/);
  }
});
