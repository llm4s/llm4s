// checks/search.ts (#3784): the queries file, the page comparison, and the gate end to end on a fixture version whose
// search box is Pagefind's UI in Starlight's markup, with a Scaladoc index merged in, typed into in headless Chrome.
// The end-to-end tests are skipped when no Chrome can be started (GitHub's ubuntu runners have one; CHROME_PATH names
// another).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { tempDir } from '../convert/test/helpers.ts';
import { readTypeRecords, writeIndex } from '../search/scaladoc-index.ts';
import { isScaladoc, pageOf, parseQueries, rankOf, searchSite } from './search.ts';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SEARCH = path.join(HERE, 'search.ts');

test('the queries file: a query and a page per line, comments and blank lines skipped', () => {
  assert.deepEqual(parseQueries('# c\n\nLLMClient\t/scaladoc/a.html\napi key\t/guide/secrets\n'), [
    { query: 'LLMClient', expected: '/scaladoc/a.html' },
    { query: 'api key', expected: '/guide/secrets' },
  ]);
  assert.throws(() => parseQueries('api key /guide/secrets\n'), /want "<query><TAB><expected page>"/);
  assert.throws(() => parseQueries('# none\n'), /lists no queries/);
});

test('the repository queries: twenty, eleven of them Scaladoc pages', () => {
  const qs = parseQueries(fs.readFileSync(path.join(HERE, '..', '..', 'scripts', 'search-queries.tsv'), 'utf8'));
  assert.equal(qs.length, 20);
  assert.equal(qs.filter((q) => isScaladoc(q.expected)).length, 11);
});

test('a result and an expected page compare without the version, the anchor, .html, index or the slash', () => {
  assert.equal(pageOf('/next/guide/providers/#keys', '/next/'), '/guide/providers');
  assert.equal(pageOf('https://llm4s.org/next/guide/', '/next/'), '/guide');
  assert.equal(pageOf('/guide/providers.html', '/next/'), '/guide/providers');
  assert.equal(pageOf('/scaladoc/org/llm4s/config/Llm4sConfig$.html', '/next/'), '/scaladoc/org/llm4s/config/Llm4sConfig$');
  assert.equal(pageOf('/next/', '/next/'), '/');
  assert.equal(rankOf(['/next/a/', '/next/guide/x/', '/next/b/'], '/guide/x', '/next/'), 2);
  assert.equal(rankOf(['/next/a/'], '/guide/x', '/next/'), 0);
});

// ---- end to end

async function chrome(): Promise<boolean> {
  try {
    const { chromium } = await import('playwright-core');
    const b = await chromium.launch(process.env.CHROME_PATH ? { executablePath: process.env.CHROME_PATH } : { channel: 'chrome' });
    await b.close();
    return true;
  } catch {
    return false;
  }
}

function write(root: string, rel: string, text: string): void {
  fs.mkdirSync(path.dirname(path.join(root, rel)), { recursive: true });
  fs.writeFileSync(path.join(root, rel), text);
}

const page = (title: string, body: string) =>
  `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><title>${title}</title></head>` +
  `<body><main data-pagefind-body><h1>${title}</h1><p>${body}</p></main></body></html>`;

/** A version at <root>/next/: three pages, Pagefind's index of them, and a home page with Starlight's search markup. */
async function fixture(): Promise<string> {
  const root = tempDir();
  write(root, 'next/guide/streaming/index.html', page('Streaming', 'Stream tokens as the model writes them, chunk by chunk, with streamComplete.'));
  write(root, 'next/guide/secrets/index.html', page('Secrets and API keys', 'Where a provider API key comes from: the API key variable, a key file, Vault.'));
  write(root, 'next/guide/agents/index.html', page('Agents', 'An agent runs tools in a loop until the model answers.'));
  const pagefind = await import('pagefind');
  const { index } = await pagefind.createIndex({ forceLanguage: 'en' });
  await index!.addDirectory({ path: path.join(root, 'next') });
  await index!.writeFiles({ outputPath: path.join(root, 'next', 'pagefind') });
  await pagefind.close();
  await writeIndex(readTypeRecords(path.join(HERE, 'fixtures', 'scaladoc')), path.join(root, 'scaladoc', 'pagefind'));
  write(
    root,
    'next/index.html',
    `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><title>Home</title>
<link rel="stylesheet" href="/next/pagefind/pagefind-ui.css"><script src="/next/pagefind/pagefind-ui.js"></script></head>
<body><site-search><button data-open-modal>Search</button><dialog><div id="starlight__search"></div></dialog></site-search>
<script>
  document.querySelector('button[data-open-modal]').addEventListener('click', () => document.querySelector('dialog').showModal());
  new PagefindUI({ element: '#starlight__search', bundlePath: '/next/pagefind/', baseUrl: '/next/', showSubResults: true,
    mergeIndex: [{ bundlePath: '/scaladoc/pagefind/', baseUrl: '/', indexWeight: 0.05 }] });
</script></body></html>`,
  );
  return root;
}

test('end to end: the search box finds guide pages and merged Scaladoc types, with site paths', async (t) => {
  if (!(await chrome())) return t.skip('no Chrome to start');
  const root = await fixture();
  const shown = await searchSite(root, '/next/', ['stream tokens', 'api key', 'LLMClient']);
  assert.equal(rankOf(shown.get('stream tokens')!, '/guide/streaming', '/next/'), 1);
  assert.equal(rankOf(shown.get('api key')!, '/guide/secrets', '/next/'), 1);
  assert.equal(shown.get('LLMClient')![0], '/scaladoc/org/llm4s/llmconnect/LLMClient.html');
});

test('end to end: the CLI passes, fails on a miss, and leaves the Scaladoc queries out with --scope guides', async (t) => {
  if (!(await chrome())) return t.skip('no Chrome to start');
  const root = await fixture();
  const queries = path.join(root, 'q.tsv');
  const run = (scope: string) => spawnSync(process.execPath, [SEARCH, '--root', root, '--base', '/next/', '--queries', queries, '--scope', scope], { encoding: 'utf8' });

  fs.writeFileSync(queries, 'stream tokens\t/guide/streaming\nLLMClient\t/scaladoc/org/llm4s/llmconnect/LLMClient.html\n');
  let r = run('all');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /ok: "LLMClient" -> \/scaladoc\/org\/llm4s\/llmconnect\/LLMClient\.html \(#1\)/);

  fs.writeFileSync(queries, 'stream tokens\t/guide/agents\nLLMClient\t/scaladoc/org/llm4s/Missing.html\n');
  r = run('guides');
  assert.equal(r.status, 1, r.stdout + r.stderr);
  assert.match(r.stdout, /::error::search "stream tokens": \/guide\/agents is not in the top 3/);
  assert.match(r.stdout, /1 Scaladoc query not run: --scope guides/);
  assert.doesNotMatch(r.stdout, /Missing/);
});

test('the CLI refuses a folder with no Pagefind index', () => {
  const r = spawnSync(process.execPath, [SEARCH, '--root', tempDir(), '--base', '/next/'], { encoding: 'utf8' });
  assert.equal(r.status, 2);
  assert.match(r.stderr, /has no Pagefind index/);
});
