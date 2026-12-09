// The page-level pieces: the title taken from the level-1 heading, Jekyll's URLs (permalinks, index pages, posts in
// UTC) and the navigation tree built from nav_order, parent and grand_parent.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { extractTitle, shareImage } from '../src/convert.ts';
import { pageUrls, postDate, splitFrontMatter } from '../src/jekyll.ts';
import { buildSidebar, findParent } from '../src/nav.ts';
import type { NavPage } from '../src/nav.ts';
import { inlineText } from '../src/markdown.ts';
import { assertFixture, fixturePairs } from './helpers.ts';

for (const { name, input, expectedFile } of fixturePairs('title')) {
  test(`title: ${name}`, () => {
    const r = extractTitle(input);
    assertFixture(expectedFile, `title: ${r.title}\nid: ${r.titleId}\nmore level-1 headings: ${r.extraH1}\n---\n${r.body}`);
  });
}

test('a page with no level-1 heading has no title from its body', () => {
  assert.deepEqual(extractTitle('Just text.\n'), { title: null, body: 'Just text.\n', extraH1: 0, titleId: null });
});

test('inline Markdown is reduced to its text', () => {
  assert.equal(inlineText('The `Agent` **runtime**, [docs](x) and <b>HTML</b> \\*'), 'The Agent runtime, docs and HTML *');
  assert.equal(inlineText('snake_case_name stays'), 'snake_case_name stays');
});

test('Jekyll URLs: pages, index pages, permalinks and posts', () => {
  assert.deepEqual(pageUrls('guide/providers.md', {}), { url: '/guide/providers.html', accepted: ['/guide/providers.html', '/guide/providers'] });
  assert.deepEqual(pageUrls('guide/agents/index.md', {}).url, '/guide/agents/');
  assert.ok(pageUrls('guide/agents/index.md', {}).accepted.includes('/guide/agents/index.html'));
  assert.deepEqual(pageUrls('index.md', {}).url, '/');
  assert.deepEqual(pageUrls('rfcs/README.md', { permalink: '/rfcs/' }).accepted.sort(), ['/rfcs', '/rfcs/', '/rfcs/index', '/rfcs/index.html']);
  assert.deepEqual(pageUrls('reference/release.md', { permalink: '/contribute/release' }).accepted, ['/contribute/release', '/contribute/release.html']);
  assert.equal(pageUrls('404.md', { permalink: '/404.html' }).url, '/404.html');
  assert.equal(pageUrls('_posts/2026-11-25-llm4s-1.0.0.md', {}).url, '/news/2026/11/25/llm4s-1.0.0/');
});

test("a post's URL takes its date in UTC, as timezone: Etc/UTC makes Jekyll read it", () => {
  const file: [string, string, string] = ['2026', '11', '25'];
  assert.deepEqual(postDate({}, file), file);
  assert.deepEqual(postDate({ date: '2026-11-26 09:00:00 +0000' }, file), ['2026', '11', '26']);
  assert.deepEqual(postDate({ date: '2026-11-25 23:30:00 -0500' }, file), ['2026', '11', '26']);
  assert.deepEqual(postDate({ date: '2026-11-27' }, file), ['2026', '11', '27']);
});

test('front matter is YAML 1.2: dates stay strings, as Liquid prints them', () => {
  const { frontMatter, body } = splitFrontMatter('---\ntitle: T\ndate: 2026-11-25\n---\nBody\n');
  assert.deepEqual(frontMatter, { title: 'T', date: '2026-11-25' });
  assert.equal(body, 'Body\n');
  assert.equal(splitFrontMatter('No front matter').frontMatter, null);
});

test("the share image is the page's own, else the most specific default's", () => {
  const site = {
    config: {
      defaults: [
        { scope: { path: '' }, values: { image: { path: '/d.png' } } },
        { scope: { path: 'guide' }, values: { image: '/g.png' } },
        { scope: { path: '', type: 'posts' }, values: { image: { path: '/p.png' } } },
      ],
    },
  } as never;
  const page = (rel: string, fm = {}, isPost = false) => ({ rel, frontMatter: fm, isPost }) as never;
  assert.deepEqual(shareImage(site, page('index.md')), { path: '/d.png' });
  assert.deepEqual(shareImage(site, page('guide/agents.md')), { path: '/g.png' });
  assert.deepEqual(shareImage(site, page('guides.md')), { path: '/d.png' });
  assert.deepEqual(shareImage(site, page('_posts/x.md', {}, true)), { path: '/p.png' });
  assert.deepEqual(shareImage(site, page('guide/a.md', { image: '/own.png' })), { path: '/own.png' });
});

function nav(source: string, label: string, extra: Partial<NavPage> = {}): NavPage {
  return {
    slug: source.replace(/\.md$/, '').replace(/(^|\/)index$/, ''),
    source,
    title: label,
    label,
    order: null,
    parent: null,
    grandParent: null,
    hasChildren: false,
    hidden: false,
    skipped: false,
    post: null,
    ...extra,
  };
}

test('the sidebar keeps the just-the-docs tree, in nav_order, with each parent page first in its group', () => {
  const pages = [
    nav('index.md', 'Home', { order: 1 }),
    nav('reference/index.md', 'Reference', { order: 5, hasChildren: true }),
    nav('guide/index.md', 'User Guide', { order: 2, hasChildren: true }),
    nav('guide/b.md', 'B', { order: 2, parent: 'User Guide' }),
    nav('guide/a.md', 'A', { order: 1, parent: 'User Guide', hasChildren: true }),
    nav('guide/a/x.md', 'X', { parent: 'A', grandParent: 'User Guide' }),
    nav('reference/a.md', 'A', { order: 1, parent: 'Reference' }),
    nav('hidden.md', 'Hidden', { hidden: true }),
    nav('orphan.md', 'Orphan', { parent: 'Nowhere' }),
  ];
  const { sidebar, orphans } = buildSidebar(pages);
  assert.deepEqual(sidebar, [
    { label: 'Home', link: '/' },
    {
      label: 'User Guide',
      collapsed: true,
      items: [
        { label: 'User Guide', slug: 'guide' },
        { label: 'A', collapsed: true, items: [{ label: 'A', slug: 'guide/a' }, { label: 'X', slug: 'guide/a/x' }] },
        { label: 'B', slug: 'guide/b' },
      ],
    },
    { label: 'Reference', collapsed: true, items: [{ label: 'Reference', slug: 'reference' }, { label: 'A', slug: 'reference/a' }] },
    { label: 'Orphan', slug: 'orphan' },
  ]);
  assert.deepEqual(orphans, ['orphan.md: parent "Nowhere" not found']);
});

test('grand_parent picks between two parents with the same title', () => {
  const a = nav('a/index.md', 'Overview', { parent: 'Guide' });
  const b = nav('b/index.md', 'Overview', { parent: 'Reference' });
  const child = nav('b/x.md', 'X', { parent: 'Overview', grandParent: 'Reference' });
  assert.equal(findParent([a, b, child], child), b);
});
