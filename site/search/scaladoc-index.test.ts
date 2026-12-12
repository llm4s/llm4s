// search/scaladoc-index.ts (#3784): the Scaladoc's types as a Pagefind index, from a fixture Scaladoc search index.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { tempDir } from '../convert/test/helpers.ts';
import { readTypeRecords, writeIndex } from './scaladoc-index.ts';

const SCALADOC = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'checks', 'fixtures', 'scaladoc');

test('the records are add-scaladoc-to-search.py --records: types only, a companion object folded into its class', () => {
  const records = readTypeRecords(SCALADOC);
  assert.deepEqual(
    records.map((r) => r.relUrl),
    ['/scaladoc/org/llm4s/llmconnect/LLMClient.html', '/scaladoc/org/llm4s/config/Llm4sConfig$.html', '/scaladoc/org/llm4s/types.html#Result-0'],
  );
  assert.equal(records[0].title, 'LLMClient');
  assert.match(records[0].content, /^org\.llm4s\.llmconnect\.LLMClient: trait in org\.llm4s\.llmconnect\. API reference \(Scaladoc\)\./);
});

test('a folder with no Scaladoc search index fails with the script message', () => {
  assert.throws(() => readTypeRecords(tempDir()), /searchData\.js is missing/);
});

test('the index is a Pagefind bundle another site can merge', async () => {
  const out = path.join(tempDir(), 'pagefind');
  assert.equal(await writeIndex(readTypeRecords(SCALADOC), out), 3);
  assert.ok(fs.existsSync(path.join(out, 'pagefind-entry.json')));
  assert.ok(fs.existsSync(path.join(out, 'pagefind.js')));
  const entry = JSON.parse(fs.readFileSync(path.join(out, 'pagefind-entry.json'), 'utf8')) as { languages: Record<string, { page_count: number }> };
  assert.equal(Object.values(entry.languages).reduce((n, l) => n + l.page_count, 0), 3);
});
