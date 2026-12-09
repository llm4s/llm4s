// End to end: the fixture docs tree (fixtures/site/docs) converted as a ref would be, every output file compared with
// fixtures/site/expected. Each construct the converter handles appears in at least one fixture page.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { convertSite, editUrlOf, isSafeBase, needsComponents, placeholderPage, redirectFile, redirectsOf, slugField, slugOf } from '../src/convert.ts';
import { readSite, splitFrontMatter } from '../src/jekyll.ts';
import { readManifest } from '../src/manifest.ts';
import { renderReport } from '../src/report.ts';
import { FIXTURES, assertFixture, listFiles, tempDir, UPDATE } from './helpers.ts';

const SITE = path.join(FIXTURES, 'site');

function convertFixture() {
  const out = tempDir();
  const result = convertSite({
    src: path.join(SITE, 'docs'),
    out: path.join(out, 'content'),
    publicDir: path.join(out, 'public'),
    dataDir: path.join(out, 'generated'),
    base: '/next/',
    manifest: readManifest(path.join(SITE, 'manifest.yml')),
    now: new Date('2026-12-01T00:00:00Z'),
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
  assert.deepEqual(result.assets, ['/image_assets/diagram.png', '/image_assets/social/default.png', '/image_assets/social/guide.png']);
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

test('a literal .html alias is a static redirect page in public/, beside the directory-style redirect', () => {
  const { out, result } = convertFixture();
  assert.deepEqual(result.htmlRedirects, { '/reference/contributing.html': '/next/contribute/contributing/' });
  assert.equal(result.redirects['/reference/contributing'], '/next/contribute/contributing/');
  assert.equal(result.redirects['/reference/contributing.html'], undefined, 'Astro would make it a directory');
  const file = fs.readFileSync(path.join(out, 'public', 'reference', 'contributing.html'), 'utf8');
  assert.equal(file, redirectFile('/next/contribute/contributing/'));
  assert.match(file, /<meta http-equiv="refresh" content="0; url=\/next\/contribute\/contributing\/">/);
});

test('every converted page edits its docs/ source; a placeholder has no edit link', () => {
  const { out } = convertFixture();
  const fm = (f: string) => fs.readFileSync(path.join(out, 'content', f), 'utf8').split('\n---')[0];
  const edit = (rel: string) => `editUrl: https://github.com/llm4s/llm4s/edit/main/docs/${rel}`;
  assert.ok(fm('guide/agents/memory.md').includes(edit('guide/agents/memory.md')), 'an ordinary page');
  assert.ok(fm('reference/contributing.md').includes(edit('reference/contributing.md')), 'a permalink page');
  assert.ok(fm('news/2026-11-25-llm4s-1.0.0.md').includes(edit('_posts/2026-11-25-llm4s-1.0.0.md')), 'a post');
  assert.ok(fm('index.md').includes('editUrl: false'), 'the placeholder');
  const site = readSite(path.join(SITE, 'docs'));
  assert.equal(editUrlOf(site.pages.find((p) => p.rel === 'reference/contributing.md')!), 'https://github.com/llm4s/llm4s/edit/main/docs/reference/contributing.md');
});

test('an empty front matter block makes a page, titled by its H1; a Markdown file without one is reported', () => {
  assert.deepEqual(splitFrontMatter('---\n---\n# T\n'), { frontMatter: {}, body: '# T\n' });
  assert.deepEqual(splitFrontMatter('---\r\n---\r\nx'), { frontMatter: {}, body: 'x' });
  assert.equal(splitFrontMatter('# T\n').frontMatter, null);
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
