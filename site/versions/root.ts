// The site's root, written at the cutover (#3785, part of #3770) by `versions/cli.ts root`, after `merge`: what
// Jekyll served at / before the versioned site became the live one.
//
//   /                       a redirect to the latest version
//   every unversioned URL   a redirect to the same page in the latest version (or in `next`, for a page newer than the
//                           latest release), from each version's path-map.json: the page's old Jekyll URL and its
//                           redirect_from addresses
//   /404.html               the latest version's
//   /robots.txt, /sitemap.xml   the sitemap index lists the latest version's sitemaps and the Scaladoc's
//   /feed.xml, /feed/by_tag/<tag>.xml   the Atom feeds jekyll-feed wrote, from the latest version's posts
//   /image_assets/, /images/   the latest version's files that a page names, at the addresses Jekyll served them
//
// GitHub Pages has no server redirects, so a redirect is a page: a canonical link and an immediate refresh, which
// search engines read as a permanent redirect, and a script that keeps the fragment.
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { parse as parseYaml } from 'yaml';
import { realResolve, safeWrite } from '../convert/src/safe-fs.ts';
import { POOL } from './assets.ts';
import type { Versions } from './versions.ts';

export interface PathMap {
  base: string;
  pages: Array<{ source: string; liveUrl: string; url: string; redirectFrom: string[] }>;
}

const esc = (s: string): string => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');

export function redirectPage(site: string, to: string): string {
  const abs = esc(site + to);
  return (
    `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Moved</title>` +
    `<link rel="canonical" href="${abs}"><meta http-equiv="refresh" content="0; url=${esc(to)}">` +
    `<script>location.replace(${JSON.stringify(to)} + location.search + location.hash)</script></head>` +
    `<body><p>This page has moved to <a href="${esc(to)}">${abs}</a>.</p></body></html>\n`
  );
}

/** The files that serve the URL path `url` on Pages: `/` and `/x/` an index.html; `/x.html` and `/x` both spellings. */
export function filesOf(url: string): string[] {
  const p = url.replace(/^\/+/, '');
  if (p === '' || p.endsWith('/')) return [`${p}index.html`];
  const stem = p.replace(/\.html$/, '');
  return [`${stem}.html`, `${stem}/index.html`];
}

/** Old URL -> new URL, the first map that has a page winning: pass the latest version's first. */
export function redirectsOf(maps: PathMap[]): Map<string, string> {
  const out = new Map<string, string>();
  for (const m of maps) {
    for (const page of m.pages) {
      for (const from of [page.liveUrl, ...page.redirectFrom]) {
        for (const file of filesOf(from)) if (!out.has(file)) out.set(file, page.url);
      }
    }
  }
  return out;
}

interface Post {
  title: string;
  description: string;
  date: Date;
  tags: string[];
  url: string;
  /** The post's id in jekyll-feed's feed, its old address without the trailing slash: kept, so readers do not see every post again. */
  id: string;
}

/** The posts of `docs/_posts` that the map places, newest first. */
export function readPosts(docs: string, map: PathMap): Post[] {
  const posts: Post[] = [];
  for (const page of map.pages) {
    if (!page.source.startsWith('docs/_posts/')) continue;
    const text = fs.readFileSync(path.join(docs, page.source.slice('docs/'.length)), 'utf8');
    const fm = /^---\n([\s\S]*?)\n---/.exec(text);
    const meta = (fm ? parseYaml(fm[1]) : {}) as Record<string, unknown>;
    const named = /(\d{4}-\d{2}-\d{2})-/.exec(path.basename(page.source));
    const date = new Date(String(meta.date ?? named?.[1] ?? ''));
    if (Number.isNaN(date.getTime())) throw new Error(`${page.source}: no date`);
    const tags = Array.isArray(meta.tags) ? meta.tags.map(String) : [];
    posts.push({ title: String(meta.title ?? ''), description: String(meta.description ?? ''), date, tags, url: page.url, id: page.liveUrl.replace(/\/$/, '') });
  }
  return posts.sort((a, b) => b.date.getTime() - a.date.getTime());
}

export function atomFeed(site: string, self: string, title: string, posts: Post[]): string {
  const entries = posts.map(
    (p) =>
      `<entry><title>${esc(p.title)}</title><link href="${esc(site + p.url)}" rel="alternate" type="text/html"/>` +
      `<id>${esc(site + p.id)}</id><published>${p.date.toISOString()}</published><updated>${p.date.toISOString()}</updated>` +
      p.tags.map((t) => `<category term="${esc(t)}"/>`).join('') +
      `<summary>${esc(p.description)}</summary></entry>`,
  );
  const updated = (posts[0]?.date ?? new Date(0)).toISOString();
  return (
    `<?xml version="1.0" encoding="utf-8"?>\n<feed xmlns="http://www.w3.org/2005/Atom"><title>${esc(title)}</title>` +
    `<link href="${esc(site + self)}" rel="self" type="application/atom+xml"/><link href="${esc(site)}/" rel="alternate" type="text/html"/>` +
    `<id>${esc(site + self)}</id><updated>${updated}</updated><author><name>LLM4S Foundation</name></author>\n${entries.join('\n')}\n</feed>\n`
  );
}

const served = (root: string, url: string): boolean =>
  filesOf(url.replace(/[?#].*$/, '')).some((f) => fs.lstatSync(path.join(root, f), { throwIfNoEntry: false })?.isFile() === true);

/**
 * Writes the root into `into`, the merged site. `maps` are the Starlight versions' path maps, the latest's first;
 * `docs` is the latest version's docs/ (its posts). Never replaces a file the site already has (a version's, the
 * Scaladoc's, llms.txt). Returns the problems; with any, the root is incomplete and the deploy must stop.
 */
export function writeRoot(v: Versions, into: string, maps: PathMap[], docs: string): string[] {
  const root = realResolve(into);
  const latest = v.versions.find((x) => x.latest);
  if (!latest) return ['no version is latest: true'];
  const problems: string[] = [];
  const write = (rel: string, content: string): void => {
    if (fs.lstatSync(path.join(root, rel), { throwIfNoEntry: false })) return;
    const err = safeWrite(root, rel, content);
    if (err) problems.push(err);
  };

  for (const [file, to] of redirectsOf(maps)) {
    if (file === '404.html' || file === '404/index.html') continue; // the root's 404 is the latest version's page itself
    if (!served(root, to)) problems.push(`redirect ${file} -> ${to}: no such page in ${into}`);
    else write(file, redirectPage(v.site, to));
  }
  write('index.html', redirectPage(v.site, latest.base));

  const notFound = path.join(root, `.${latest.base}404.html`);
  if (fs.existsSync(notFound)) write('404.html', fs.readFileSync(notFound, 'utf8'));
  else problems.push(`${latest.base}404.html is missing`);

  const sitemaps = fs
    .readdirSync(path.join(root, `.${latest.base}`))
    .filter((f) => /^sitemap-\d+\.xml$/.test(f))
    .sort()
    .map((f) => `${latest.base}${f}`);
  if (sitemaps.length === 0) problems.push(`${latest.base} has no sitemap`);
  if (fs.existsSync(path.join(root, 'scaladoc-sitemap.xml'))) sitemaps.push('/scaladoc-sitemap.xml');
  write(
    'sitemap.xml',
    `<?xml version="1.0" encoding="UTF-8"?>\n<sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n` +
      sitemaps.map((s) => `<sitemap><loc>${esc(v.site + s)}</loc></sitemap>\n`).join('') +
      `</sitemapindex>\n`,
  );
  write('robots.txt', `User-agent: *\nAllow: /\n\nSitemap: ${v.site}/sitemap.xml\n`);

  // The files Jekyll served at their docs/ path that a page of the site links or embeds (the logo and share card the
  // press page hands out, slides, photos): Pages cannot redirect a file, so each stays at its old address too. Those
  // are the files the merge pooled, /_assets/<first 16 hex of the SHA-256>.<ext>; a file no page names (the talks'
  // .pptx sources) is not copied, which keeps the artifact some 140 MB smaller.
  const poolDir = path.join(root, POOL);
  const pooled = new Set(fs.existsSync(poolDir) ? fs.readdirSync(poolDir).map((f) => f.split('.')[0]) : []);
  for (const dir of ['image_assets', 'images']) {
    const from = path.join(docs, dir);
    if (!fs.existsSync(from)) continue;
    for (const e of fs.readdirSync(from, { recursive: true, withFileTypes: true })) {
      if (!e.isFile()) continue;
      const file = path.join(e.parentPath, e.name);
      const rel = path.relative(docs, file).split(path.sep).join('/');
      const hash = crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex').slice(0, 16);
      if (!pooled.has(hash) || fs.lstatSync(path.join(root, rel), { throwIfNoEntry: false })) continue;
      const err = safeWrite(root, rel, { from: file });
      if (err) problems.push(err);
    }
  }

  const posts = readPosts(docs, maps[0]);
  write('feed.xml', atomFeed(v.site, '/feed.xml', 'LLM4S', posts));
  for (const tag of new Set(posts.flatMap((p) => p.tags))) {
    if (!/^[A-Za-z0-9_-]+$/.test(tag)) continue;
    write(`feed/by_tag/${tag}.xml`, atomFeed(v.site, `/feed/by_tag/${tag}.xml`, `LLM4S: ${tag}`, posts.filter((p) => p.tags.includes(tag))));
  }
  return problems;
}
