// Dumps a built site's search inputs and, after a query, the links in its results (to write eval.mjs's selectors).
//   node probe.mjs <site root> <version> <input selector> [query]
import { chromium } from 'playwright-core';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';

const [root, version, inputSel, q = 'watsonx'] = process.argv.slice(2);
const server = http.createServer((req, res) => {
  let p = path.join(root, decodeURIComponent(req.url.split('?')[0]));
  if (fs.existsSync(p) && fs.statSync(p).isDirectory()) p = path.join(p, 'index.html');
  if (!fs.existsSync(p)) { res.writeHead(404); return res.end(); }
  const t = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json' };
  res.writeHead(200, { 'content-type': t[path.extname(p)] ?? 'application/octet-stream' });
  fs.createReadStream(p).pipe(res);
}).listen(0);
const b = await chromium.launch({ channel: 'chrome', headless: true });
const pg = await b.newPage();
await pg.goto(`http://localhost:${server.address().port}/${version}/guide/providers/`);
console.log((await pg.$$eval('input', (xs) => xs.map((x) => x.outerHTML.slice(0, 200)))).join('\n'));
if (inputSel.startsWith('/')) {
  await pg.goto(`http://localhost:${server.address().port}${inputSel}`);
  await pg.waitForTimeout(2500);
  console.log((await pg.$$eval('main a, article a', (as) => as.map((a) => a.className + ' ' + a.getAttribute('href'))))
    .slice(0, 12).join('\n'));
  process.exit(0);
}
await pg.click('.md-search__button', { force: true }).catch(() => {});
await pg.waitForTimeout(500);
await pg.focus(inputSel);
await pg.keyboard.type(q, { delay: 30 });
await pg.waitForTimeout(2000);
console.log((await pg.$$eval('[id$="-results"] a, [role=listbox] a', (as) => as.map((a) => a.getAttribute('href'))))
  .slice(0, 12).join('\n'));
const links = await pg.$$eval('a', (as) => as
  .filter((a) => a.closest('[role=listbox],[class*=search],[class*=Search],[class*=aa-]'))
  .map((a) => (a.parentElement?.className ?? '') + ' | ' + a.className + ' ' + a.getAttribute('href')).slice(0, 12));
console.log(links.join('\n'));
console.log((await pg.$$eval('[role=option], [role=listbox] *', (xs) => xs.map((x) => x.tagName + ' ' + (x.getAttribute('href') ?? '') + ' ' + x.textContent.slice(0, 60)))).slice(0, 15).join('\n'));
await b.close();
server.close();
