import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { expect, it } from 'vitest';

it('esm and cjs builds load', async () => {
  // A URL rather than a module path, so type-checking does not need a build.
  const esm = (await import(new URL('../dist/index.js', import.meta.url).href)) as Record<string, unknown>;
  const cjs = createRequire(import.meta.url)('../dist/index.cjs') as Record<string, unknown>;
  for (const mod of [esm, cjs]) {
    expect(typeof mod.DoubleCrawl).toBe('function');
    expect(typeof mod.Page).toBe('function');
    expect(typeof mod.ValidationError).toBe('function');
  }
});

it('every class the typings declare exists at runtime', async () => {
  const typings = readFileSync(new URL('../dist/index.d.ts', import.meta.url), 'utf8');
  const classes = [...typings.matchAll(/^declare (?:abstract )?class (\w+)/gm)].map(([, name]) => name!);
  const esm = (await import(new URL('../dist/index.js', import.meta.url).href)) as Record<string, unknown>;
  const cjs = createRequire(import.meta.url)('../dist/index.cjs') as Record<string, unknown>;
  expect(classes).toContain('DoubleCrawl');
  for (const name of classes) {
    expect(typeof esm[name], `${name} in ESM`).toBe('function');
    expect(typeof cjs[name], `${name} in CJS`).toBe('function');
  }
});
