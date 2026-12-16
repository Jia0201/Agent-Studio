import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve, dirname, relative } from 'node:path';

const root = resolve(import.meta.dirname, '..');

function collectSources(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) =>
    entry.isDirectory()
      ? collectSources(resolve(directory, entry.name))
      : /\.(?:ts|tsx)$/.test(entry.name)
        ? [resolve(directory, entry.name)]
        : []
  );
}

test('frontend relative imports stay inside its own independently built project', () => {
  for (const file of collectSources(resolve(root, 'src'))) {
    const content = readFileSync(file, 'utf8');
    for (const match of content.matchAll(
      /(?:from\s*|import\s*\()(['"])([^'"]+)\1/g
    )) {
      const specifier = match[2];
      if (!specifier.startsWith('.')) continue;
      const target = relative(root, resolve(dirname(file), specifier));
      assert.ok(
        !target.startsWith('..'),
        `${relative(root, file)} imports external business source ${specifier}`
      );
    }
  }
});

test('shared layer does not depend on feature modules', () => {
  const sharedDir = resolve(root, 'src/shared');
  for (const file of collectSources(sharedDir)) {
    const content = readFileSync(file, 'utf8');
    assert.doesNotMatch(
      content,
      /from\s*['"]@\/features\//,
      `${relative(root, file)} in src/shared must not import from @/features`
    );
  }
});

test('routing uses History API paths via react-router without hash URLs', () => {
  for (const file of collectSources(resolve(root, 'src'))) {
    if (file.endsWith('boundaries.test.ts')) continue;
    const content = readFileSync(file, 'utf8');
    assert.doesNotMatch(
      content,
      /['"`]#(?:\/|P\d+|agent\b)/,
      `${relative(root, file)} still contains a hash URL`
    );
    assert.doesNotMatch(
      content,
      /\blocation\.hash\b|\bhashchange\b/,
      `${relative(root, file)} still references location.hash or hashchange`
    );
  }
});

test('full workbench remains the default; Java validation has a separate document', () => {
  assert.match(
    readFileSync(resolve(root, 'index.html'), 'utf8'),
    /src="\/src\/entries\/workbench\/main\.tsx"/
  );
  assert.match(
    readFileSync(resolve(root, 'java.html'), 'utf8'),
    /src="\/src\/entries\/java\/main\.tsx"/
  );
});
