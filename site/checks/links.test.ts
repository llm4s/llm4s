// checks/links.ts (#3784): the links the theme adds around the content, on a small fixture version.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { tempDir } from '../convert/test/helpers.ts';
import { checkLinks, problemOf, urlsOf } from './links.ts';
import type { LinkContext } from './links.ts';

function write(root: string, rel: string, text: string): void {
  fs.mkdirSync(path.dirname(path.join(root, rel)), { recursive: true });
  fs.writeFileSync(path.join(root, rel), text);
}

function fixture(): LinkContext {
  const root = tempDir();
  write(root, 'next/index.html', '<html><head><link rel="canonical" href="https://llm4s.org/next/"></head><body></body></html>');
  write(root, 'next/guide/x/index.html', '<html><head><meta property="og:image" content="https://llm4s.org/next/img/card.png"></head></html>');
  write(root, 'next/img/card.png', 'png');
  write(root, 'next/_astro/a.css', '');
  return { root, base: '/next/', bases: ['/next/', '/1.1/', '/1.0/'] };
}

test('urlsOf reads href, src and the share image, not text', () => {
  const html =
    '<head><meta property="og:image" content="https://llm4s.org/next/a.png"><link href="/next/_astro/a.css"></head>' +
    '<body><a href="/next/x/?a=1&amp;b=2">x</a><img src="i.png"><code>&lt;a href="/nope/"&gt;</code></body>';
  assert.deepEqual(urlsOf(html).sort(), ['/next/_astro/a.css', '/next/x/?a=1&b=2', 'https://llm4s.org/next/a.png', 'i.png'].sort());
});

test('a path of the version resolves to a file of the build; a folder to its index.html', () => {
  const ctx = fixture();
  assert.equal(problemOf(ctx, '/next/', '/next/guide/x/'), null);
  assert.equal(problemOf(ctx, '/next/', '/next/guide/x/#part'), null);
  assert.equal(problemOf(ctx, '/next/', 'https://llm4s.org/next/img/card.png'), null);
  assert.equal(problemOf(ctx, '/next/guide/x/', '../../img/card.png'), null);
  assert.match(problemOf(ctx, '/next/', '/next/guide/y/') ?? '', /names nothing the build serves/);
  assert.match(problemOf(ctx, '/next/', 'https://llm4s.org/next/next/guide/') ?? '', /names nothing the build serves/);
  assert.match(problemOf(ctx, '/next/', '/next/guide/x') ?? '', /names nothing/, 'a page is served at its folder only');
});

test("the live site's shared paths, another version, other sites and anchors are not this version's", () => {
  const ctx = fixture();
  for (const u of ['/', 'https://llm4s.org/', '/versions.json', 'https://llm4s.org/scaladoc/org/llm4s/A.html', '/llms.txt', 'https://llm4s.org/feed.xml', '/1.1/guide/', '/1.0/x.html', 'https://github.com/llm4s/llm4s', 'mailto:a@b.c', '#top', '//cdn.example/x.js', 'data:image/png;base64,AA']) {
    assert.equal(problemOf(ctx, '/next/', u), null, u);
  }
});

test('a page of no version is an error: a live Jekyll URL, or a version not in versions.yml', () => {
  const ctx = fixture();
  assert.match(problemOf(ctx, '/next/', '/guide/agents/') ?? '', /in no version of the site/);
  assert.match(problemOf(ctx, '/next/', 'https://llm4s.org/guide/agents.html') ?? '', /in no version of the site/);
  assert.match(problemOf(ctx, '/next/', '/2.0/guide/') ?? '', /in no version of the site/);
});

test('checkLinks reports each broken link once per page, and ignores the 404 page canonical', () => {
  const ctx = fixture();
  write(ctx.root, 'next/guide/z/index.html', '<a href="/next/gone/">a</a><a href="/next/gone/">b</a><a href="/next/guide/x/">ok</a>');
  write(ctx.root, 'next/404.html', '<html><head><link rel="canonical" href="https://llm4s.org/next/404/"></head></html>');
  const r = checkLinks(ctx);
  assert.deepEqual(r.problems, ['next/guide/z/index.html: /next/gone/ names nothing the build serves']);
  assert.equal(r.pages, 4);
});
