// The shared asset pool of the merge (part of #3770): dedupe, reference rewriting, frozen image drop, refusal.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { listFiles, tempDir } from '../convert/test/helpers.ts';
import zlib from 'node:zlib';
import { decodeEntities, isBinaryAsset, pagefindMeta, resolveReference, rewriteReferences } from './assets.ts';
import { mergeInto, parseVersions } from './versions.ts';

const VALID = `
preview: true
site: https://llm4s.org
versions:
  - { version: '1.1', label: 1.1 (latest), ref: docs-1.1-preview, base: /1.1/, kind: starlight, latest: true }
  - { version: next, label: next (main), ref: main, base: /next/, kind: starlight }
  - { version: '1.0', label: '1.0', ref: v1.0.0, base: /1.0/, kind: jekyll }
`;
const V = parseVersions(VALID);

const LOGO = Buffer.from('logo bytes');
const PHOTO = Buffer.from('photo bytes');
const OTHER = Buffer.from('other bytes');
const pooled = (b: Buffer, ext: string): string => `/_assets/${crypto.createHash('sha256').update(b).digest('hex').slice(0, 16)}.${ext}`;

/** A site with the given built files under out/site/ and a stand-in live site in _site/. */
function site(files: Record<string, string | Buffer>): { from: string; into: string; read: (f: string) => string } {
  const parent = tempDir();
  const from = path.join(parent, 'out', 'site');
  const into = path.join(parent, '_site');
  for (const [f, content] of Object.entries(files)) {
    fs.mkdirSync(path.dirname(path.join(from, f)), { recursive: true });
    fs.writeFileSync(path.join(from, f), content);
  }
  fs.mkdirSync(into, { recursive: true });
  fs.writeFileSync(path.join(into, 'index.html'), 'live');
  return { from, into, read: (f) => fs.readFileSync(path.join(into, f), 'utf8') };
}

test('identical files across versions become one pool file, and the originals are gone', () => {
  const s = site({
    '1.1/index.html': '<img src="/1.1/image_assets/logo.png"><img src="/1.1/people/a.jpg">',
    '1.1/image_assets/logo.png': LOGO,
    '1.1/people/a.jpg': PHOTO,
    'next/index.html': '<img src="/next/image_assets/logo.png"><img src="/next/people/a.jpg">',
    'next/image_assets/logo.png': LOGO,
    'next/people/a.jpg': OTHER,
    '1.0/index.html': '<img src="/1.0/image_assets/logo.png">',
    '1.0/image_assets/logo.png': LOGO,
  });
  let report: { poolFiles: number; pooledFiles: number } | undefined;
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1', 'next', '1.0'], (r) => (report = r)), []);
  assert.deepEqual(
    listFiles(s.into).filter((f) => f.startsWith('_assets/')).sort(),
    [pooled(LOGO, 'png'), pooled(PHOTO, 'jpg'), pooled(OTHER, 'jpg')].map((p) => p.slice(1)).sort(),
  );
  assert.deepEqual(report && [report.pooledFiles, report.poolFiles], [5, 3]);
  assert.equal(s.read('1.1/index.html'), `<img src="${pooled(LOGO, 'png')}"><img src="${pooled(PHOTO, 'jpg')}">`);
  assert.equal(s.read('next/index.html'), `<img src="${pooled(LOGO, 'png')}"><img src="${pooled(OTHER, 'jpg')}">`);
  assert.equal(s.read('1.0/index.html'), `<img src="${pooled(LOGO, 'png')}">`);
  for (const f of listFiles(s.into)) assert.ok(!/\.(png|jpg)$/.test(f) || f.startsWith('_assets/'), `${f} left in a version`);
  assert.equal(s.read('index.html'), 'live', 'the live site is unchanged');
  assert.deepEqual(JSON.parse(s.read('versions.json')).map((e: { version: string }) => e.version), ['1.1', 'next', '1.0']);
});

test('every reference form that names a pooled file is rewritten', () => {
  const L = pooled(LOGO, 'png');
  const P = pooled(PHOTO, 'jpg');
  const page = [
    '<head><meta property="og:image" content="https://llm4s.org/1.1/image_assets/social/card.png">',
    '<meta name="twitter:image" content="https://llm4s.org/1.1/image_assets/social/card.png">',
    '<meta name="description" content="/1.1/image_assets/social/card.png">',
    '<link rel="icon" href="../../favicon.png">',
    '<style>.hero { background: url("/1.1/img/a%20b.jpg"); }</style>',
    '<script type="application/ld+json">{"@type":"WebPage","image":"https://llm4s.org/1.1/image_assets/social/card.png","name":"/1.1/img/a b.jpg is text"}</script></head>',
    '<body><img src="../../img/a b.jpg"><img src=\'/1.1/img/a%20b.jpg\'>',
    '<img srcset="/1.1/img/a%20b.jpg 1x, ../../image_assets/social/card.png 2x" src="/1.1/img/a&#32;b.jpg">',
    '<a href="/1.1/talks/A_%26_B/slides.png?v=2#page=3">slides</a>',
    '<a href="/1.1/talks/A_&amp;_B/slides.png">again</a>',
    '<div style="background-image: url(&quot;/1.1/img/a b.jpg&quot;)">x</div>',
    '<a href="https://example.com/1.1/img/a%20b.jpg">elsewhere</a><a href="/1.1/guide/">a page</a></body>',
  ].join('\n');
  const s = site({
    '1.1/guide/intro/index.html': page,
    '1.1/_astro/site.css': '.x{background:url(../img/a%20b.jpg)} .y{background:url(\'/1.1/favicon.png\')} .z{background:url(data:image/png;base64,AAAA)}',
    '1.1/image_assets/social/card.png': LOGO,
    '1.1/favicon.png': LOGO,
    '1.1/img/a b.jpg': PHOTO,
    '1.1/talks/A_&_B/slides.png': LOGO,
    '1.1/guide/index.html': 'guide',
  });
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1']), []);
  const html = s.read('1.1/guide/intro/index.html');
  const expected = [
    `<head><meta property="og:image" content="https://llm4s.org${L}">`,
    `<meta name="twitter:image" content="https://llm4s.org${L}">`,
    '<meta name="description" content="/1.1/image_assets/social/card.png">',
    `<link rel="icon" href="${L}">`,
    `<style>.hero { background: url("${P}"); }</style>`,
    `<script type="application/ld+json">{"@type":"WebPage","image":"https://llm4s.org${L}","name":"/1.1/img/a b.jpg is text"}</script></head>`,
    `<body><img src="${P}"><img src='${P}'>`,
    `<img srcset="${P} 1x, ${L} 2x" src="${P}">`,
    `<a href="${L}?v=2#page=3">slides</a>`,
    `<a href="${L}">again</a>`,
    `<div style="background-image: url(&quot;${P}&quot;)">x</div>`,
    '<a href="https://example.com/1.1/img/a%20b.jpg">elsewhere</a><a href="/1.1/guide/">a page</a></body>',
  ].join('\n');
  assert.equal(html, expected);
  assert.equal(s.read('1.1/_astro/site.css'), `.x{background:url(${P})} .y{background:url('${L}')} .z{background:url(data:image/png;base64,AAAA)}`);
});

test('a frozen build drops the image_assets files nothing references; a feed keeps its images', () => {
  const s = site({
    '1.0/index.html': '<img src="/1.0/image_assets/used.png">',
    '1.0/feed.xml':
      '<?xml version="1.0"?><feed><entry><media:thumbnail xmlns:media="http://search.yahoo.com/mrss/" url="https://llm4s.org/1.0/image_assets/social/default.png" />' +
      '<content type="html">&lt;img src="/1.0/image_assets/used.png"&gt;</content></entry></feed>',
    '1.0/image_assets/used.png': LOGO,
    '1.0/image_assets/social/default.png': PHOTO,
    '1.0/image_assets/talks/huge.pptx': OTHER,
    '1.0/image_assets/talks/unused.jpg': OTHER,
    '1.0/assets/js/vendor/lunr.js': 'lunr',
    '1.0/other/unused.png': OTHER,
    '1.1/index.html': 'x',
    '1.1/image_assets/unlinked.png': OTHER,
  });
  let report: { droppedFiles: number; unreferencedKept: string[] } | undefined;
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1', '1.0'], (r) => (report = r)), []);
  const files = listFiles(s.into);
  assert.ok(!files.includes('1.0/image_assets/talks/huge.pptx') && !files.includes('1.0/image_assets/talks/unused.jpg'));
  assert.equal(report?.droppedFiles, 2);
  assert.ok(!files.some((f) => f.startsWith('_assets/') && f.endsWith('.pptx')), 'a dropped file is not pooled');
  // Only a frozen build's image_assets/ is dropped: elsewhere, and in a Starlight build, an unreferenced file stays put.
  assert.ok(files.includes('1.0/other/unused.png') && files.includes('1.1/image_assets/unlinked.png'));
  assert.deepEqual(report?.unreferencedKept.sort(), ['1.0/other/unused.png', '1.1/image_assets/unlinked.png']);
  const feed = s.read('1.0/feed.xml');
  assert.match(feed, new RegExp(`url="https://llm4s.org${pooled(PHOTO, 'png')}"`), 'the feed thumbnail follows its image');
  assert.match(feed, /&lt;img src="\/1.0\/image_assets\/used.png"&gt;/, 'escaped HTML in a feed is text, not rewritten');
  // ... so the image it names stays at its URL, and the page's reference to it is left alone.
  assert.ok(files.includes('1.0/image_assets/used.png'));
  assert.equal(s.read('1.0/index.html'), '<img src="/1.0/image_assets/used.png">');
});

test('free text, code, comments and scripts are never rewritten', () => {
  const page = [
    '<p>Put the logo at /1.1/img/logo.png or ../img/logo.png.</p>',
    '<pre><code>&lt;img src="/1.1/img/logo.png"&gt; url(/1.1/img/logo.png)</code></pre>',
    '<!-- <img src="/1.1/img/logo.png"> -->',
    '<script>const html = \'<img src="/1.1/img/logo.png">\';</script>',
    '<textarea><img src="/1.1/img/logo.png"></textarea>',
    '<img alt="/1.1/img/logo.png" title="url(/1.1/img/logo.png)" data-src="/1.1/img/logo.png" src="/1.1/img/logo.png">',
  ].join('\n');
  const s = site({ '1.1/index.html': page, '1.1/img/logo.png': LOGO });
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1']), []);
  assert.equal(s.read('1.1/index.html'), page.replace(/src="\/1.1\/img\/logo.png">$/, `src="${pooled(LOGO, 'png')}">`));
});

test('files a script loads by name, and Pagefind\'s index, stay where they are', () => {
  const s = site({
    '1.1/index.html': '<img src="/1.1/img/spinner.gif"><img src="/1.1/img/logo.png"><link href="/1.1/pagefind/x.pf_meta">',
    '1.1/_astro/app.js': 'load("img/spinner.gif")',
    '1.1/img/spinner.gif': OTHER,
    '1.1/img/logo.png': LOGO,
    '1.1/pagefind/x.pf_meta': PHOTO,
  });
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1']), []);
  assert.equal(s.read('1.1/index.html'), `<img src="/1.1/img/spinner.gif"><img src="${pooled(LOGO, 'png')}"><link href="/1.1/pagefind/x.pf_meta">`);
  assert.ok(listFiles(s.into).includes('1.1/img/spinner.gif') && listFiles(s.into).includes('1.1/pagefind/x.pf_meta'));
});

test('a broken reference fails the merge, listing every one, and nothing is written', () => {
  const s = site({
    '1.1/index.html': '<img src="/1.1/img/logo.png"><img src="/1.1/img/missing.png">',
    '1.1/guide/index.html': '<img src="../img/gone.jpg"><a href="/1.1/nowhere/">a page link is Astro\'s to check</a>',
    '1.1/_astro/a.css': '.x{background:url(/1.1/fonts/missing.woff2)}',
    '1.1/img/logo.png': LOGO,
    'next/index.html': '<img src="/next/img/logo.png">',
    'next/img/logo.png': LOGO,
  });
  const problems = mergeInto(V, s.from, s.into, ['1.1', 'next']);
  assert.deepEqual(problems.sort(), [
    'broken reference: 1.1/_astro/a.css: /1.1/fonts/missing.woff2 (no /1.1/fonts/missing.woff2)',
    'broken reference: 1.1/guide/index.html: ../img/gone.jpg (no /1.1/img/gone.jpg)',
    'broken reference: 1.1/index.html: /1.1/img/missing.png (no /1.1/img/missing.png)',
  ]);
  assert.deepEqual(listFiles(s.into), ['index.html'], 'nothing merged');
  assert.ok(fs.existsSync(path.join(s.from, '1.1', 'img', 'logo.png')), 'the builds are read, never changed');
  assert.equal(fs.readFileSync(path.join(s.from, '1.1', 'index.html'), 'utf8'), '<img src="/1.1/img/logo.png"><img src="/1.1/img/missing.png">');
});

test('the merge refuses a live site that already has /_assets/, and a symbolic link inside a build', () => {
  const s = site({ '1.1/index.html': 'x' });
  fs.mkdirSync(path.join(s.into, '_assets'));
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1']), ['collision: the site already has /_assets/']);
  const t = site({ '1.1/index.html': 'x' });
  fs.symlinkSync('/etc/hosts', path.join(t.from, '1.1', 'hosts.png'));
  assert.deepEqual(mergeInto(V, t.from, t.into, ['1.1']), ['1.1/hosts.png: a symbolic link in the build']);
  assert.deepEqual(listFiles(t.into), ['index.html']);
});

test('versions.yml refuses a version named _assets', () => {
  assert.throws(() => parseVersions(VALID.replace("version: next, label: next (main), ref: main, base: /next/", 'version: _assets, label: x, ref: main, base: /_assets/')), /shared asset pool/);
});

test('resolveReference: relative, root-relative, absolute on the site, encoded; null for others', () => {
  const at = '/1.1/guide/intro/index.html';
  const site = 'https://llm4s.org';
  assert.deepEqual(resolveReference('../img/a%20b.png?x=1#y', at, site), { path: '/1.1/guide/img/a b.png', absolute: false, suffix: '?x=1#y' });
  assert.deepEqual(resolveReference('/1.1/a.png', at, site), { path: '/1.1/a.png', absolute: false, suffix: '' });
  assert.deepEqual(resolveReference('https://llm4s.org/1.1/a.png', at, site), { path: '/1.1/a.png', absolute: true, suffix: '' });
  assert.deepEqual(resolveReference('//llm4s.org/1.1/a.png', at, site), { path: '/1.1/a.png', absolute: true, suffix: '' });
  for (const other of ['https://example.com/a.png', '//cdn.example.com/a.png', 'data:image/png;base64,AA', 'mailto:a@b', '#top', '', '/bad%zz.png']) {
    assert.equal(resolveReference(other, at, site), null, other);
  }
});

test('decodeEntities and isBinaryAsset', () => {
  assert.equal(decodeEntities('A_&amp;_B&#32;&#x41;&quot;&unknown;'), 'A_&_B A"&unknown;');
  for (const f of ['a.png', 'a.JPG', 'a.woff2', 'a.pdf', 'a.svg', 'a.pptx']) assert.ok(isBinaryAsset(f), f);
  for (const f of ['a.html', 'a.css', 'a.js', 'a.json', 'a.xml', 'a.txt', 'CNAME', '/1.0/', '/1.0', '/guide/v1.2']) assert.ok(!isBinaryAsset(f), f);
  assert.equal(rewriteReferences('<img src="a.png">', 'html', () => 'b.png'), '<img src="b.png">');
});

test('a > or < inside a quoted attribute does not end the tag', () => {
  const s = site({ '1.1/index.html': '<img alt="a > b < c" src="/1.1/img/logo.png">', '1.1/img/logo.png': LOGO });
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.1']), []);
  assert.equal(s.read('1.1/index.html'), `<img alt="a > b < c" src="${pooled(LOGO, 'png')}">`);
});

// A fragment of a built version (next's Events page, as Pagefind 1.6 wrote it), copied from site/out/site/next.
const FIXTURE = path.join(import.meta.dirname, 'fixtures', 'events.pf_fragment');
const BANNER = '/next/image_assets/llm4s_dev_hour/banner/llm4s-dev-hour-banner.png';

test('a file a Pagefind result shows (meta.image) stays at its URL; the page still pools its other images', () => {
  assert.ok(pagefindMeta(FIXTURE)!.includes(BANNER), 'the real fragment names the banner');
  const s = site({
    'next/events/index.html': `<img src="${BANNER}"><img src="/next/people/a.jpg">`,
    [BANNER.slice(1)]: LOGO,
    'next/people/a.jpg': PHOTO,
    'next/pagefind/fragment/en_c31c632.pf_fragment': fs.readFileSync(FIXTURE),
    'next/pagefind/pagefind.js': 'pagefind',
  });
  assert.deepEqual(mergeInto(V, s.from, s.into, ['next']), []);
  const files = listFiles(s.into);
  assert.ok(files.includes(BANNER.slice(1)), 'the search thumbnail is still there');
  assert.ok(files.includes('next/pagefind/fragment/en_c31c632.pf_fragment'));
  assert.equal(s.read('next/events/index.html'), `<img src="${BANNER}"><img src="${pooled(PHOTO, 'jpg')}">`);
});

test('an unreadable Pagefind fragment fails the merge rather than guess what it names', () => {
  const s = site({ 'next/index.html': 'x', 'next/pagefind/fragment/en_1.pf_fragment': zlib.gzipSync(Buffer.from('not a fragment')) });
  assert.match(mergeInto(V, s.from, s.into, ['next'])[0], /not a Pagefind fragment/);
  assert.deepEqual(listFiles(s.into), ['index.html']);
});

test('a frozen image_assets file whose only consumer is a script, data or text file is kept, not pruned', () => {
  const s = site({
    '1.0/index.html': '<p>no image here</p>',
    '1.0/assets/js/app.js': 'img.src = "/1.0/image_assets/spinner.gif"',
    '1.0/assets/js/search-data.json': '{"0":{"content":"see diagram%20one.png"}}',
    '1.0/site.webmanifest': '{"icons":[{"src":"/1.0/image_assets/icon-192.png"}]}',
    '1.0/llms.txt': '![logo](image_assets/logo.png)',
    '1.0/image_assets/spinner.gif': OTHER,
    '1.0/image_assets/diagram one.png': PHOTO,
    '1.0/image_assets/icon-192.png': LOGO,
    '1.0/image_assets/logo.png': LOGO,
    '1.0/image_assets/unused.png': OTHER,
  });
  let report: { droppedFiles: number; pinnedFiles: number } | undefined;
  assert.deepEqual(mergeInto(V, s.from, s.into, ['1.0'], (r) => (report = r)), []);
  const files = listFiles(s.into);
  for (const f of ['spinner.gif', 'diagram one.png', 'icon-192.png', 'logo.png']) assert.ok(files.includes(`1.0/image_assets/${f}`), f);
  assert.ok(!files.includes('1.0/image_assets/unused.png'));
  assert.deepEqual(report && [report.droppedFiles, report.pinnedFiles], [1, 4]);
});
