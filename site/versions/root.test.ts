// The site's root at the cutover (#3785): redirects from the unversioned URLs, robots.txt, the sitemap index, the feeds.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { tempDir } from '../convert/test/helpers.ts';
import { filesOf, redirectsOf, writeRoot } from './root.ts';
import type { PathMap } from './root.ts';
import { parseVersions } from './versions.ts';

const V = parseVersions(`
preview: false
site: https://llm4s.org
versions:
  - { version: '1.1', label: 1.1 (latest), ref: v1.1.0, base: /1.1/, kind: starlight, latest: true }
  - { version: next, label: next (main), ref: main, base: /next/, kind: starlight }
`);

const page = (base: string, source: string, liveUrl: string, slug: string, redirectFrom: string[] = []) => ({ source, liveUrl, url: `${base}${slug}`, redirectFrom });
const LATEST: PathMap = {
  base: '/1.1/',
  pages: [
    page('/1.1/', 'docs/index.md', '/', ''),
    page('/1.1/', 'docs/404.md', '/404.html', '404/'),
    page('/1.1/', 'docs/guide/agents.md', '/guide/agents.html', 'guide/agents/', ['/old/agents']),
    page('/1.1/', 'docs/_posts/2026-11-25-one.md', '/news/2026/11/25/one/', 'news/2026/11/25/one/'),
  ],
};
const NEXT: PathMap = {
  base: '/next/',
  pages: [page('/next/', 'docs/guide/agents.md', '/guide/agents.html', 'guide/agents/'), page('/next/', 'docs/guide/new.md', '/guide/new.html', 'guide/new/')],
};

function site(): { root: string; docs: string } {
  const root = tempDir();
  const put = (rel: string, text = 'x'): void => {
    fs.mkdirSync(path.dirname(path.join(root, rel)), { recursive: true });
    fs.writeFileSync(path.join(root, rel), text);
  };
  for (const m of [LATEST, NEXT]) for (const p of m.pages) put(`${p.url.slice(1)}index.html`);
  put('1.1/404.html', 'not found');
  put('1.1/sitemap-0.xml');
  put('1.1/sitemap-index.xml');
  put('scaladoc-sitemap.xml');
  put('llms.txt', 'kept');
  const docs = path.join(tempDir(), 'docs');
  fs.mkdirSync(path.join(docs, '_posts'), { recursive: true });
  fs.writeFileSync(path.join(docs, '_posts', '2026-11-25-one.md'), '---\ntitle: "One & two"\ndescription: d\ntags: [release]\ndate: 2026-11-25 09:00:00 +0000\n---\nbody\n');
  fs.mkdirSync(path.join(docs, 'image_assets', 'social'), { recursive: true });
  fs.writeFileSync(path.join(docs, 'image_assets', 'social', 'default.png'), 'png');
  fs.writeFileSync(path.join(docs, 'image_assets', 'deck.pptx'), 'no page names this');
  put(`_assets/${crypto.createHash('sha256').update('png').digest('hex').slice(0, 16)}.png`, 'png');
  return { root, docs };
}

test('a URL is served by an index.html, or by both spellings of a page', () => {
  assert.deepEqual(filesOf('/'), ['index.html']);
  assert.deepEqual(filesOf('/guide/'), ['guide/index.html']);
  assert.deepEqual(filesOf('/guide/a.html'), ['guide/a.html', 'guide/a/index.html']);
  assert.deepEqual(filesOf('/guide/a'), ['guide/a.html', 'guide/a/index.html']);
});

test('the latest version wins a redirect; next takes only the pages the latest does not have', () => {
  const r = redirectsOf([LATEST, NEXT]);
  assert.equal(r.get('guide/agents.html'), '/1.1/guide/agents/');
  assert.equal(r.get('old/agents/index.html'), '/1.1/guide/agents/');
  assert.equal(r.get('guide/new.html'), '/next/guide/new/');
});

test('the root: redirects, the latest 404, robots.txt, a sitemap index, the feeds and the old asset addresses; nothing the site has is replaced', () => {
  const { root, docs } = site();
  assert.deepEqual(writeRoot(V, root, [LATEST, NEXT], docs), []);
  const read = (rel: string): string => fs.readFileSync(path.join(root, rel), 'utf8');
  assert.match(read('index.html'), /url=\/1\.1\/"/);
  assert.match(read('guide/agents.html'), /rel="canonical" href="https:\/\/llm4s\.org\/1\.1\/guide\/agents\/"/);
  assert.equal(read('404.html'), 'not found');
  assert.ok(!fs.existsSync(path.join(root, '404/index.html')));
  assert.equal(read('llms.txt'), 'kept');
  assert.match(read('robots.txt'), /^Sitemap: https:\/\/llm4s\.org\/sitemap\.xml$/m);
  const locs = [...read('sitemap.xml').matchAll(/<loc>([^<]+)<\/loc>/g)].map((m) => m[1]);
  assert.deepEqual(locs, ['https://llm4s.org/1.1/sitemap-0.xml', 'https://llm4s.org/scaladoc-sitemap.xml']);
  const feed = read('feed.xml');
  assert.match(feed, /<title>One &amp; two<\/title><link href="https:\/\/llm4s\.org\/1\.1\/news\/2026\/11\/25\/one\/"/);
  assert.match(feed, /<id>https:\/\/llm4s\.org\/news\/2026\/11\/25\/one<\/id>/);
  assert.match(feed, /<author><name>LLM4S Foundation<\/name><\/author>/);
  assert.ok(fs.existsSync(path.join(root, 'feed/by_tag/release.xml')));
  assert.equal(read('image_assets/social/default.png'), 'png');
  assert.ok(!fs.existsSync(path.join(root, 'image_assets/deck.pptx')));
});

test('a redirect to a page the site does not have is a problem', () => {
  const { root, docs } = site();
  fs.rmSync(path.join(root, 'next/guide/new'), { recursive: true });
  assert.match(writeRoot(V, root, [LATEST, NEXT], docs).join('\n'), /guide\/new\.html -> \/next\/guide\/new\/: no such page/);
});
