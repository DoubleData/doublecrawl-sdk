import { existsSync, readFileSync } from 'node:fs';

const dir = new URL('../../../contract/', import.meta.url);

/** Whether the repository's shared `contract/` directory is next to the package; tests that need it skip when not. */
export const hasContract = existsSync(dir);

if (!hasContract) {
  console.warn(`contract tests skipped: ${dir.pathname} not found (it is only in the source repository)`);
}

/** Parses a JSON file of `contract/`, such as `fixtures.json` or `billing/balance.json`. */
export function readContract<T>(path: string): T {
  return JSON.parse(readFileSync(new URL(path, dir), 'utf8')) as T;
}
