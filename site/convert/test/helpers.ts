import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

export const FIXTURES = path.join(path.dirname(fileURLToPath(import.meta.url)), 'fixtures');
/** UPDATE_FIXTURES=1 npm test rewrites the expected files from the current output: review the diff. */
export const UPDATE = process.env.UPDATE_FIXTURES === '1';

export function tempDir(): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'llm4s-convert-'));
}

export function listFiles(dir: string, base = dir): string[] {
  if (!fs.existsSync(dir)) return [];
  return fs
    .readdirSync(dir, { withFileTypes: true })
    .flatMap((e) => (e.isDirectory() ? listFiles(path.join(dir, e.name), base) : [path.relative(base, path.join(dir, e.name))]))
    .sort();
}

/** Compares `actual` with the expected file, or writes it when updating. */
export function assertFixture(expectedFile: string, actual: string): void {
  if (UPDATE) {
    fs.mkdirSync(path.dirname(expectedFile), { recursive: true });
    fs.writeFileSync(expectedFile, actual);
    return;
  }
  assert.ok(fs.existsSync(expectedFile), `missing expected file ${expectedFile} (UPDATE_FIXTURES=1 writes it)`);
  assert.equal(actual, fs.readFileSync(expectedFile, 'utf8'), `differs from ${path.relative(FIXTURES, expectedFile)}`);
}

/** Pairs `<name>.md` with `<name>.expected.md` in a fixtures folder. */
export function fixturePairs(folder: string): Array<{ name: string; input: string; expectedFile: string }> {
  const dir = path.join(FIXTURES, folder);
  return fs
    .readdirSync(dir)
    .filter((f) => f.endsWith('.md') && !f.endsWith('.expected.md'))
    .sort()
    .map((f) => ({
      name: f.replace(/\.md$/, ''),
      input: fs.readFileSync(path.join(dir, f), 'utf8'),
      expectedFile: path.join(dir, f.replace(/\.md$/, '.expected.md')),
    }));
}
