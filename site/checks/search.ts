// The search gate of the new site (#3784): the representative searches in scripts/search-queries.tsv, typed into the
// search box of the built Starlight site in headless Chrome, the way a reader types them. Fails when a query's expected
// page is not among the first three results the search dialog shows.
//
//   node checks/search.ts --root <dir> --base /next/ [--queries <file>] [--scope all|guides]
//
//   --root     the folder served at the site's root (site/out/site, or the Pages artifact docs/_site)
//   --base     the version whose search box is used (/next/)
//   --queries  default: scripts/search-queries.tsv
//   --scope    all (default): every query. guides: the queries whose expected page is a guide, leaving out those
//              expecting a /scaladoc/ page, for a build that has no Scaladoc index merged into its search (docs-site.yml
//              builds no Scaladoc; pages.yml merges it and runs every query).
//
// It reads the rendered dialog (Pagefind's UI, with Starlight's ranking and any merged index), not Pagefind's API: the
// spike (docs/design/docs-site-v2-framework.md) found the two order results differently. Chrome is the one installed
// on the machine (playwright-core's `chrome` channel: GitHub's ubuntu runners have it), or CHROME_PATH.
//
// Exit 0: every query finds its page in the top 3. 1: a query misses. 2: a usage error, or the search could not run.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { serve } from './serve.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
export const TOP = 3;

export interface Query {
  query: string;
  expected: string;
}

/** The lines of a queries file: `<query><TAB><expected page>`, `#` comments and blank lines skipped. */
export function parseQueries(text: string, file = 'queries'): Query[] {
  const out: Query[] = [];
  for (const line of text.split('\n')) {
    if (!line.trim() || line.startsWith('#')) continue;
    const cells = line.split('\t').map((s) => s.trim());
    if (cells.length !== 2 || !cells[0] || !cells[1]) throw new Error(`${file}: want "<query><TAB><expected page>", got: ${cells.join(' | ')}`);
    out.push({ query: cells[0], expected: cells[1] });
  }
  if (out.length === 0) throw new Error(`${file} lists no queries`);
  return out;
}

export const isScaladoc = (expected: string): boolean => expected.startsWith('/scaladoc/');

/**
 * A result URL as the path the site serves it at: no origin, query or #anchor, and no `.html`, trailing `index` or `/`.
 * The version's base is kept: `/guide/secrets/` is the live Jekyll page, not this version's.
 */
export function pathOf(url: string): string {
  const p = url
    .replace(/^https?:\/\/[^/]+/, '')
    .split('#')[0]
    .split('?')[0]
    .replace(/\.html$/, '')
    .replace(/\/index$/, '/');
  return p.length > 1 ? p.replace(/\/$/, '') : p;
}

/**
 * Where an expected page is served: a guide page (named by its path in docs/, as the live site serves it) under the
 * version's base, a Scaladoc page at the root `/scaladoc/`, which no version serves a copy of.
 */
export function destinationOf(expected: string, base: string): string {
  return pathOf(isScaladoc(expected) ? expected : base + expected.replace(/^\//, ''));
}

/** The 1-based rank of the expected page among the results, or 0. */
export function rankOf(results: string[], expected: string, base: string): number {
  const want = destinationOf(expected, base);
  return results.findIndex((u) => pathOf(u) === want) + 1;
}

function arg(argv: string[], name: string, fallback?: string): string {
  const i = argv.indexOf(`--${name}`);
  const v = i >= 0 ? argv[i + 1] : fallback;
  if (v === undefined) {
    process.stderr.write(`search: --${name} is required\n`);
    process.exit(2);
  }
  return v;
}

/** Types each query into the search dialog of `<url><base>` and returns the result links it shows, in order. */
async function searchAll(siteUrl: string, base: string, queries: string[]): Promise<Map<string, string[]>> {
  const { chromium } = await import('playwright-core');
  const browser = await chromium.launch(process.env.CHROME_PATH ? { executablePath: process.env.CHROME_PATH } : { channel: 'chrome' });
  const results = new Map<string, string[]>();
  try {
    const page = await browser.newPage();
    for (const q of queries) {
      await page.goto(`${siteUrl}${base}`, { waitUntil: 'load' });
      await page.click('button[data-open-modal]');
      const input = page.locator('#starlight__search input');
      // Pagefind's UI is loaded when the page is idle: wait for its input before typing.
      await input.waitFor({ state: 'visible', timeout: 15000 });
      await input.fill(q);
      // The dialog has settled on this query: its message names it ("5 results for api key", not "Searching for api
      // key..."), and the first results' titles are loaded (a placeholder carries pagefind-ui__loading).
      await page.waitForFunction(
        ({ q, top }) => {
          const msg = (document.querySelector('#starlight__search .pagefind-ui__message')?.textContent ?? '').trim();
          if (!msg.includes(q) || msg.endsWith('...')) return false;
          const items = [...document.querySelectorAll('#starlight__search ol.pagefind-ui__results > li.pagefind-ui__result')].slice(0, top);
          return items.every((li) => !li.querySelector('.pagefind-ui__loading'));
        },
        { q, top: TOP + 2 },
        { timeout: 15000 },
      );
      const links = await page.$$eval('#starlight__search ol.pagefind-ui__results > li.pagefind-ui__result', (items) =>
        items.map((li) => li.querySelector(':scope > .pagefind-ui__result-inner > .pagefind-ui__result-title a')?.getAttribute('href') ?? ''),
      );
      results.set(q, links);
    }
  } finally {
    await browser.close();
  }
  return results;
}

/** Serves `root` and types each query into the search box of its version `base`: the result links, by query. */
export async function searchSite(root: string, base: string, queries: string[]): Promise<Map<string, string[]>> {
  const server = await serve(root);
  try {
    return await searchAll(server.url, base, queries);
  } finally {
    await server.close();
  }
}

async function main(): Promise<number> {
  const argv = process.argv.slice(2);
  const root = path.resolve(arg(argv, 'root'));
  const base = arg(argv, 'base');
  const file = path.resolve(arg(argv, 'queries', path.join(SITE, '..', 'scripts', 'search-queries.tsv')));
  const scope = arg(argv, 'scope', 'all');
  if (scope !== 'all' && scope !== 'guides') {
    process.stderr.write(`search: --scope must be all or guides: ${scope}\n`);
    return 2;
  }
  if (!/^\/([A-Za-z0-9._-]+\/)+$/.test(base)) {
    process.stderr.write(`search: --base must look like /next/: ${base}\n`);
    return 2;
  }
  if (!fs.existsSync(path.join(root, '.' + base, 'pagefind', 'pagefind.js'))) {
    process.stderr.write(`search: ${path.join(root, '.' + base)} has no Pagefind index: build the version first\n`);
    return 2;
  }
  let queries: Query[];
  try {
    queries = parseQueries(fs.readFileSync(file, 'utf8'), file);
  } catch (e) {
    process.stderr.write(`search: ${(e as Error).message}\n`);
    return 2;
  }
  const run = scope === 'all' ? queries : queries.filter((q) => !isScaladoc(q.expected));
  const left = queries.length - run.length;

  let shown: Map<string, string[]>;
  const t0 = Date.now();
  try {
    shown = await searchSite(root, base, run.map((q) => q.query));
  } catch (e) {
    process.stderr.write(`search: could not search ${base}: ${(e as Error).message}\n`);
    return 2;
  }
  let missing = 0;
  for (const q of run) {
    const links = shown.get(q.query) ?? [];
    const rank = rankOf(links.slice(0, TOP), q.expected, base);
    const top = links.slice(0, 5).map(pathOf);
    if (rank === 0) {
      missing++;
      process.stdout.write(
        `::error::search "${q.query}": ${q.expected} (${destinationOf(q.expected, base)}) is not in the top ${TOP}: ${top.join(', ') || 'no results'}\n`,
      );
    } else {
      process.stdout.write(`ok: "${q.query}" -> ${q.expected} (#${rank})\n`);
    }
  }
  const secs = ((Date.now() - t0) / 1000).toFixed(1);
  if (left) process.stdout.write(`(${left} Scaladoc ${left === 1 ? 'query' : 'queries'} not run: --scope guides)\n`);
  if (missing) {
    process.stderr.write(`search: ${missing} of ${run.length} searches of ${base} miss their expected page in the top ${TOP} (${secs}s)\n`);
    return 1;
  }
  process.stdout.write(`All ${run.length} searches of ${base} find their expected page in the top ${TOP} (${secs}s).\n`);
  return 0;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  process.exit(await main());
}
