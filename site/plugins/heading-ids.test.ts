// The heading-id plugin, run in Astro's own Sätteri Markdown processor (the one the site builds with), against the ids
// kramdown gives the same headings. fixtures/kramdown-headings.ids comes from Ruby kramdown: kramdown-ids.rb.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createSatteriMarkdownProcessor } from '@astrojs/markdown-satteri';
import { headingIds, kramdownIds, kramdownSlug } from './heading-ids.ts';

const FIXTURES = path.join(path.dirname(fileURLToPath(import.meta.url)), 'fixtures');

async function render(md: string): Promise<{ html: string; headings: Array<{ slug: string; text: string }> }> {
  const processor = await createSatteriMarkdownProcessor({ mdastPlugins: [headingIds()], syntaxHighlight: false } as never);
  const r = await processor.render(md, {} as never);
  return { html: r.code, headings: r.metadata.headings };
}

test('every heading gets the id kramdown gives it', async () => {
  const md = fs.readFileSync(path.join(FIXTURES, 'kramdown-headings.md'), 'utf8');
  const want = fs.readFileSync(path.join(FIXTURES, 'kramdown-headings.ids'), 'utf8').trim().split('\n');
  const { html, headings } = await render(md);
  const got = [...html.matchAll(/<h[1-6] id="([^"]*)"/g)].map((m) => m[1]);
  assert.deepEqual(got, want);
  // Astro's own heading-id plugin keeps them, so the table of contents links them too.
  assert.deepEqual(
    headings.map((h) => h.slug),
    want,
  );
});

test('an explicit {#id} is taken out of the heading text', async () => {
  const { html, headings } = await render('## Custom {#my-id}\n\n## Dashes {#a--b}\n');
  assert.match(html, /<h2 id="my-id">Custom<\/h2>/);
  assert.match(html, /<h2 id="a--b">Dashes<\/h2>/);
  assert.deepEqual(headings.map((h) => h.text), ['Custom', 'Dashes']);
});

test('kramdown keeps runs of dashes and counts repeats from -1', () => {
  assert.equal(kramdownSlug('Slice 7: llm4s-agent - the agent runtime'), 'slice-7-llm4s-agent---the-agent-runtime');
  const next = kramdownIds();
  assert.deepEqual(['A b', 'A b', 'a-b', 'C'].map(next), ['a-b', 'a-b-1', 'a-b-2', 'c']);
});
