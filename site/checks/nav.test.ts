// checks/nav.ts (#3784): every page on a tab but those the page map takes off, on a small fixture version.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { tempDir } from '../convert/test/helpers.ts';
import { checkNav, navLinks, slugOf } from './nav.ts';

const TABS = '<nav class="llm4s-tabs header-tabs" aria-label="Documentation sections"><ul><li><a href="/next/guide/">Guides</a></li></ul></nav>';
const sidebar = (...links: string[]) =>
  `<nav class="sidebar"><ul class="top-level"><li><details><summary>G</summary><ul>${links.map((l) => `<li><a href="${l}">x</a></li>`).join('')}</ul></details></li></ul></nav>`;

function page(root: string, rel: string, body: string): void {
  const f = path.join(root, 'next', rel);
  fs.mkdirSync(path.dirname(f), { recursive: true });
  fs.writeFileSync(f, `<html><head><title>t</title></head><body>${body}</body></html>`);
}

function fixture(): string {
  const root = tempDir();
  page(root, 'guide/index.html', TABS + sidebar('/next/guide/', '/next/guide/a/'));
  page(root, 'guide/a/index.html', TABS + sidebar('/next/guide/', '/next/guide/a/'));
  page(root, 'community/index.html', TABS);
  page(root, '404.html', TABS);
  fs.mkdirSync(path.join(root, 'next', 'old'), { recursive: true });
  fs.writeFileSync(path.join(root, 'next', 'old', 'index.html'), '<html><head><meta http-equiv="refresh" content="0;url=/next/guide/"></head></html>');
  return root;
}

test('navLinks reads the tabs and the sidebar, not the page body', () => {
  const html = TABS + sidebar('/next/guide/a/') + '<main><a href="/next/elsewhere/">in the text</a></main>';
  assert.deepEqual(navLinks(html), { tabs: ['/next/guide/'], sidebar: ['/next/guide/a/'], landing: [] });
  const landing = TABS + '<main><div class="llm4s-landing not-content"><div><a href="/next/guide/a/">card</a></div></div></main>';
  assert.deepEqual(navLinks(landing).landing, ['/next/guide/a/']);
});

test("a landing page's cards lead on like a sidebar; the pages they reach lead on with their own sidebars", () => {
  const root = fixture();
  page(root, 'guide/index.html', TABS + '<div class="llm4s-landing not-content"><a href="/next/guide/a/">A</a></div>');
  page(root, 'guide/b/index.html', TABS + sidebar('/next/guide/a/', '/next/guide/b/'));
  page(root, 'guide/a/index.html', TABS + sidebar('/next/guide/a/', '/next/guide/b/'));
  assert.deepEqual(checkNav(root, '/next/', ['/community']).problems, []);
});

test('slugOf: a link or a page path as its slug under the version', () => {
  assert.equal(slugOf('/next/guide/a/#x', '/next/'), '/guide/a');
  assert.equal(slugOf('https://llm4s.org/next/', '/next/'), '/');
  assert.equal(slugOf('/next/guide/a/index.html', '/next/'), '/guide/a');
  assert.equal(slugOf('/1.1/guide/', '/next/'), null);
});

test('every page on a tab, or off by the page map, passes; the 404 page and redirects are not pages', () => {
  const r = checkNav(fixture(), '/next/', ['/community', '/404']);
  assert.deepEqual(r.problems, []);
  assert.deepEqual([r.pages, r.reachable, r.off], [3, 2, 1]);
});

test('a page on no tab and not off fails', () => {
  const root = fixture();
  page(root, 'guide/b/index.html', TABS);
  assert.deepEqual(checkNav(root, '/next/', ['/community']).problems, [
    'guide/b/index.html: no tab, or sidebar of a page reached from one, links it; give it a row on a tab in site/ia/page-map.json, or mark it off',
  ]);
});

test("a tab's landing page with no sidebar leaves its children unreachable, though their own sidebars link them (#3784)", () => {
  const root = fixture();
  page(root, 'guide/index.html', TABS);
  assert.deepEqual(checkNav(root, '/next/', ['/community']).problems, [
    'guide/a/index.html: no tab, or sidebar of a page reached from one, links it; give it a row on a tab in site/ia/page-map.json, or mark it off',
  ]);
});

test('a page linked only from the sidebar of a page nobody reaches is unreachable (#3784)', () => {
  const root = fixture();
  page(root, 'orphan/index.html', TABS + sidebar('/next/orphan/', '/next/orphan/child/'));
  page(root, 'orphan/child/index.html', TABS + sidebar('/next/orphan/', '/next/orphan/child/'));
  assert.deepEqual(
    checkNav(root, '/next/', ['/community']).problems.map((p) => p.split(':')[0]),
    ['orphan/index.html', 'orphan/child/index.html'],
  );
});

test('a page off the tabs that a sidebar links, a tab to no page and a tab out of the version fail', () => {
  const root = fixture();
  assert.match(checkNav(root, '/next/', ['/community', '/guide/a']).problems.join('\n'), /guide\/a\/index.html: the page map takes it off the tabs, but a sidebar links it/);
  page(root, 'guide/index.html', TABS.replace('/next/guide/', '/next/next/guide/') + sidebar('/next/guide/', '/next/guide/a/'));
  assert.match(checkNav(root, '/next/', ['/community']).problems.join('\n'), /a tab links \/next\/next\/guide\/, which is no page/);
  page(root, 'community/index.html', TABS.replace('/next/guide/', '/guide/'));
  assert.match(checkNav(root, '/next/', ['/community']).problems.join('\n'), /a tab links \/guide\/, outside \/next\//);
});
