// site/versions.yml, /versions.json and the merge into the Pages artifact (#3783).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { listFiles, tempDir } from '../convert/test/helpers.ts';
import { builtVersions, clearBuilt, FROZEN_CONFIG, freezeJekyll, frozenUrl, isSafeRef, pagesWithEditLinks, rewriteUrlAttributes, menuEntries, mergeInto, parseVersions, readVersions, recordBuilt, releaseOf, versionsJson } from './versions.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const CLI = path.join(SITE, 'versions', 'cli.ts');

const VALID = `
preview: true
site: https://llm4s.org/
versions:
  - { version: '1.1', label: 1.1 (latest), ref: docs-1.1-preview, base: /1.1/, kind: starlight, latest: true }
  - { version: next, label: next (main), ref: main, base: /next/, kind: starlight }
  - { version: '1.0', label: '1.0', ref: v1.0.0, base: /1.0/, kind: jekyll }
`;

function invalid(text: string, ...messages: RegExp[]): void {
  assert.throws(
    () => parseVersions(text),
    (e: Error) => messages.every((m) => m.test(e.message)) || assert.fail(`${e.message}\n  does not match ${messages.join(', ')}`),
  );
}

test('the repository site/versions.yml parses: one latest Starlight version, next from main, preview on', () => {
  const v = readVersions(path.join(SITE, 'versions.yml'));
  assert.equal(v.versions.filter((x) => x.latest).length, 1);
  assert.equal(v.versions.find((x) => x.version === 'next')?.ref, 'main');
  assert.equal(typeof v.preview, 'boolean');
  for (const x of v.versions) assert.equal(x.base, `/${x.version}/`);
});

test('a valid file parses, the site without its trailing slash', () => {
  const v = parseVersions(VALID);
  assert.equal(v.preview, true);
  assert.equal(v.site, 'https://llm4s.org');
  assert.deepEqual(
    v.versions.map((x) => [x.version, x.ref, x.base, x.kind, x.latest]),
    [
      ['1.1', 'docs-1.1-preview', '/1.1/', 'starlight', true],
      ['next', 'main', '/next/', 'starlight', false],
      ['1.0', 'v1.0.0', '/1.0/', 'jekyll', false],
    ],
  );
});

test('versions.json: Starlight versions by their base, a frozen build by its absolute address, in order', () => {
  const v = parseVersions(VALID);
  assert.deepEqual(menuEntries(v), [
    { version: '1.1', label: '1.1 (latest)', url: '/1.1/' },
    { version: 'next', label: 'next (main)', url: '/next/' },
    { version: '1.0', label: '1.0', url: 'https://llm4s.org/1.0/' },
  ]);
  assert.deepEqual(
    menuEntries(v, ['next', '1.1']).map((e) => e.version),
    ['1.1', 'next'],
    'only the included, in the file order',
  );
  assert.throws(() => menuEntries(v, ['2.0']), /not in versions.yml: 2.0/);
  assert.deepEqual(JSON.parse(versionsJson(v)), menuEntries(v));
});

test('the file is refused, naming every problem', () => {
  invalid('- a\n', /mapping at the top level/);
  invalid('preview: [\n', /not YAML/);
  invalid('preview: yes please\nsite: https://llm4s.org\nversions: []\n', /preview must be true or false/, /non-empty list/);
  invalid(VALID.replace('https://llm4s.org/', 'http://llm4s.org'), /site must be https/);
  invalid(VALID.replace('https://llm4s.org/', 'https://llm4s.org/docs'), /site must be https/);
  invalid(VALID + 'extra: 1\n', /unknown key extra/);
  invalid(VALID.replace("version: '1.0',", 'version: 1.0,'), /version must be a non-empty string \(quote it/);
  invalid(VALID.replace("base: /1.0/", 'base: /old/'), /base must be \/1.0\//);
  invalid(VALID.replace("version: '1.0', label: '1.0', ref: v1.0.0, base: /1.0/", "version: '..', label: x, ref: v1.0.0, base: /../"), /one segment/);
  invalid(VALID.replace("version: '1.0', label: '1.0', ref: v1.0.0, base: /1.0/", "version: a/b, label: x, ref: v1.0.0, base: /a/b/"), /one segment/);
  invalid(VALID.replace('kind: jekyll', 'kind: hugo'), /kind must be starlight or jekyll/);
  invalid(VALID.replace('ref: main', 'ref: --upload-pack=x'), /ref is not a plain/);
  invalid(VALID.replace('ref: main', "ref: 'main; rm -rf /'"), /ref is not a plain/);
  invalid(VALID.replace('ref: main', 'ref: a..b'), /ref is not a plain/);
  invalid(VALID.replace('latest: true', 'latest: false'), /exactly one version must be latest: true \(found 0\)/);
  invalid(VALID.replace('kind: starlight }', 'kind: starlight, latest: true }'), /found 2/);
  invalid(VALID.replace("version: next, label: next (main), ref: main, base: /next/", "version: '1.1', label: x, ref: main, base: /1.1/"), /1.1 is listed twice/);
  invalid(VALID.replace('latest: true }', '}').replace('kind: jekyll }', 'kind: jekyll, latest: true }'), /must be a Starlight build/);
  invalid(VALID.replace('latest: true', 'latest: "yes"'), /latest must be true or false/);
  invalid(VALID.replace('label: next (main), ', ''), /versions\[1\]: label must be a non-empty string/);
});

test('refs and releases', () => {
  for (const ok of ['main', 'v1.1.0', 'docs-1.1-preview', 'origin/main', 'HEAD']) assert.ok(isSafeRef(ok), ok);
  for (const bad of ['', '-x', '/main', 'main/', 'a..b', 'a//b', 'a b', 'a;b', 'x.lock', 'x.', 'a@{1}', '$(x)']) assert.ok(!isSafeRef(bad), bad);
  assert.equal(releaseOf('v1.0.0'), '1.0.0');
  assert.equal(releaseOf('docs-1.1-preview'), null);
  assert.equal(releaseOf('v1.0.0-RC1'), null);
});

/** A staging folder with built versions, and a Jekyll _site with its own files. */
function fixture(): { from: string; into: string; parent: string } {
  const parent = tempDir();
  const from = path.join(parent, 'out', 'site');
  const into = path.join(parent, '_site');
  for (const f of ['1.1/index.html', '1.1/guide/index.html', 'next/index.html', '1.0/index.html']) {
    fs.mkdirSync(path.dirname(path.join(from, f)), { recursive: true });
    fs.writeFileSync(path.join(from, f), f);
  }
  for (const f of ['index.html', 'robots.txt', 'sitemap.xml', 'guide/index.html']) {
    fs.mkdirSync(path.dirname(path.join(into, f)), { recursive: true });
    fs.writeFileSync(path.join(into, f), `live ${f}`);
  }
  return { from, into, parent };
}

test('merge adds the versions and versions.json beside the live site, which is unchanged', () => {
  const { from, into } = fixture();
  assert.deepEqual(mergeInto(parseVersions(VALID), from, into, ['1.1', 'next']), []);
  assert.deepEqual(listFiles(into), [
    '1.1/guide/index.html',
    '1.1/index.html',
    'guide/index.html',
    'index.html',
    'next/index.html',
    'robots.txt',
    'sitemap.xml',
    'versions.json',
  ]);
  assert.equal(fs.readFileSync(path.join(into, 'index.html'), 'utf8'), 'live index.html');
  assert.equal(fs.readFileSync(path.join(into, 'robots.txt'), 'utf8'), 'live robots.txt');
  assert.deepEqual(
    JSON.parse(fs.readFileSync(path.join(into, 'versions.json'), 'utf8')).map((e: { version: string }) => e.version),
    ['1.1', 'next'],
    'only what was merged is listed',
  );
});

test('merge refuses, copying nothing, on a collision or a bad input', () => {
  const v = parseVersions(VALID);
  const cases: Array<[string, (f: ReturnType<typeof fixture>) => string[], RegExp]> = [
    ['the live site has /next/', (f) => (fs.mkdirSync(path.join(f.into, 'next')), ['1.1', 'next']), /collision: the site already has \/next\//],
    ['the live site has a file named 1.1', (f) => (fs.writeFileSync(path.join(f.into, '1.1'), 'x'), ['1.1']), /collision: the site already has \/1.1\//],
    ['the live site has versions.json', (f) => (fs.writeFileSync(path.join(f.into, 'versions.json'), '[]'), ['1.1']), /already has \/versions.json/],
    ['versions.json is a link', (f) => (fs.symlinkSync(path.join(f.parent, 'elsewhere'), path.join(f.into, 'versions.json')), ['1.1']), /versions.json/],
    ['a version folder in the site is a dangling link', (f) => (fs.symlinkSync(path.join(f.parent, 'gone'), path.join(f.into, 'next')), ['next']), /symbolic link|collision/],
    ['a version is not built', (f) => (fs.rmSync(path.join(f.from, 'next'), { recursive: true }), ['1.1', 'next']), /next was not built/],
    ['a built version is a link', (f) => (fs.rmSync(path.join(f.from, 'next'), { recursive: true }), fs.symlinkSync(f.into, path.join(f.from, 'next')), ['next']), /is not a folder/],
    ['an unknown version', () => ['2.0'], /2.0 is not in versions.yml/],
    ['nothing to merge', () => [], /no version to merge/],
  ];
  for (const [name, setup, message] of cases) {
    const f = fixture();
    const include = setup(f);
    const before = listFiles(f.into);
    const problems = mergeInto(v, f.from, f.into, include);
    assert.ok(problems.some((p) => message.test(p)), `${name}: ${JSON.stringify(problems)}`);
    assert.deepEqual(listFiles(f.into), before, `${name}: nothing copied`);
    assert.ok(!fs.existsSync(path.join(f.parent, 'elsewhere')) && !fs.existsSync(path.join(f.parent, 'gone')), `${name}: nothing written through a link`);
  }
});

test('merge refuses folders that are the same or nested', () => {
  const v = parseVersions(VALID);
  const f = fixture();
  assert.match(mergeInto(v, f.from, f.from, ['1.1'])[0], /same folder or inside each other/);
  assert.match(mergeInto(v, f.from, path.join(f.from, '1.1'), ['1.1'])[0], /inside each other/);
  assert.match(mergeInto(v, f.from, path.join(f.parent, 'missing'), ['1.1'])[0], /is not a folder/);
  assert.deepEqual(listFiles(path.join(f.from, '1.1')), ['guide/index.html', 'index.html']);
});

test('freezeJekyll marks every page noindex and sends its Scaladoc links to /scaladoc/, its llms.txt links to /llms/<v>/', () => {
  const dir = tempDir();
  fs.mkdirSync(path.join(dir, 'guide'));
  fs.writeFileSync(path.join(dir, 'index.html'), `<html><head lang="en"><title>x</title></head><a href="/1.0/scaladoc/org/A.html">A</a><a href="/1.0/guide/">g</a><a href="/1.0/llms.txt">l</a><a href='/1.0/llms-full.txt'>f</a><a href="/1.0/llms.txt.bak">b</a></html>`);
  fs.writeFileSync(path.join(dir, 'guide', 'index.html'), '<html><head><meta name="robots" content="noindex"></head></html>');
  fs.writeFileSync(path.join(dir, 'search.json'), '"/1.0/scaladoc/x"');
  const outside = path.join(tempDir(), 'outside.html');
  fs.writeFileSync(outside, '<html><head></head></html>');
  fs.symlinkSync(outside, path.join(dir, 'link.html'));
  assert.equal(freezeJekyll(dir, '/1.0/'), 1);
  assert.equal(
    fs.readFileSync(path.join(dir, 'index.html'), 'utf8'),
    `<html><head lang="en"><meta name="robots" content="noindex"><title>x</title></head><a href="/scaladoc/org/A.html">A</a><a href="/1.0/guide/">g</a><a href="/llms/1.0/llms.txt">l</a><a href='/llms/1.0/llms-full.txt'>f</a><a href="/1.0/llms.txt.bak">b</a></html>`,
  );
  assert.equal(fs.readFileSync(path.join(dir, 'guide', 'index.html'), 'utf8'), '<html><head><meta name="robots" content="noindex"></head></html>', 'not twice');
  assert.equal(fs.readFileSync(path.join(dir, 'search.json'), 'utf8'), '"/1.0/scaladoc/x"', 'HTML only');
  assert.equal(fs.readFileSync(outside, 'utf8'), '<html><head></head></html>', 'a link is not followed');
});

/** A frozen build's layout: the files the v1.0.0 Jekyll build writes for the pages the post below links. */
function frozenBuild(): string {
  const dir = tempDir();
  for (const f of ['getting-started/installation.html', 'guide/agents/index.html', 'reference/compatibility-policy.html', 'feed.xml', 'assets/img/a b.png']) {
    fs.mkdirSync(path.dirname(path.join(dir, f)), { recursive: true });
    fs.writeFileSync(path.join(dir, f), f);
  }
  return dir;
}

test('freezeJekyll keeps the real root-relative links of the v1.0.0 build inside /1.0/', () => {
  const dir = frozenBuild();
  const post = path.join(dir, 'news', '2026', '10', '15', 'llm4s-0.5.1', 'index.html');
  fs.mkdirSync(path.dirname(post), { recursive: true });
  // Copied from v1.0.0's build of _posts/2026-10-15-llm4s-0.5.1.md: literal Markdown links that --baseurl does not prefix.
  fs.writeFileSync(
    post,
    '<html><head></head><body><p>Every artifact, with its tier: <a href="/getting-started/installation">installation guide</a>.</p>' +
      'The <a href="/guide/agents/#skills">agents guide</a> and the <a href="/reference/compatibility-policy#versions">policy</a></body></html>',
  );
  freezeJekyll(dir, '/1.0/');
  const html = fs.readFileSync(post, 'utf8');
  assert.match(html, /<a href="\/1\.0\/getting-started\/installation">installation guide<\/a>/);
  assert.match(html, /<a href="\/1\.0\/guide\/agents\/#skills">/);
  assert.match(html, /<a href="\/1\.0\/reference\/compatibility-policy#versions">/);
});

test('frozenUrl rewrites only a root-relative target the build has, never a shared, absolute or missing one', () => {
  const root = frozenBuild();
  const u = (v: string) => frozenUrl(root, '/1.0/', v);
  assert.equal(u('/getting-started/installation'), '/1.0/getting-started/installation', 'x served as x.html');
  assert.equal(u('/getting-started/installation.html?x=1#y'), '/1.0/getting-started/installation.html?x=1#y');
  assert.equal(u('/guide/agents/'), '/1.0/guide/agents/', 'a folder with its index.html');
  assert.equal(u('/guide/agents'), '/1.0/guide/agents');
  assert.equal(u('/feed.xml'), '/1.0/feed.xml');
  assert.equal(u('/assets/img/a%20b.png'), '/1.0/assets/img/a%20b.png', 'decoded to find the file, kept encoded');
  assert.equal(u('/1.0/guide/agents/'), '/1.0/guide/agents/', 'already in the version');
  assert.equal(u('/guide/missing/'), '/guide/missing/', 'not in the build: left alone');
  assert.equal(u('/'), '/', 'the root has no index.html in this build');
  assert.equal(u('/scaladoc/org/A.html'), '/scaladoc/org/A.html', 'the shared Scaladoc stays at the root');
  assert.equal(u('/llms/1.0/llms.txt'), '/llms/1.0/llms.txt', 'the shared llms files stay at the root');
  assert.equal(u('/llms.txt'), '/llms.txt');
  assert.equal(u('/1.0/scaladoc/org/A.html'), '/scaladoc/org/A.html', "the version's Scaladoc links go to the root");
  assert.equal(u('/1.0/llms.txt#x'), '/llms/1.0/llms.txt#x');
  assert.equal(u('/1.0/llms.txt.bak'), '/1.0/llms.txt.bak');
  assert.equal(u('https://llm4s.org/guide/agents/'), 'https://llm4s.org/guide/agents/', 'absolute');
  assert.equal(u('//cdn.example.com/guide/agents/'), '//cdn.example.com/guide/agents/', 'protocol-relative');
  assert.equal(u('guide/agents/'), 'guide/agents/', 'relative');
  assert.equal(u('#skills'), '#skills');
  assert.equal(u('/../../etc/passwd'), '/../../etc/passwd', 'outside the build');
  assert.equal(u('/%E0%A4%A'), '/%E0%A4%A', 'not decodable');
});

test('rewriteUrlAttributes changes href and src values only, in either quote, never text or escaped code', () => {
  const html =
    `<a class="x" href="/a">/a</a><img src='/a' alt="/a"><link rel=x HREF = "/a">` +
    `<pre><code>&lt;a href="/a"&gt;</code></pre><p data-href="/a">href="/a"</p>`;
  assert.equal(
    rewriteUrlAttributes(html, (v) => (v === '/a' ? '/1.0/a' : v)),
    `<a class="x" href="/1.0/a">/a</a><img src='/1.0/a' alt="/a"><link rel=x HREF = "/1.0/a">` +
      `<pre><code>&lt;a href="/a"&gt;</code></pre><p data-href="/a">href="/a"</p>`,
  );
});

test('a frozen build has no edit link: the config turns it off, and the check finds one left', () => {
  assert.match(FROZEN_CONFIG, /^gh_edit_link: false$/m);
  const dir = tempDir();
  fs.mkdirSync(path.join(dir, 'guide'));
  fs.writeFileSync(path.join(dir, 'index.html'), '<html><a href="https://github.com/llm4s/llm4s">repo</a></html>');
  assert.deepEqual(pagesWithEditLinks(dir), []);
  // just-the-docs' footer as the v1.0.0 build wrote it before the override
  fs.writeFileSync(
    path.join(dir, 'guide', 'index.html'),
    '<a href="https://github.com/llm4s/llm4s/edit/main/docs/guide/java-and-kotlin.md" id="edit-this-page">Edit this page on GitHub</a>',
  );
  assert.deepEqual(pagesWithEditLinks(dir), [path.join('guide', 'index.html')]);
});

function cli(args: string[], env: Record<string, string>): ReturnType<typeof spawnSync> {
  return spawnSync('node', [CLI, ...args], { env: { ...process.env, ...env }, encoding: 'utf8' });
}

test('the CLI lists versions, writes versions.json inside its output root, and refuses bad arguments', () => {
  const parent = tempDir();
  const file = path.join(parent, 'versions.yml');
  fs.writeFileSync(file, VALID);
  const out = path.join(parent, 'out');
  const env = { SITE_VERSIONS: file, SITE_OUT: out };
  const l = cli(['list', '--kind', 'starlight'], env);
  assert.equal(l.status, 0, String(l.stderr));
  assert.equal(l.stdout, '1.1\tdocs-1.1-preview\t/1.1/\nnext\tmain\t/next/\n');
  const j = cli(['json', '--include', '1.1,1.0'], env);
  assert.equal(j.status, 0, String(j.stderr));
  assert.deepEqual(listFiles(parent), ['out/site/versions.json', 'versions.yml']);
  for (const [args, message] of [
    [['build', '--kind', 'starlight', '--ref', 'next=-x'], /not a plain tag/],
    [['build', '--kind', 'starlight', '--ref', '1.0=main'], /<starlight version>=<ref>/],
    [['build', '--kind', 'starlight', '--strict', 'nope'], /not in versions.yml/],
    [['build', '--kind', 'jekyll'], /--bundle-dir/],
    [['json', '--include', 'nope'], /not in versions.yml: nope/],
    [['merge', '--include', '1.1'], /--into/],
    [['frobnicate'], /command must be/],
  ] as Array<[string[], RegExp]>) {
    const r = cli(args, env);
    assert.equal(r.status, 2, `${args.join(' ')}: ${r.stderr}`);
    assert.match(String(r.stderr), message, args.join(' '));
  }
  fs.writeFileSync(file, VALID.replace('latest: true', 'latest: false'));
  const bad = cli(['list'], env);
  assert.equal(bad.status, 2);
  assert.match(String(bad.stderr), /exactly one version must be latest/);
  assert.deepEqual(listFiles(parent), ['out/site/versions.json', 'versions.yml'], 'a refused command writes nothing');
});

test('the CLI merge exits 1 and copies nothing on a collision', () => {
  const f = fixture();
  const file = path.join(f.parent, 'versions.yml');
  fs.writeFileSync(file, VALID);
  fs.mkdirSync(path.join(f.into, 'next'));
  const before = listFiles(f.into);
  const r = cli(['merge', '--into', f.into, '--include', '1.1,next'], { SITE_VERSIONS: file, SITE_OUT: path.join(f.parent, 'out') });
  assert.equal(r.status, 1);
  assert.match(String(r.stderr), /nothing merged:[\s\S]*collision: the site already has \/next\//);
  assert.deepEqual(listFiles(f.into), before);
});

test('the built record: written on success, cleared before a build, read in the file order', () => {
  const v = parseVersions(VALID);
  const dir = path.join(tempDir(), 'built');
  assert.deepEqual(builtVersions(v, dir), [], 'no record: nothing built');
  recordBuilt(dir, '1.0');
  recordBuilt(dir, 'next');
  recordBuilt(dir, 'unknown');
  fs.mkdirSync(path.join(dir, '1.1'));
  assert.deepEqual(builtVersions(v, dir), ['next', '1.0'], 'versions.yml order; a folder or an unlisted name is not a record');
  clearBuilt(dir, 'next');
  assert.deepEqual(builtVersions(v, dir), ['1.0']);
  const outside = path.join(path.dirname(dir), 'keep');
  fs.writeFileSync(outside, 'x');
  assert.throws(() => clearBuilt(dir, '../keep'), /refusing to delete/);
  assert.ok(fs.existsSync(outside));
});

test('a partial success merges and lists only the versions that built', () => {
  // 1.1 failed: its folder may be half written, but it has no record, so neither the merge nor versions.json has it.
  const v = parseVersions(VALID);
  const f = fixture();
  const built = path.join(f.parent, 'out', 'built');
  recordBuilt(built, 'next');
  recordBuilt(built, '1.0');
  const include = builtVersions(v, built);
  assert.deepEqual(mergeInto(v, f.from, f.into, include), []);
  assert.ok(!fs.existsSync(path.join(f.into, '1.1')), 'the failed version is not deployed');
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(f.into, 'versions.json'), 'utf8')), [
    { version: 'next', label: 'next (main)', url: '/next/' },
    { version: '1.0', label: '1.0', url: 'https://llm4s.org/1.0/' },
  ]);
  assert.deepEqual(JSON.parse(versionsJson(v, include)), menuEntries(v, ['next', '1.0']));
});

test('the CLI merges and lists the recorded versions with --built yes', () => {
  const f = fixture();
  const file = path.join(f.parent, 'versions.yml');
  fs.writeFileSync(file, VALID);
  const env = { SITE_VERSIONS: file, SITE_OUT: path.join(f.parent, 'out') };
  recordBuilt(path.join(f.parent, 'out', 'built'), '1.1');
  const both = cli(['merge', '--into', f.into, '--built', 'yes', '--include', '1.1'], env);
  assert.equal(both.status, 2);
  assert.match(String(both.stderr), /not both/);
  const r = cli(['merge', '--into', f.into, '--built', 'yes'], env);
  assert.equal(r.status, 0, String(r.stderr));
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(f.into, 'versions.json'), 'utf8')).map((e: { version: string }) => e.version), ['1.1']);
  assert.ok(!fs.existsSync(path.join(f.into, 'next')));
  const none = fixture();
  const n = cli(['merge', '--into', none.into, '--built', 'yes'], { SITE_VERSIONS: file, SITE_OUT: path.join(none.parent, 'out') });
  assert.equal(n.status, 1, 'nothing built: nothing merged');
  assert.match(String(n.stderr), /no version to merge/);
});
