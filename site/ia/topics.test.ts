import { test } from 'node:test';
import assert from 'node:assert/strict';
import type { NavPage } from '../convert/src/nav.ts';
import { buildInformationArchitecture, checkPageMap, topicLink } from './topics.ts';
import type { MapRow } from './topics.ts';

function page(source: string, label: string, order: number | null = null, post = false): NavPage {
  const slug = source.replace(/\.md$/, '').replace(/(^|\/)index$/, '');
  return {
    slug,
    source,
    title: label,
    label,
    order,
    parent: null,
    grandParent: null,
    hasChildren: false,
    hidden: post,
    skipped: false,
    post: post ? { date: '2026-11-25', tags: [] } : null,
  };
}

const pages: NavPage[] = [
  page('index.md', 'Home', 1),
  page('getting-started/index.md', 'Getting Started', 2),
  page('getting-started/installation.md', 'Installation', 1),
  page('getting-started/first-example.md', 'First Example', 3),
  page('guide/index.md', 'User Guide', 1),
  page('guide/basic-usage.md', 'Basic Usage', 2),
  page('guide/providers.md', 'Providers', 1),
  page('guide/coming-from.md', 'Coming From', 1),
  page('reference/index.md', 'Reference', 1),
  page('migrations/index.md', 'Upgrading', 1),
  page('why-llm4s.md', 'Why LLM4S', 1),
  page('contribute/index.md', 'Contribute', 1),
  page('community/index.md', 'Community', 1),
  page('_posts/2026-11-25-llm4s-1.0.0.md', 'LLM4S 1.0.0', null, true),
];

const rows: MapRow[] = [
  ['Home', '', 'index.md', 'rewrite', ''],
  ['Get started', 'Path', 'getting-started/installation.md', 'trim', ''],
  ['Get started', 'Path', 'getting-started/index.md', 'rewrite', ''],
  ['Get started', 'Path', 'getting-started/first-example.md', 'keep', ''],
  ['Get started', 'Path', 'new: getting-started/configure-a-provider.md', 'new', ''],
  ['Guides', 'Section index', 'guide/index.md', 'rewrite', ''],
  ['Guides', 'Calling models', 'guide/basic-usage.md', 'keep', ''],
  ['Guides', 'Calling models', 'guide/providers.md', 'split', ''],
  ['Guides', 'Coming from another library', 'guide/coming-from.md', 'keep', ''],
  ['Reference', 'Look-up', 'reference/index.md', 'rewrite', ''],
  ['Upgrading', '', 'migrations/index.md', 'rewrite', ''],
  ['Evaluate', '', 'why-llm4s.md', 'move', ''],
  ['Project', 'Contribute', 'contribute/index.md', 'keep', ''],
  ['Community (landing layout, off the sidebar)', '', 'community/index.md', 'off', ''],
];

test('a map that matches the pages has no problems; new: rows and posts need nothing', () => {
  assert.deepEqual(checkPageMap(rows, pages), { errors: [], warnings: [] });
});

test('in the strict build (main), a page with no row fails, and so does a row naming no page', () => {
  const { errors: problems } = checkPageMap(
    rows.filter((r) => r[2] !== 'guide/providers.md').concat([['Guides', 'Agents', 'guide/agents/gone.md', 'keep', '']]),
    pages,
  );
  assert.equal(problems.length, 2);
  assert.match(problems[0], /guide\/agents\/gone\.md is not a page of docs/);
  assert.match(problems[1], /guide\/providers\.md has no row/);
  assert.throws(() => buildInformationArchitecture(rows.slice(1), pages, '/next/'), /does not match docs/);
});

test('a duplicated row and a section with no tab fail', () => {
  for (const strict of [true, false]) {
    const { errors: problems } = checkPageMap([...rows, ['Elsewhere', '', 'guide/index.md', 'keep', '']], pages, strict);
    assert.ok(problems.some((p) => /already has row 6/.test(p)));
    assert.ok(problems.some((p) => /section "Elsewhere" maps to no tab/.test(p)));
  }
});

test('an older ref (not strict): a row for a missing page is ignored, an unmapped page is placed by its folder', () => {
  // The ref has no guide/providers.md (mapped), and has guide/evaluation.md and press.md (not mapped).
  const older = pages.filter((p) => p.source !== 'guide/providers.md').concat([page('guide/evaluation.md', 'Evaluation', 5), page('press.md', 'Press', 9)]);
  const check = checkPageMap(rows, older, false);
  assert.deepEqual(check.errors, []);
  assert.deepEqual(check.warnings, [
    'guide/evaluation.md has no row in site/ia/page-map.json; placed by its folder',
    'press.md has no row in site/ia/page-map.json; placed by its folder',
  ]);
  assert.equal(checkPageMap(rows, older, true).errors.length, 3);
  const ia = buildInformationArchitecture(rows, older, '/1.0/', false);
  assert.equal(ia.warnings.length, 2);
  // guide/evaluation.md joins the group of the first mapped page of guide/: the unlabelled section index.
  assert.deepEqual(ia.topics[1].items, [
    { label: 'User Guide', slug: 'guide' },
    { label: 'Evaluation', slug: 'guide/evaluation' },
    { label: 'Calling models', collapsed: true, items: [{ label: 'Basic Usage', slug: 'guide/basic-usage' }] },
  ]);
  // press.md: its folder (the root) has only index.md, on Learn's Home.
  assert.deepEqual(ia.topics[0].items.slice(0, 2), [
    { label: 'Home', link: '/' },
    { label: 'Press', slug: 'press' },
  ]);
  assert.throws(() => buildInformationArchitecture(rows, older, '/1.0/', true), /does not match docs/);
});

test('two index pages in one group keep the map order (reference/index before api/index)', () => {
  const withApi = [...pages, page('api/index.md', 'API Reference', 0)];
  const mapRows: MapRow[] = [...rows];
  mapRows.splice(10, 0, ['Reference', 'Look-up', 'api/index.md', 'keep', '']);
  const ia = buildInformationArchitecture(mapRows, withApi, '/next/');
  assert.deepEqual(ia.topics[2].items, [
    { label: 'Reference', slug: 'reference' },
    { label: 'API Reference', slug: 'api' },
  ]);
});

test('a page whose folder has no mapped page goes to "More" on the Reference tab', () => {
  const older = [...pages, page('legacy/old.md', 'Old page', 1)];
  const ia = buildInformationArchitecture(rows, older, '/1.0/', false);
  assert.deepEqual(ia.topics[2].items.at(-1), { label: 'More', collapsed: true, items: [{ label: 'Old page', slug: 'legacy/old' }] });
  assert.deepEqual(ia.trail['legacy/old'], ['Reference', 'More']);
});



test('six tabs, groups in map order, index first then nav_order; off pages and posts on no tab', () => {
  const { topics, offSidebar, trail } = buildInformationArchitecture(rows, pages, '/next/');
  assert.deepEqual(
    topics.map((t) => [t.label, t.link]),
    [
      ['Learn', '/next/getting-started/'],
      ['Guides', '/next/guide/'],
      ['Reference', '/next/reference/'],
      ['Upgrade', '/next/migrations/'],
      ['Evaluate', '/next/why-llm4s/'],
      ['Project', '/next/contribute/'],
    ],
  );
  const learn = topics[0].items;
  assert.deepEqual(learn[0], { label: 'Home', link: '/' });
  assert.deepEqual(learn[1], {
    label: 'Get started',
    items: [
      { label: 'Getting Started', slug: 'getting-started' },
      { label: 'Installation', slug: 'getting-started/installation' },
      { label: 'First Example', slug: 'getting-started/first-example' },
    ],
  });
  // The "Coming from another library" group of Guides is a section of Learn.
  assert.deepEqual(learn[2], { label: 'Coming from another library', items: [{ label: 'Coming From', slug: 'guide/coming-from' }] });
  assert.deepEqual(topics[1].items, [
    { label: 'User Guide', slug: 'guide' },
    {
      label: 'Calling models',
      collapsed: true,
      items: [
        { label: 'Providers', slug: 'guide/providers' },
        { label: 'Basic Usage', slug: 'guide/basic-usage' },
      ],
    },
  ]);
  assert.deepEqual(offSidebar.sort(), ['/_posts/2026-11-25-llm4s-1.0.0', '/community']);
  assert.deepEqual(trail['guide/providers'], ['Guides', 'Calling models']);
  assert.deepEqual(trail['getting-started/installation'], ['Learn', 'Get started']);
});

test('a tab link reaches starlight-sidebar-topics without the base, which the plugin adds (#3784)', () => {
  assert.equal(topicLink('/next/guide/', '/next/'), '/guide/');
  assert.equal(topicLink('/1.1/getting-started/', '/1.1/'), '/getting-started/');
  assert.equal(topicLink('/next/', '/next/'), '/');
  assert.equal(topicLink('https://example.org/x/', '/next/'), 'https://example.org/x/');
});
