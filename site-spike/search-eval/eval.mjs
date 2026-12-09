// #3780 spike: runs queries.tsv through each built site's own search, in headless Chrome, the way a reader would.
//   node eval.mjs <framework> <site root served at http://localhost:PORT> [version]
// Prints, per query, the rank of the expected page in the first five results and whether a result links the expected
// section (anchor) of a long page.
import { chromium } from 'playwright-core';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';

const [fw, root, version = 'next'] = process.argv.slice(2);
const queries = fs.readFileSync(new URL('./queries.tsv', import.meta.url), 'utf8').split('\n')
  .filter((l) => l && !l.startsWith('#')).map((l) => l.split('\t'));

const types = { '.html': 'text/html', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
  '.json': 'application/json', '.wasm': 'application/wasm', '.svg': 'image/svg+xml' };
const server = http.createServer((req, res) => {
  let p = path.join(root, decodeURIComponent(req.url.split('?')[0]));
  if (fs.existsSync(p) && fs.statSync(p).isDirectory()) p = path.join(p, 'index.html');
  if (!fs.existsSync(p)) { res.writeHead(404); return res.end(); }
  res.writeHead(200, { 'content-type': types[path.extname(p)] ?? 'application/octet-stream' });
  fs.createReadStream(p).pipe(res);
}).listen(0);
const base = `http://localhost:${server.address().port}/${version}/`;

const browser = await chromium.launch({ channel: 'chrome', headless: true });
const page = await browser.newPage();

async function search(q) {
  if (fw === 'starlight') {
    return page.evaluate(async ({ q, base, ranking }) => {
      const pf = await import(base + 'pagefind/pagefind.js');
      // The ranking Starlight's search box passes to Pagefind (its schema defaults), not Pagefind's own defaults.
      await pf.options({ ranking: { pageLength: 0.1, termFrequency: 0.1, termSaturation: 2, termSimilarity: 9, ...ranking } });
      const r = await pf.search(q);
      const out = [];
      for (const h of r.results.slice(0, 5)) {
        const d = await h.data();
        // sub_results come in page order; rank them by their match score, as a reader scanning the hits would.
        const score = (s) => (s.weighted_locations ?? []).reduce((a, w) => a + (w.balanced_score ?? w.weight ?? 1), 0);
        const subs = [...d.sub_results].filter((s) => s.url.includes('#') && !s.url.endsWith('#_top'))
          .sort((a, b) => score(b) - score(a));
        out.push({ url: d.url, sections: subs.slice(0, 3).map((s) => s.url) });
      }
      return out;
    }, { q, base, ranking: JSON.parse(process.env.RANKING ?? '{}') });
  }
  let urls;
  if (fw === 'docusaurus') {
    // The local-search plugin's full results page: one hit per heading, best first (the dropdown shows the same order).
    await page.goto(base + 'search/?q=' + encodeURIComponent(q));
    await page.waitForSelector('article a', { timeout: 8000 }).catch(() => {});
    await page.waitForTimeout(300);
    urls = await page.$$eval('article a', (as) => as.map((a) => a.href));
  } else if (fw === 'starlight-ui') {
    // Starlight's rendered search dialog (Pagefind UI): the page links and sub-result links a reader sees, in order.
    await page.goto(base);
    await page.click('button[data-open-modal]');
    await page.waitForSelector('.pagefind-ui__search-input');
    await page.keyboard.type(q, { delay: 20 });
    await page.waitForSelector('.pagefind-ui__result-link', { timeout: 8000 }).catch(() => {});
    await page.waitForTimeout(1200);
    urls = await page.$$eval('.pagefind-ui__results a', (as) => as.map((a) => a.href));
  } else {
    // Zensical's search dialog: type as a reader does; each option is a page or one of its sections.
    await page.goto(base);
    await page.click('.md-search__button', { force: true }).catch(() => {});
    await page.waitForTimeout(300);
    await page.focus('input[name=search]');
    await page.keyboard.type(q, { delay: 20 });
    await page.waitForTimeout(1500);
    urls = await page.$$eval('[role=listbox] a', (as) => as.map((a) => a.href));
  }
  {
    urls = urls.map((h) => new URL(h))
      .filter((u) => u.pathname.startsWith(new URL(base).pathname) && !u.pathname.includes('/search/'))
      .map((u) => u.pathname + u.hash);
    // One entry per page, keeping the first few section links of each page.
    const pages = [];
    for (const u of urls) {
      const p = u.split('#')[0];
      let e = pages.find((x) => x.url === p);
      if (!e) pages.push((e = { url: p, sections: [] }));
      if (u.includes('#') && e.sections.length < 3) e.sections.push(u);
    }
    return pages.slice(0, 5);
  }
}

await page.goto(base);
let found = 0, top3 = 0, sections = 0, sectionQs = 0;
for (const [q, want, anchor] of queries) {
  const res = await search(q);
  const rank = res.findIndex((r) => r.url.replace(/index\.html$/, '').endsWith('/' + want) || r.url.endsWith(want)) + 1;
  if (rank) found++;
  if (rank && rank <= 3) top3++;
  let sec = '';
  if (anchor) {
    sectionQs++;
    const hit = rank && res[rank - 1].sections.some((s) => s.endsWith('#' + anchor));
    if (hit) sections++;
    sec = hit ? ' section:yes' : ' section:NO';
  }
  console.log(`${fw}\t${q}\trank=${rank || '-'}${sec}\ttop=${res[0]?.url ?? '(none)'}`);
  if (process.env.VERBOSE && anchor) console.log('   ', JSON.stringify(res[rank ? rank - 1 : 0]?.sections));
}
console.log(`${fw}\tSUMMARY\ttop3=${top3}/${queries.length} found(top5)=${found}/${queries.length} sections=${sections}/${sectionQs}`);
await browser.close();
server.close();
