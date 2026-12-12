// Liquid rendered as Jekyll renders it: fixtures/liquid/<case>.md rendered as the page guide/index.md of the fixture
// site, compared with <case>.expected.md, whose last lines list the warnings.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { readSite } from '../src/jekyll.ts';
import { createLiquid, relativeUrl, renderLiquid } from '../src/liquid.ts';
import { FIXTURES, assertFixture, fixturePairs } from './helpers.ts';

const site = readSite(path.join(FIXTURES, 'site', 'docs'));
const liquid = createLiquid(site, new Date('2026-12-01T00:00:00Z'));
const page = { title: 'User Guide', url: '/guide/' };

for (const { name, input, expectedFile } of fixturePairs('liquid')) {
  test(`liquid: ${name}`, () => {
    const r = renderLiquid(liquid, input, page);
    assert.deepEqual(r.errors, []);
    const warnings = r.warnings.length ? `<!-- warnings:\n${r.warnings.join('\n')}\n-->\n` : '';
    assertFixture(expectedFile, r.output + warnings);
  });
}

test('Liquid that does not parse fails the page', () => {
  const r = renderLiquid(liquid, 'x {% if %} y', page);
  assert.equal(r.errors.length, 1);
  assert.match(r.errors[0], /^Liquid failed/);
});

test('an unknown filter fails the page, as an unrendered construct would', () => {
  const r = renderLiquid(liquid, '{{ "x" | no_such_filter }}', page);
  assert.match(r.errors.join(), /undefined filter: no_such_filter/);
});

test('an include that does not exist fails the page', () => {
  const r = renderLiquid(liquid, '{% include missing.html %}', page);
  assert.match(r.errors.join(), /Liquid failed/);
});

test('relative_url roots a path and leaves an absolute URL alone', () => {
  assert.equal(relativeUrl('/a/'), '/a/');
  assert.equal(relativeUrl('a'), '/a');
  assert.equal(relativeUrl('https://x.org/a'), 'https://x.org/a');
  assert.equal(relativeUrl('/a', '/base'), '/base/a');
});
