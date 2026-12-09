// #3780 spike: checks each framework's version menu on the two ref-built versions in out/<framework>/.
//   node versions.mjs <site root> <framework>
// Opens /1.1/guide/providers/, reads the menu's options, picks "next" and reports where the browser lands.
import { chromium } from 'playwright-core';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';

const [root, fw] = process.argv.slice(2);
const server = http.createServer((req, res) => {
  let p = path.join(root, decodeURIComponent(req.url.split('?')[0]));
  if (fs.existsSync(p) && fs.statSync(p).isDirectory()) p = path.join(p, 'index.html');
  if (!fs.existsSync(p)) { res.writeHead(404); return res.end(); }
  const t = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' };
  res.writeHead(200, { 'content-type': t[path.extname(p)] ?? 'application/octet-stream' });
  fs.createReadStream(p).pipe(res);
}).listen(0);
const origin = `http://localhost:${server.address().port}`;
const b = await chromium.launch({ channel: 'chrome', headless: true });
const pg = await b.newPage();
await pg.goto(`${origin}/1.1/guide/providers/`);
await pg.waitForTimeout(1500);
const tabs = await pg.$$eval('.spike-tabs a, .navbar__item.navbar__link, .md-tabs__link', (as) => as.map((a) => a.textContent.trim()));
const toc = await pg.$$eval('starlight-toc a, .table-of-contents a, .md-sidebar--secondary .md-nav__link', (as) => as.length);
let options, landed;
if (fw === 'zensical') {
  options = await pg.$$eval('.md-version__link', (as) => as.map((a) => a.textContent.trim()));
  const next = await pg.$('.md-version__link[href*="next"]');
  await pg.hover('.md-version__current').catch(() => {});
  if (next) await next.click({ force: true });
} else {
  options = await pg.$$eval('.spike-version option', (os) => os.map((o) => o.textContent));
  await pg.selectOption('.spike-version', '/next/');
}
await pg.waitForTimeout(1500);
landed = new URL(pg.url()).pathname;
console.log(`${fw}\ttabs=${JSON.stringify(tabs)}\ttoc-links=${toc}\tversions=${JSON.stringify(options)}\tswitch-to-next=${landed}`);
await b.close();
server.close();
