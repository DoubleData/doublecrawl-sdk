import { readFileSync } from 'node:fs';
import { defineConfig } from 'tsup';

const { version } = JSON.parse(readFileSync('package.json', 'utf8')) as { version: string };

export default defineConfig({
  entry: ['src/index.ts'],
  format: ['esm', 'cjs'],
  // Page.headers is the global Headers type, which comes from @types/node.
  dts: { banner: '/// <reference types="node" />' },
  clean: true,
  target: 'node18',
  define: { __VERSION__: JSON.stringify(version) },
});
