// Link rewriting: fixtures/links/<case>.md rewritten as if on the fixture page guide/agents/memory.md (Jekyll URL
// /guide/agents/memory.html) for the version /next/, compared with <case>.expected.md.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { newUrlOf } from '../src/convert.ts';
import { readSite } from '../src/jekyll.ts';
import { rewriteLinks, rewriteTarget } from '../src/links.ts';
import type { LinkContext } from '../src/links.ts';
import { FIXTURES, assertFixture, fixturePairs } from './helpers.ts';

const site = readSite(path.join(FIXTURES, 'site', 'docs'));
const page = site.pages.find((p) => p.rel === 'guide/agents/memory.md')!;
const context = (): LinkContext => ({ site, base: '/next/', newUrl: (p) => newUrlOf('/next/', p), usedAssets: new Set() });

for (const { name, input, expectedFile } of fixturePairs('links')) {
  test(`links: ${name}`, () => {
    const ctx = context();
    const r = rewriteLinks(ctx, page, input);
    assert.deepEqual(r.errors, []);
    assertFixture(expectedFile, `${r.output}<!-- files copied: ${[...ctx.usedAssets].join(', ')} -->\n`);
  });
}

test('a link to no page or file fails, naming where it resolved', () => {
  const r = rewriteLinks(context(), page, '[x](../nowhere) and [y](/guide/agents/memory.md)');
  assert.deepEqual(r.errors, [
    'link ../nowhere resolves to /guide/nowhere, which no page or file of docs/ serves',
    "link /guide/agents/memory.md names a page's .md source, which Jekyll serves as a 404: drop the .md",
  ]);
  assert.equal(r.output, '[x](../nowhere) and [y](/guide/agents/memory.md)');
});

test('a relative link resolves against the permalink, not the source folder', () => {
  const contributing = site.pages.find((p) => p.rel === 'reference/contributing.md')!;
  assert.deepEqual(rewriteTarget(context(), contributing, '../guide/'), { target: '/next/guide/' });
  assert.deepEqual(rewriteTarget(context(), contributing, 'contributing#x'), { target: '/next/contribute/contributing/#x' });
});

test('an empty link and a bare fragment stay as they are', () => {
  assert.deepEqual(rewriteTarget(context(), page, ''), { target: '' });
  assert.deepEqual(rewriteTarget(context(), page, '#'), { target: '#' });
});

test('an asset with an escaped name is found by its decoded name and linked by its encoded one', () => {
  // Files with `#`, `@`, `&` and a space in their names; only `assets` is read for a file link.
  const names = ['/img/plot#one.png', '/img/banner@2x.jpg', '/img/AI_&_Hardware/a.jpg', '/img/two words.png'];
  const ctx: LinkContext = { ...context(), site: { ...site, assets: new Set([...site.assets, ...names]) } };
  const cases: Array<[string, string]> = [
    ['/img/plot%23one.png', '/next/img/plot%23one.png'],
    ['/img/banner%402x.jpg', '/next/img/banner%402x.jpg'],
    ['/img/AI_%26_Hardware/a.jpg', '/next/img/AI_%26_Hardware/a.jpg'],
    ['/img/two%20words.png', '/next/img/two%20words.png'],
    ['/img/banner@2x.jpg', '/next/img/banner%402x.jpg'],
  ];
  for (const [link, want] of cases) assert.deepEqual(rewriteTarget(ctx, page, link), { target: want }, link);
  assert.deepEqual([...ctx.usedAssets].sort(), [...names].sort());
});
