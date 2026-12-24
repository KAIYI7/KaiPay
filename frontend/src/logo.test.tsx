import { existsSync, readFileSync } from 'node:fs';
import { expect, it } from 'vitest';

// A missing icon breaks no build: index.html pointed to a file that did not exist.
it('has a file for the browser tab icon', () => {
  const icon = readFileSync('index.html', 'utf8').match(/<link rel="icon"[^>]* href="\/([^"]+)"/)?.[1];
  expect(icon).toBe('logo.svg');
  expect(existsSync(`public/${icon}`)).toBe(true);
});
