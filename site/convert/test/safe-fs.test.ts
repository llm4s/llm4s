// The converter and build.sh delete folders; no choice of --src, --out, --public or base may reach the source tree.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { convertSite, OWN_PUBLIC, UnsafePathsError } from '../src/convert.ts';
import { checkPaths, realResolve, safeDest, safeRemove, safeWrite } from '../src/safe-fs.ts';
import { FIXTURES, listFiles, tempDir } from './helpers.ts';

const CONVERT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'src');
const DOCS = path.join(FIXTURES, 'site', 'docs');

/** A copy of the fixture docs inside a fresh root, standing for uncommitted docs/. */
function workspace() {
  const root = tempDir();
  const src = path.join(root, 'docs');
  fs.cpSync(DOCS, src, { recursive: true });
  return { root, src, before: listFiles(src) };
}

const CASES: Array<[string, (w: { root: string; src: string }) => { out: string; publicDir: string; dataDir: string }]> = [
  ['out = src', (w) => ({ out: w.src, publicDir: path.join(w.root, 'public'), dataDir: path.join(w.root, 'data') })],
  ['out inside src', (w) => ({ out: path.join(w.src, 'guide'), publicDir: path.join(w.root, 'public'), dataDir: path.join(w.root, 'data') })],
  ['src inside out', (w) => ({ out: w.root + '/', publicDir: path.join(w.root, 'public'), dataDir: path.join(w.root, 'data') })],
  ['src inside out, out inside the root', (w) => ({ out: path.join(w.src, '..', 'docs', '..'), publicDir: path.join(w.root, 'p'), dataDir: path.join(w.root, 'd') })],
  ['public = out', (w) => ({ out: path.join(w.root, 'content'), publicDir: path.join(w.root, 'content'), dataDir: path.join(w.root, 'data') })],
  ['public = src', (w) => ({ out: path.join(w.root, 'content'), publicDir: w.src, dataDir: path.join(w.root, 'data') })],
  ['data inside out', (w) => ({ out: path.join(w.root, 'content'), publicDir: path.join(w.root, 'public'), dataDir: path.join(w.root, 'content', 'g') })],
  ['out outside the root', (w) => ({ out: path.join(w.root, '..', 'elsewhere'), publicDir: path.join(w.root, 'public'), dataDir: path.join(w.root, 'data') })],
];

for (const [name, folders] of CASES) {
  test(`a rejected run leaves every source file intact: ${name}`, () => {
    const w = workspace();
    const f = folders(w);
    assert.throws(
      () => convertSite({ root: w.root, src: w.src, ...f, base: '/next/', manifest: [] }),
      (e: unknown) => e instanceof UnsafePathsError && e.problems.length > 0,
    );
    // The command line refuses the same folders, before reading anything.
    const r = spawnSync(
      process.execPath,
      [path.join(CONVERT, 'cli.ts'), '--root', w.root, '--src', w.src, '--out', f.out, '--public', f.publicDir, '--data', f.dataDir, '--report-dir', path.join(w.root, 'reports')],
      { encoding: 'utf8' },
    );
    assert.equal(r.status, 2, r.stderr);
    assert.match(r.stderr, /unsafe folders, nothing done/);
    assert.deepEqual(listFiles(w.src), w.before);
    assert.ok(!fs.existsSync(path.join(w.root, 'reports')));
  });
}

test('safe folders pass, and a symbolic link into the source counts as the source', () => {
  const w = workspace();
  assert.deepEqual(checkPaths(w.root, w.src, { out: path.join(w.root, 'content'), public: path.join(w.root, 'public'), data: path.join(w.root, 'data') }), []);
  fs.symlinkSync(w.src, path.join(w.root, 'link'));
  assert.match(checkPaths(w.root, w.src, { out: path.join(w.root, 'link', 'x') })[0], /--out .* is inside --src/);
});

test('safeRemove deletes only strictly inside its allowed root', () => {
  const w = workspace();
  const outside = tempDir();
  fs.writeFileSync(path.join(outside, 'keep'), 'k');
  fs.symlinkSync(outside, path.join(w.root, 'escape'));
  for (const target of [w.root, path.join(w.root, '..'), outside, path.join(w.root, 'escape', 'keep'), path.join(w.src, '..', '..')]) {
    assert.throws(() => safeRemove(target, w.root), /refusing to delete/, target);
  }
  assert.throws(() => safeRemove(w.src, w.src), /refusing to delete/);
  assert.deepEqual(listFiles(w.src), w.before);
  assert.deepEqual(listFiles(outside), ['keep']);
  // The link itself is inside the root: it is unlinked, and what it points at stays.
  safeRemove(path.join(w.root, 'escape'), w.root);
  assert.equal(fs.lstatSync(path.join(w.root, 'escape'), { throwIfNoEntry: false }), undefined);
  assert.deepEqual(listFiles(outside), ['keep']);
  safeRemove(path.join(w.src, 'guide'), w.root);
  assert.ok(!fs.existsSync(path.join(w.src, 'guide')));
  // build.sh's way in: the same check, exit 2.
  const r = spawnSync(process.execPath, [path.join(CONVERT, 'remove.ts'), w.src, path.join(w.src, 'guide')], { encoding: 'utf8' });
  assert.equal(r.status, 2);
  assert.ok(fs.existsSync(w.src));
});

test('cleaning public/ unlinks an entry that links to public/site/, and leaves the reserved folder whole', () => {
  const w = workspace();
  const publicDir = path.join(w.root, 'public');
  fs.mkdirSync(path.join(publicDir, OWN_PUBLIC), { recursive: true });
  fs.writeFileSync(path.join(publicDir, OWN_PUBLIC, 'favicon.svg'), '<svg/>');
  fs.symlinkSync(path.join(publicDir, OWN_PUBLIC), path.join(publicDir, 'alias'));
  fs.symlinkSync(w.src, path.join(publicDir, 'docs-alias'));
  convertSite({
    root: w.root, src: w.src, out: path.join(w.root, 'content'), publicDir, dataDir: path.join(w.root, 'data'),
    base: '/next/', manifest: [], now: new Date('2026-12-01T00:00:00Z'),
  });
  assert.deepEqual(fs.readdirSync(path.join(publicDir, OWN_PUBLIC)), ['favicon.svg']);
  assert.equal(fs.lstatSync(path.join(publicDir, 'alias'), { throwIfNoEntry: false }), undefined);
  assert.equal(fs.lstatSync(path.join(publicDir, 'docs-alias'), { throwIfNoEntry: false }), undefined);
  assert.deepEqual(listFiles(w.src), w.before);
});

test('no write goes through a symbolic link, dangling or not', () => {
  const w = workspace();
  const root = path.join(w.root, 'public');
  const outside = tempDir();
  fs.mkdirSync(root);
  fs.symlinkSync(path.join(outside, 'missing.html'), path.join(root, 'dangling.html'));
  fs.symlinkSync(path.join(outside, 'nowhere'), path.join(root, 'dangling-dir'));
  fs.symlinkSync(outside, path.join(root, 'dir-link'));
  fs.symlinkSync(w.src, path.join(root, 'inside-link'));
  for (const rel of ['dangling.html', 'dangling-dir/x.html', 'dir-link/x.html', 'inside-link/new.md', 'inside-link/index.md']) {
    assert.match(safeWrite(root, rel, 'x') ?? '', /symbolic link/, rel);
  }
  assert.deepEqual(listFiles(outside), []);
  assert.deepEqual(listFiles(w.src), w.before);
  // A dangling link is resolved to where it points, not taken for a missing name.
  assert.equal(realResolve(path.join(root, 'dangling.html')), path.join(realResolve(outside), 'missing.html'));
  assert.ok('path' in safeDest(root, 'fresh/dir/file.html'));
});
