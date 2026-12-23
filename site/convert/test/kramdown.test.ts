// kramdown attribute lines, callouts, the TOC, lead paragraphs, labels and heading ids: each fixtures/kramdown/<case>.md
// converted and compared with <case>.expected.md, whose last lines list the warnings the case gives.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { convertKramdown, parseAttrs } from '../src/kramdown.ts';
import { assertFixture, fixturePairs } from './helpers.ts';

for (const { name, input, expectedFile } of fixturePairs('kramdown')) {
  test(`kramdown: ${name}`, () => {
    const r = convertKramdown(input);
    assert.deepEqual(r.errors, []);
    const warnings = r.warnings.length ? `<!-- warnings:\n${r.warnings.join('\n')}\n-->\n` : '';
    assertFixture(expectedFile, r.output + warnings);
  });
}

test('an attribute list is read into classes, an id, the TOC marker and the rest', () => {
  assert.deepEqual(parseAttrs(' .no_toc .text-delta '), { classes: ['no_toc', 'text-delta'], toc: false, other: [] });
  assert.deepEqual(parseAttrs('toc'), { classes: [], toc: true, other: [] });
  assert.deepEqual(parseAttrs('#x .note k="v"'), { classes: ['note'], id: 'x', toc: false, other: ['k="v"'] });
});

test('a page without attribute lines is unchanged', () => {
  const text = '# T\n\nPara with {braces} and `{: .note }` in code.\n\n> quote\n';
  assert.equal(convertKramdown(text).output, text);
});
