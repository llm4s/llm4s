// build.sh deletes the folder a base names, so an unsafe base must stop it before it touches the filesystem.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { listFiles, tempDir } from './helpers.ts';

const BUILD = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'build.sh');

test('build.sh refuses an unsafe base and deletes nothing', () => {
  // A temporary output root, with files where each unsafe base would point: beside it, at it, and in its site/ folder.
  const parent = tempDir();
  const out = path.join(parent, 'out');
  const sentinels = ['x/keep', 'out/keep', 'out/site/keep', 'out/x/keep', 'out/reports/keep'];
  for (const s of sentinels) {
    fs.mkdirSync(path.dirname(path.join(parent, s)), { recursive: true });
    fs.writeFileSync(path.join(parent, s), s);
  }
  for (const base of ['../x', '/../x/', 'a/../../x', '/a/../../x/', '/', '', '.', '/./', '/../']) {
    const r = spawnSync('bash', [BUILD, 'HEAD', base], { env: { ...process.env, SITE_OUT: out }, encoding: 'utf8' });
    assert.equal(r.status, 2, `${JSON.stringify(base)}: exit ${r.status}, ${r.stderr}`);
    assert.match(r.stderr, /build\.sh: base must be/, JSON.stringify(base));
  }
  assert.deepEqual(listFiles(parent), [...sentinels].sort());
});

test('a relative SITE_OUT is relative to the caller, for every path build.sh derives from it', () => {
  const out = tempDir();
  const repo = path.resolve(path.dirname(BUILD), '..');
  const r = spawnSync('bash', [BUILD, 'HEAD', '/next/'], {
    cwd: repo,
    env: { ...process.env, SITE_OUT: path.relative(repo, out), SITE_DRY_RUN: '1' },
    encoding: 'utf8',
  });
  assert.equal(r.status, 0, r.stderr);
  const paths = Object.fromEntries(r.stdout.trim().split('\n').map((l) => l.split('=') as [string, string]));
  assert.deepEqual(paths, {
    OUT: out,
    DEST: path.join(out, 'site', 'next') + '/',
    REPORTS: path.join(out, 'reports', 'next') + '/',
  });
  assert.deepEqual(listFiles(out), [], 'a dry run writes nothing');
});
