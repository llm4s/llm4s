// End to end: the fixture docs tree (fixtures/site/docs) converted as a ref would be, every output file compared with
// fixtures/site/expected. Each construct the converter handles appears in at least one fixture page.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { convertSite, editUrlOf, safeDest, safeWrite, isSafeBase, needsComponents, newInLabel, placeholderPage, redirectFile, redirectFromOf, redirectsOf, releaseOfSite, slugField, slugOf } from '../src/convert.ts';
import type { SourcePage } from '../src/jekyll.ts';
import { readSite, splitFrontMatter } from '../src/jekyll.ts';
import { readManifest } from '../src/manifest.ts';
import { renderReport } from '../src/report.ts';
import { FIXTURES, assertFixture, listFiles, tempDir, UPDATE } from './helpers.ts';

const SITE = path.join(FIXTURES, 'site');

function convertFixture(editLinks = true) {
  const out = tempDir();
  const result = convertSite({
    root: out,
    src: path.join(SITE, 'docs'),
    out: path.join(out, 'content'),
    publicDir: path.join(out, 'public'),
    dataDir: path.join(out, 'generated'),
    base: '/next/',
    manifest: readManifest(path.join(SITE, 'manifest.yml')),
    now: new Date('2026-12-01T00:00:00Z'),
    editLinks,
  });
  return { out, result };
}

test('the fixture site converts to the expected files', () => {
  const { out, result } = convertFixture();
  const produced = listFiles(out);
  const expectedDir = path.join(SITE, 'expected');
  if (UPDATE) fs.rmSync(expectedDir, { recursive: true, force: true });
  for (const f of produced) assertFixture(path.join(expectedDir, f), fs.readFileSync(path.join(out, f), 'utf8'));
  assertFixture(path.join(expectedDir, 'conversion-report.md'), renderReport(result, { ref: 'fixture', base: '/next/', seconds: 0 }));
  if (!UPDATE) assert.deepEqual(produced, listFiles(expectedDir).filter((f) => f !== 'conversion-report.md'));
});

test('the fixture site has no failed page, one skipped page and a report of a stale manifest entry', () => {
  const { result } = convertFixture();
  assert.deepEqual(
    result.pages.filter((p) => p.status !== 'converted').map((p) => [p.source, p.status]),
    [['index.md', 'skipped']],
  );
  assert.deepEqual(result.siteErrors, []);
  assert.deepEqual(result.siteWarnings, [
    'manifest: gone.md is not a page at this ref',
    'not a page: reference/raw-notes.md has no front matter, so Jekyll serves it as a raw file; add front matter to make it a page',
  ]);
  assert.deepEqual(result.assets, ['/guide/agents/card.png', '/image_assets/diagram.png', '/image_assets/social/default.png', '/image_assets/social/guide.png']);
});

test('the path map lists every page: its source, live URL, URL in the version and redirect_from URLs (#3784)', () => {
  const { result } = convertFixture();
  const sources = result.pathMap.map((e) => e.source);
  assert.deepEqual(sources, [...sources].sort());
  assert.deepEqual(new Set(sources), new Set(result.pages.map((p) => `docs/${p.source}`)));
  assert.ok(!sources.some((s) => s.includes('design/') || s.includes('raw-notes')));
  for (const e of result.pathMap) {
    assert.equal(e.url, result.pages.find((p) => `docs/${p.source}` === e.source)?.url);
    assert.ok(e.url.startsWith('/next/') && e.url.endsWith('/'), e.url);
    assert.ok(e.liveUrl.startsWith('/') && !e.liveUrl.startsWith('/next/'), e.liveUrl);
  }
  const contributing = result.pathMap.find((e) => e.source === 'docs/reference/contributing.md')!;
  assert.deepEqual(contributing.redirectFrom, ['/reference/contributing', '/reference/contributing.html', '/reference/contribution-guidelines']);
  assert.deepEqual(result.pathMap.find((e) => e.source === 'docs/index.md'), { source: 'docs/index.md', liveUrl: '/', url: '/next/', redirectFrom: [] });
});

test('an excluded directory and a file without front matter are not pages', () => {
  const site = readSite(path.join(SITE, 'docs'));
  assert.ok(!site.pages.some((p) => p.rel.startsWith('design/')));
  assert.ok(site.assets.has('/image_assets/diagram.png'));
});

test('a landing-layout page or one with an HTML include fails unless the manifest lists it', () => {
  const site = readSite(path.join(SITE, 'docs'));
  const index = site.pages.find((p) => p.rel === 'index.md')!;
  assert.equal(needsComponents(index), 'uses the landing layout');
  assert.equal(
    needsComponents({ ...index, frontMatter: { layout: 'page' } }),
    'uses the HTML include(s) stats-band.html',
  );
  const guide = site.pages.find((p) => p.rel === 'guide/index.md')!;
  assert.equal(needsComponents(guide), null, 'api.html is converted');
});

test('the placeholder keeps the anchors of the page it stands for', () => {
  const site = readSite(path.join(SITE, 'docs'));
  const index = site.pages.find((p) => p.rel === 'index.md')!;
  const { text, report } = placeholderPage({ base: '/next/' } as never, index, { page: 'index.md', reason: 'r' });
  assert.match(text, /<span id="hero"><\/span>/);
  assert.match(text, /<span id="adopters"><\/span>/);
  assert.equal(report.status, 'skipped');
});

test('slugs keep the Jekyll URL, and only pages Starlight would move name theirs', () => {
  const site = readSite(path.join(SITE, 'docs'));
  const slug = (rel: string) => slugField(site.pages.find((p) => p.rel === rel)!);
  assert.equal(slug('guide/index.md'), undefined);
  assert.equal(slug('guide/agents/memory.md'), undefined);
  assert.equal(slug('reference/contributing.md'), 'contribute/contributing');
  assert.equal(slug('migrations/v0.2.9-to-v0.3.0.md'), 'migrations/v0.2.9-to-v0.3.0');
  assert.equal(slug('_posts/2026-11-25-llm4s-1.0.0.md'), 'news/2026/11/25/llm4s-1.0.0');
  assert.equal(slugOf('/'), '');
  assert.equal(slugOf('/rfcs/'), 'rfcs');
  assert.equal(slugOf('/guide/providers.html'), 'guide/providers');
});

test('redirect_from becomes redirects under the version, without the page itself', () => {
  const site = readSite(path.join(SITE, 'docs'));
  const page = site.pages.find((p) => p.rel === 'reference/contributing.md')!;
  assert.deepEqual(redirectsOf('/next/', page), {
    '/reference/contributing': '/next/contribute/contributing/',
    '/reference/contributing.html': '/next/contribute/contributing/',
    '/reference/contribution-guidelines': '/next/contribute/contributing/',
  });
});

test('the path map keeps redirect_from as written; the redirects use normalised route keys (#3784)', () => {
  const page: SourcePage = {
    rel: 'learn/index.md',
    frontMatter: { title: 'Learn', redirect_from: ['/learn/', 'start/', '/old/learn.html', '/start'] },
    body: '',
    url: '/learning/',
    accepted: ['/learning/'],
    isPost: false,
  };
  assert.deepEqual(redirectFromOf(page), ['/learn/', 'start/', '/old/learn.html', '/start']);
  assert.deepEqual(redirectFromOf({ ...page, frontMatter: { redirect_from: '/learn/' } }), ['/learn/']);
  assert.deepEqual(redirectFromOf({ ...page, frontMatter: {} }), []);
  assert.deepEqual(Object.keys(redirectsOf('/next/', page)).sort(), ['/learn', '/old/learn', '/old/learn.html', '/start']);
});

test('a literal .html alias is a static redirect page in public/, beside the directory-style redirect', () => {
  const { out, result } = convertFixture();
  assert.deepEqual(result.htmlRedirects, { '/reference/contributing.html': '/next/contribute/contributing/' });
  assert.equal(result.redirects['/reference/contributing'], '/next/contribute/contributing/');
  assert.equal(result.redirects['/reference/contributing.html'], undefined, 'Astro would make it a directory');
  const file = fs.readFileSync(path.join(out, 'public', 'reference', 'contributing.html'), 'utf8');
  assert.equal(file, redirectFile('/next/contribute/contributing/'));
  assert.match(file, /<meta http-equiv="refresh" content="0; url=\/next\/contribute\/contributing\/">/);
});

test('in the build of main every converted page edits its docs/ source; elsewhere, and on a placeholder, no edit link', () => {
  const { out } = convertFixture();
  const fm = (f: string) => fs.readFileSync(path.join(out, 'content', f), 'utf8').split('\n---')[0];
  const edit = (rel: string) => `editUrl: https://github.com/llm4s/llm4s/edit/main/docs/${rel}`;
  assert.ok(fm('guide/agents/memory.md').includes(edit('guide/agents/memory.md')), 'an ordinary page');
  assert.ok(fm('reference/contributing.md').includes(edit('reference/contributing.md')), 'a permalink page');
  assert.ok(fm('news/2026-11-25-llm4s-1.0.0.md').includes(edit('_posts/2026-11-25-llm4s-1.0.0.md')), 'a post');
  assert.ok(fm('index.md').includes('editUrl: false'), 'the placeholder');
  const other = convertFixture(false).out;
  for (const f of ['guide/agents/memory.md', 'reference/contributing.md', 'news/2026-11-25-llm4s-1.0.0.md']) {
    const head = fs.readFileSync(path.join(other, 'content', f), 'utf8').split('\n---')[0];
    assert.ok(head.includes('editUrl: false') && !head.includes('edit/main'), `${f} of a build from another ref`);
  }
  const site = readSite(path.join(SITE, 'docs'));
  assert.equal(editUrlOf(site.pages.find((p) => p.rel === 'reference/contributing.md')!), 'https://github.com/llm4s/llm4s/edit/main/docs/reference/contributing.md');
});

test('an empty front matter block makes a page, titled by its H1; a Markdown file without one is reported', () => {
  assert.deepEqual(splitFrontMatter('---\n---\n# T\n'), { frontMatter: {}, body: '# T\n' });
  assert.deepEqual(splitFrontMatter('---\r\n---\r\nx'), { frontMatter: {}, body: 'x' });
  assert.equal(splitFrontMatter('# T\n').frontMatter, null);
  // A thematic break later in the body is not the end of an empty front matter block.
  assert.deepEqual(splitFrontMatter('---\n---\n# T\n\n---\n\nafter\n'), { frontMatter: {}, body: '# T\n\n---\n\nafter\n' });
  assert.deepEqual(splitFrontMatter('---\ntitle: x\n---\nA\n\n---\nB\n'), { frontMatter: { title: 'x' }, body: 'A\n\n---\nB\n' });
  const site = readSite(path.join(SITE, 'docs'));
  assert.ok(site.pages.some((p) => p.rel === 'reference/empty-front-matter.md'));
  assert.deepEqual(site.rawMarkdown, ['reference/raw-notes.md']);
  const { out, result } = convertFixture();
  const page = result.pages.find((p) => p.source === 'reference/empty-front-matter.md')!;
  assert.equal(page.status, 'converted');
  const text = fs.readFileSync(path.join(out, 'content', 'reference', 'empty-front-matter.md'), 'utf8');
  assert.match(text, /^---\ntitle: Empty Front Matter\n/);
  assert.doesNotMatch(text, /^# Empty Front Matter/m, 'the H1 became the title');
});

test('a base names one or more safe segments: never empty, /, . or ..', () => {
  for (const ok of ['/next/', '/1.1/', '/v1.1-rc_2/', '/a/b/']) assert.ok(isSafeBase(ok), ok);
  for (const bad of ['', '/', '.', '/./', '/../', '/../x/', '/a/../../x/', '/.../', 'next/', '/next', '//', '/a//b/', '/a b/', '/a/./b/'])
    assert.ok(!isSafeBase(bad), JSON.stringify(bad));
});

test('a relative share image resolves against a directory-style URL as links do', () => {
  const { out, result } = convertFixture();
  const text = fs.readFileSync(path.join(out, 'content', 'guide', 'agents', 'index.md'), 'utf8');
  assert.match(text, /content: https:\/\/llm4s\.org\/next\/guide\/agents\/card\.png/);
  assert.ok(fs.existsSync(path.join(out, 'public', 'guide', 'agents', 'card.png')));
  assert.equal(result.pages.find((p) => p.source === 'guide/agents/index.md')!.status, 'converted');
});

test('safeWrite writes only strictly inside its root and outside its reserved folders', () => {
  const parent = tempDir();
  const root = path.join(parent, 'public');
  fs.mkdirSync(path.join(root, 'site'), { recursive: true });
  for (const rel of ['../escape.html', '/../escape.html', 'a/../../escape.html', '..', '.', '', '/', '..\\escape.html'.replace('\\', path.sep)]) {
    assert.ok(safeWrite(root, rel, 'x', ['site']), JSON.stringify(rel));
  }
  for (const rel of ['site/x.html', '/site/x.html', 'Site/x.html', 'a/../site/x.html']) {
    assert.match(safeWrite(root, rel, 'x', ['site']) ?? '', /reserved site\//, rel);
  }
  assert.deepEqual(listFiles(parent), []);
  assert.equal(safeWrite(root, '/reference/old.html', 'ok', ['site']), null);
  assert.equal(safeWrite(root, 'a/./b/../c.txt', 'ok', ['site']), null);
  assert.deepEqual(listFiles(parent), ['public/a/c.txt', 'public/reference/old.html']);
  assert.ok('error' in safeDest(root, '../x'));
});

test('a redirect_from that would leave public/ or land in public/site/ is a conversion error, and writes nothing', () => {
  const docs = tempDir();
  fs.cpSync(path.join(SITE, 'docs'), docs, { recursive: true });
  fs.writeFileSync(
    path.join(docs, 'reference', 'escape.md'),
    '---\ntitle: Escape\nredirect_from:\n  - /../../escape.html\n  - /a/../../escape2.html\n  - /site/hijack.html\n  - /Site/x\n---\n\nBody.\n',
  );
  const out = tempDir();
  const publicDir = path.join(out, 'nest', 'public');
  fs.mkdirSync(path.join(publicDir, 'site'), { recursive: true });
  const result = convertSite({
    root: out, src: docs, out: path.join(out, 'content'), publicDir, dataDir: path.join(out, 'generated'),
    base: '/next/', manifest: readManifest(path.join(SITE, 'manifest.yml')), now: new Date('2026-12-01T00:00:00Z'),
  });
  // Three .html aliases (each also a directory-style redirect) and one directory alias: seven redirects refused.
  assert.equal(result.siteErrors.length, 7, result.siteErrors.join('\n'));
  for (const e of result.siteErrors) assert.match(e, /^redirect .* of reference\/escape\.md: /);
  assert.ok(!fs.existsSync(path.join(out, 'escape.html')) && !fs.existsSync(path.join(out, 'nest', 'escape.html')));
  assert.ok(!fs.existsSync(path.join(out, 'nest', 'escape2.html')));
  assert.deepEqual(fs.readdirSync(path.join(publicDir, 'site')), []);
  assert.ok(!Object.keys(result.redirects).some((k) => k.includes('..') || k.toLowerCase().startsWith('/site/')));
});

test('an include shown inside {% raw %} or a Liquid comment does not need components', () => {
  const site = readSite(path.join(SITE, 'docs'));
  const guide = site.pages.find((p) => p.rel === 'guide/index.md')!;
  const withBody = (body: string) => needsComponents({ ...guide, frontMatter: { layout: 'page' }, body });
  assert.equal(withBody('Write {% raw %}{% include stats-band.html %}{% endraw %} in a page.'), null);
  assert.equal(withBody('{%- raw -%}\n```liquid\n{% include hero.html %}\n```\n{%- endraw -%}'), null);
  assert.equal(withBody('{% comment %}{% include hero.html %}{% endcomment %}'), null);
  assert.equal(withBody('{%- comment -%}\n{% include hero.html %}\n{%- endcomment -%}'), null);
  assert.equal(withBody('{% # {% include hero.html %} %}'), null);
  assert.equal(withBody('{% raw %}{% include a.html %}{% endraw %} then {% include stats-band.html %}'), 'uses the HTML include(s) stats-band.html');
});

test('a Markdown include converts; an HTML include beside it still needs components', () => {
  const site = readSite(path.join(SITE, 'docs'));
  const guide = site.pages.find((p) => p.rel === 'guide/index.md')!;
  const withBody = (body: string) => needsComponents({ ...guide, frontMatter: { layout: 'page' }, body });
  assert.equal(withBody('{% include modules-table.md area="Core" %}'), null);
  assert.equal(withBody('{%- include tables/x.md -%}'), null);
  assert.equal(withBody('{% include modules-table.md area="Core" %} {% include hero.html %}'), 'uses the HTML include(s) hero.html');
});

test('a page whose since is newer than the release gets a "New in" label, in its heading and the sidebar (#3779)', () => {
  const { out } = convertFixture();
  const memory = fs.readFileSync(path.join(out, 'content', 'guide', 'agents', 'memory.md'), 'utf8');
  assert.match(memory, /^newIn: New in 1\.1$/m);
  assert.match(memory, /badge:\n\s+text: New in 1\.1\n\s+variant: tip/);
  const guide = fs.readFileSync(path.join(out, 'content', 'guide', 'index.md'), 'utf8');
  assert.doesNotMatch(guide, /newIn|badge/);
});

test('newInLabel compares since with the release: newer only, X.Y for a .0 release, nothing when either is malformed', () => {
  assert.equal(newInLabel('1.1.0', '1.0.0'), 'New in 1.1');
  assert.equal(newInLabel('1.0.1', '1.0.0'), 'New in 1.0.1');
  assert.equal(newInLabel('2.0.0', '1.9.3'), 'New in 2.0');
  assert.equal(newInLabel('1.1.0', '1.1.0'), null);
  assert.equal(newInLabel('1.0.0', '1.1.0'), null);
  assert.equal(newInLabel('0.10.0', '0.9.0'), 'New in 0.10');
  assert.equal(newInLabel(undefined, '1.0.0'), null);
  assert.equal(newInLabel(1.1, '1.0.0'), null);
  assert.equal(newInLabel('1.1', '1.0.0'), null);
  assert.equal(newInLabel('1.1.0', null), null);
});

test('the release a version documents: a release tag names it, otherwise latest_release of the ref (#3779)', () => {
  const out = tempDir();
  const opts = {
    root: out,
    src: path.join(SITE, 'docs'),
    out: path.join(out, 'content'),
    publicDir: path.join(out, 'public'),
    dataDir: path.join(out, 'generated'),
    base: '/next/',
    manifest: readManifest(path.join(SITE, 'manifest.yml')),
    now: new Date('2026-12-01T00:00:00Z'),
    release: '1.1.0',
  };
  convertSite(opts);
  assert.doesNotMatch(fs.readFileSync(path.join(out, 'content', 'guide', 'agents', 'memory.md'), 'utf8'), /newIn/);
  assert.equal(releaseOfSite(readSite(path.join(SITE, 'docs'))), '1.0.0');
});
