// Converts a Jekyll docs tree (docs/ at one git ref) into the Starlight content of one version: one Markdown file per
// page, the static files they link, nav.json, sidebar.json, redirects.json and a report of every page.
import fs from 'node:fs';
import path from 'node:path';
import { stringify as stringifyYaml } from 'yaml';
import type { FrontMatter, JekyllSite, SourcePage } from './jekyll.ts';
import { readSite } from './jekyll.ts';
import { convertKramdown } from './kramdown.ts';
import { createLiquid, renderLiquid } from './liquid.ts';
import type { LiquidSite } from './liquid.ts';
import { LIVE_ORIGIN, rewriteLinks } from './links.ts';
import type { LinkContext } from './links.ts';
import type { ManifestEntry } from './manifest.ts';
import { fencedLines, inlineText } from './markdown.ts';
import { buildSidebar } from './nav.ts';
import { kramdownIds } from '../../plugins/heading-ids.ts';
import type { NavPage, SidebarItem } from './nav.ts';

export type PageStatus = 'converted' | 'skipped' | 'failed';

export interface PageReport {
  source: string;
  url: string;
  status: PageStatus;
  errors: string[];
  warnings: string[];
  reason?: string;
}

export interface ConvertOptions {
  /** docs/ at the ref. */
  src: string;
  /** The content collection to write: site/src/content/docs. */
  out: string;
  /** Where the linked static files go: site/public. */
  publicDir: string;
  /** Where nav.json, sidebar.json and redirects.json go. */
  dataDir: string;
  /** The version's base path: `/next/`. */
  base: string;
  manifest: ManifestEntry[];
  now?: Date;
}

export interface ConvertResult {
  pages: PageReport[];
  /** Problems that belong to no page (a stale manifest entry, a parent the navigation cannot find). */
  siteWarnings: string[];
  siteErrors: string[];
  redirects: Record<string, string>;
  /** Literal `.html` aliases, each written to the public folder as a static redirect page. */
  htmlRedirects: Record<string, string>;
  assets: string[];
}

export interface PageContext {
  site: JekyllSite;
  liquid: LiquidSite;
  links: LinkContext;
  base: string;
}

/** The Starlight slug of a page: its Jekyll URL without the `.html`, `/index` or slashes, so every URL is kept. */
export function slugOf(url: string): string {
  return url.replace(/^\//, '').replace(/\.html$/, '').replace(/(^|\/)index$/, '').replace(/\/$/, '');
}

/**
 * The `slug:` a page's front matter needs, or undefined when Starlight derives the same one from the file's path.
 * Starlight's slugger drops dots and capitals (`migrations/v0.2.9-to-v0.3.0`, `rfcs/README`, the news posts), and a
 * `permalink:` moves a page away from its path, so those pages name their Jekyll URL.
 */
export function slugField(page: SourcePage): string | undefined {
  const slug = slugOf(page.url);
  const derived = outputPath(page).replace(/\.md$/, '').replace(/(^|\/)index$/, '');
  return slug === derived && /^[a-z0-9_/-]*$/.test(slug) ? undefined : slug;
}

export function newUrlOf(base: string, page: SourcePage): string {
  const slug = slugOf(page.url);
  return slug === '' ? base : `${base}${slug}/`;
}

/** Where a page's file goes in the content collection. Its URL comes from `slug:`, so the path only has to be unique. */
export function outputPath(page: SourcePage): string {
  const post = /^_posts\/(.+)$/.exec(page.rel);
  if (post) return `news/${post[1].replace(/\.markdown$/, '.md')}`;
  return page.rel.replace(/\.markdown$/, '.md');
}

const LANDING_INCLUDE = /\{%-?\s*include\s+(?!api\.html\b)([\w./-]+)/g;

/** Why a page needs components rather than conversion, or null when it converts. */
export function needsComponents(page: SourcePage): string | null {
  if (page.frontMatter.layout === 'landing' && !page.isPost) return 'uses the landing layout';
  const includes = [...new Set([...page.body.matchAll(LANDING_INCLUDE)].map((m) => m[1]))];
  if (includes.length) return `uses the HTML include(s) ${includes.join(', ')}`;
  return null;
}

/** The share image Jekyll's `defaults:` give the page: its own `image`, else the most specific scope's. */
export function shareImage(site: JekyllSite, page: SourcePage): Record<string, unknown> | null {
  if (page.frontMatter.image !== undefined) return normaliseImage(page.frontMatter.image);
  const defaults = Array.isArray(site.config.defaults) ? (site.config.defaults as Array<Record<string, unknown>>) : [];
  let best: { len: number; image: unknown } | null = null;
  for (const d of defaults) {
    const scope = (d.scope ?? {}) as Record<string, unknown>;
    const values = (d.values ?? {}) as Record<string, unknown>;
    if (values.image === undefined) continue;
    const scopePath = typeof scope.path === 'string' ? scope.path : '';
    if (scope.type !== undefined && !(scope.type === 'posts' && page.isPost) && !(scope.type === 'pages' && !page.isPost)) continue;
    const matches = scopePath === '' || page.rel === scopePath || page.rel.startsWith(scopePath.replace(/\/$/, '') + '/');
    if (!matches) continue;
    const len = scopePath.length + (scope.type !== undefined ? 0.5 : 0);
    if (!best || len >= best.len) best = { len, image: values.image };
  }
  return best ? normaliseImage(best.image) : null;
}

function normaliseImage(image: unknown): Record<string, unknown> | null {
  if (typeof image === 'string') return { path: image };
  if (image && typeof image === 'object') return image as Record<string, unknown>;
  return null;
}

function headEntries(site: JekyllSite, page: SourcePage, ctx: PageContext): { head: unknown[]; errors: string[] } {
  const head: unknown[] = [];
  const errors: string[] = [];
  const siteTitle = typeof site.config.title === 'string' ? site.config.title : '';
  const searchTitle = typeof page.frontMatter.search_title === 'string' ? page.frontMatter.search_title.trim() : '';
  if (searchTitle) {
    const full = !siteTitle || searchTitle.includes(siteTitle) ? searchTitle : `${searchTitle} | ${siteTitle}`;
    head.push({ tag: 'title', content: full });
    head.push({ tag: 'meta', attrs: { property: 'og:title', content: searchTitle } });
  }
  const image = shareImage(site, page);
  if (image && typeof image.path === 'string') {
    const r = rewriteImage(ctx, page, image.path);
    if ('error' in r) errors.push(`share image: ${r.error}`);
    else {
      head.push({ tag: 'meta', attrs: { property: 'og:image', content: r.url } });
      if (image.width !== undefined) head.push({ tag: 'meta', attrs: { property: 'og:image:width', content: String(image.width) } });
      if (image.height !== undefined) head.push({ tag: 'meta', attrs: { property: 'og:image:height', content: String(image.height) } });
      if (typeof image.alt === 'string') head.push({ tag: 'meta', attrs: { property: 'og:image:alt', content: image.alt } });
      head.push({ tag: 'meta', attrs: { name: 'twitter:image', content: r.url } });
    }
  }
  return { head, errors };
}

/** A share image is a static file: copied under the version, linked by absolute URL as og:image must be. */
function rewriteImage(ctx: PageContext, page: SourcePage, p: string): { url: string } | { error: string } {
  if (/^https?:\/\//.test(p)) return { url: p };
  const abs = p.startsWith('/') ? p : path.posix.join(path.posix.dirname(page.url), p);
  if (!ctx.site.assets.has(abs)) return { error: `${p} is not a file of docs/` };
  ctx.links.usedAssets.add(abs);
  return { url: `${LIVE_ORIGIN}${ctx.base}${abs.slice(1)}` };
}

/** Takes the page's first level-1 heading out of the body: Starlight renders `title` as the heading. */
export function extractTitle(body: string): { title: string | null; body: string; extraH1: number } {
  const lines = body.split('\n');
  const fenced = fencedLines(lines);
  let title: string | null = null;
  let extraH1 = 0;
  for (let i = 0; i < lines.length; i++) {
    if (fenced[i]) continue;
    const m = /^ {0,3}#[ \t]+(.*?)(?:[ \t]+#+)?[ \t]*$/.exec(lines[i]);
    if (!m) continue;
    if (title === null) {
      title = inlineText(m[1].replace(/\s*\{#[^}]*\}\s*$/, ''));
      let n = 1;
      while (i + n < lines.length && lines[i + n].trim() === '' && !fenced[i + n]) n++;
      lines.splice(i, n);
      fenced.splice(i, n);
      i--;
    } else extraH1++;
  }
  while (lines.length && lines[0].trim() === '') lines.shift();
  // A thematic break `---` that now opens the body would read as a second front matter block: write it as `***`.
  if (lines.length && /^ {0,3}-{3,}\s*$/.test(lines[0])) lines[0] = '***';
  return { title, body: lines.join('\n'), extraH1 };
}

function toFrontMatter(fm: Record<string, unknown>): string {
  const clean = Object.fromEntries(Object.entries(fm).filter(([, v]) => v !== undefined && v !== null));
  return `---\n${stringifyYaml(clean, { lineWidth: 0 })}---\n\n`;
}

function sidebarFrontMatter(page: SourcePage): Record<string, unknown> {
  const fm = page.frontMatter;
  const sidebar: Record<string, unknown> = {};
  if (typeof fm.title === 'string') sidebar.label = fm.title;
  if (typeof fm.nav_order === 'number') sidebar.order = fm.nav_order;
  if (fm.nav_exclude === true || page.isPost) sidebar.hidden = true;
  return sidebar;
}

function postMeta(page: SourcePage): { date: string; tags: string[] } {
  const file = /^_posts\/(\d{4})-(\d{2})-(\d{2})-/.exec(page.rel);
  const m = /\/news\/(\d{4})\/(\d{2})\/(\d{2})\//.exec(page.url);
  const date = m ? `${m[1]}-${m[2]}-${m[3]}` : file ? `${file[1]}-${file[2]}-${file[3]}` : '';
  const tags = Array.isArray(page.frontMatter.tags) ? page.frontMatter.tags.map(String) : [];
  return { date, tags };
}

const MONTHS = ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August', 'September', 'October', 'November', 'December'];

/** Converts one page; the text is the whole output file. */
export function convertPage(ctx: PageContext, page: SourcePage): { text: string; title: string; report: PageReport } {
  const report: PageReport = { source: page.rel, url: newUrlOf(ctx.base, page), status: 'converted', errors: [], warnings: [] };
  const liquid = renderLiquid(ctx.liquid, page.body, { ...page.frontMatter, url: page.url, path: page.rel });
  report.errors.push(...liquid.errors);
  report.warnings.push(...liquid.warnings);
  const kd = convertKramdown(liquid.output);
  report.errors.push(...kd.errors);
  report.warnings.push(...kd.warnings);
  const links = rewriteLinks(ctx.links, page, kd.output);
  report.errors.push(...links.errors);
  let { title, body, extraH1 } = extractTitle(links.output);
  if (extraH1) report.warnings.push(`${extraH1} more level-1 heading(s) kept in the body`);
  const navTitle = typeof page.frontMatter.title === 'string' ? page.frontMatter.title : null;
  if (!title) title = navTitle;
  if (!title) {
    report.errors.push('no title: neither a level-1 heading nor `title:` in the front matter');
    title = page.rel;
  }
  if (page.isPost) {
    const { date, tags } = postMeta(page);
    const [y, mo, d] = date.split('-');
    const human = date ? `${Number(d)} ${MONTHS[Number(mo) - 1]} ${y}` : '';
    const meta = [`<time datetime="${date}">${human}</time>`, ...tags].join(' · ');
    body = `<p class="post-meta">${meta}</p>\n\n${body}`;
  }
  const { head, errors: headErrors } = headEntries(ctx.site, page, ctx);
  report.errors.push(...headErrors);
  const fm: Record<string, unknown> = {
    title,
    description: typeof page.frontMatter.description === 'string' ? page.frontMatter.description : undefined,
    slug: slugField(page),
    sidebar: sidebarFrontMatter(page),
    head: head.length ? head : undefined,
    pagefind: page.frontMatter.search_exclude === true ? false : undefined,
    // Starlight's edit link appends the content path; a post's source is under docs/_posts/, not news/.
    editUrl: editUrlOf(page),
  };
  if (report.errors.length) report.status = 'failed';
  return { text: toFrontMatter(fm) + body.replace(/\s*$/, '\n'), title, report };
}

/** The placeholder written for a page the manifest skips. */
/**
 * The page's source on GitHub. Set on every page: Starlight's `editLink.baseUrl` would append the content collection's
 * path (`src/content/docs/...`) and the converted page's name, neither of which exists in the repository.
 */
export function editUrlOf(page: SourcePage): string {
  return `https://github.com/llm4s/llm4s/edit/main/docs/${page.rel}`;
}

export function placeholderPage(ctx: PageContext, page: SourcePage, entry: ManifestEntry): { text: string; title: string; report: PageReport } {
  const title = typeof page.frontMatter.title === 'string' ? page.frontMatter.title : page.rel;
  const fm: Record<string, unknown> = {
    title,
    description: typeof page.frontMatter.description === 'string' ? page.frontMatter.description : undefined,
    slug: slugField(page),
    sidebar: sidebarFrontMatter(page),
    pagefind: false,
    // Its source is not what the site renders, so there is nothing to edit.
    editUrl: false,
  };
  const anchors = sourceAnchors(page.body);
  const body = [
    ':::caution[Not converted yet]',
    `This page is built by hand in the new site ([#3782](https://github.com/llm4s/llm4s/issues/3782)): ${entry.reason}.`,
    `Until then it is on [the current site](${LIVE_ORIGIN}${page.url}).`,
    ':::',
    '',
    // The page's anchors, so links into it resolve; the hand-built page must keep them.
    ...anchors.map((a) => `<span id="${a}"></span>`),
    '',
  ].join('\n');
  return {
    text: toFrontMatter(fm) + body,
    title,
    report: { source: page.rel, url: newUrlOf(ctx.base, page), status: 'skipped', errors: [], warnings: [], reason: entry.reason },
  };
}

/** The anchors a page's source defines: HTML `id`s, `{#id}`s and the kramdown ids of its Markdown headings. */
export function sourceAnchors(body: string): string[] {
  const ids = new Set<string>();
  const next = kramdownIds();
  const lines = body.split('\n');
  const fenced = fencedLines(lines);
  lines.forEach((line, i) => {
    if (fenced[i]) return;
    const h = /^ {0,3}#{1,6}[ \t]+(.*?)[ \t]*$/.exec(line);
    if (h) {
      const explicit = /\{:?\s*#([A-Za-z][\w:.-]*)\s*\}\s*$/.exec(h[1]);
      ids.add(explicit ? explicit[1] : next(inlineText(h[1])));
    }
    for (const m of line.matchAll(/\s(?:id|name)\s*=\s*["']([A-Za-z][\w:.-]*)["']/g)) ids.add(m[1]);
    for (const m of line.matchAll(/\{:\s*#([A-Za-z][\w:.-]*)\s*\}/g)) ids.add(m[1]);
  });
  return [...ids].filter((id) => id !== '');
}

/**
 * The redirects a page's `redirect_from:` asks for, keyed by the old path without its `.html`. A literal `.html` alias
 * also keeps its own key, with the `.html`: Astro's redirects are directories, so that one is written as a static file.
 */
export function redirectsOf(base: string, page: SourcePage): Record<string, string> {
  const from = page.frontMatter.redirect_from;
  const list = Array.isArray(from) ? from.map(String) : typeof from === 'string' ? [from] : [];
  const to = newUrlOf(base, page);
  const own = '/' + slugOf(page.url);
  const out: Record<string, string> = {};
  for (const f of list) {
    const abs = f.startsWith('/') ? f : '/' + f;
    const p = '/' + slugOf(abs);
    if (p === own || p === '/') continue;
    out[p] = to;
    if (abs.endsWith('.html')) out[abs] = to;
  }
  return out;
}

/** A static page that sends the browser on to `to`, for an old `.html` URL. */
export function redirectFile(to: string): string {
  const url = `https://llm4s.org${to}`;
  return [
    '<!DOCTYPE html>',
    '<html lang="en">',
    '<head>',
    '<meta charset="utf-8">',
    `<title>Redirecting to ${to}</title>`,
    `<link rel="canonical" href="${url}">`,
    `<meta http-equiv="refresh" content="0; url=${to}">`,
    '<meta name="robots" content="noindex">',
    '</head>',
    `<body><a href="${to}">Redirecting to ${to}</a></body>`,
    '</html>',
    '',
  ].join('\n');
}

function navRecord(page: SourcePage, title: string, skipped: boolean): NavPage {
  const fm = page.frontMatter;
  return {
    slug: slugOf(page.url),
    source: page.rel,
    title,
    label: typeof fm.title === 'string' ? fm.title : title,
    order: typeof fm.nav_order === 'number' ? fm.nav_order : null,
    parent: typeof fm.parent === 'string' ? fm.parent : null,
    grandParent: typeof fm.grand_parent === 'string' ? fm.grand_parent : null,
    hasChildren: fm.has_children === true,
    hidden: fm.nav_exclude === true || page.isPost || typeof fm.title !== 'string',
    skipped,
    post: page.isPost ? postMeta(page) : null,
  };
}

/**
 * The folder of `public/` that holds the site's own static files (favicon, fonts), committed. Everything else in
 * `public/` is a copy of a docs/ file the converter made, git ignored and cleared on every run.
 */
export const OWN_PUBLIC = 'site';

/**
 * A version's base path: `/`, then one or more segments of `[A-Za-z0-9._-]`, none of them only dots, each ending in `/`.
 * build.sh deletes the folder a base names, so `/`, an empty base, `.` and `..` are refused; it applies the same rule.
 */
export function isSafeBase(base: string): boolean {
  return /^\/([A-Za-z0-9._-]+\/)+$/.test(base) && !base.split('/').some((seg) => /^\.+$/.test(seg));
}

function clearPublic(dir: string): void {
  if (!fs.existsSync(dir)) return;
  for (const name of fs.readdirSync(dir)) {
    if (name !== OWN_PUBLIC) fs.rmSync(path.join(dir, name), { recursive: true, force: true });
  }
}

/** Converts every page of `src` into `out`. Clears `out`, the copied files in `publicDir` and the data files first. */
export function convertSite(opts: ConvertOptions): ConvertResult {
  const site = readSite(opts.src);
  const liquid = createLiquid(site, opts.now);
  const usedAssets = new Set<string>();
  const links: LinkContext = { site, base: opts.base, newUrl: (p) => newUrlOf(opts.base, p), usedAssets };
  const ctx: PageContext = { site, liquid, links, base: opts.base };
  const manifest = new Map(opts.manifest.map((e) => [e.page, e]));
  const siteWarnings: string[] = [];
  const siteErrors: string[] = [];
  for (const e of opts.manifest) {
    if (!site.pages.some((p) => p.rel === e.page)) siteWarnings.push(`manifest: ${e.page} is not a page at this ref`);
  }
  for (const rel of site.rawMarkdown) {
    siteWarnings.push(`not a page: ${rel} has no front matter, so Jekyll serves it as a raw file; add front matter to make it a page`);
  }
  fs.rmSync(opts.out, { recursive: true, force: true });
  clearPublic(opts.publicDir);
  fs.mkdirSync(opts.out, { recursive: true });
  fs.mkdirSync(opts.dataDir, { recursive: true });
  const reports: PageReport[] = [];
  const nav: NavPage[] = [];
  const redirects: Record<string, string> = {};
  const htmlRedirects: Record<string, string> = {};
  for (const page of site.pages) {
    const entry = manifest.get(page.rel);
    let result: { text: string; title: string; report: PageReport };
    if (entry) {
      result = placeholderPage(ctx, page, entry);
    } else {
      const why = needsComponents(page);
      if (why) {
        result = placeholderPage(ctx, page, { page: page.rel, reason: why });
        result.report.status = 'failed';
        result.report.errors.push(`${why}: build it as components and list it in convert/manifest.yml`);
      } else result = convertPage(ctx, page);
    }
    const dest = path.join(opts.out, outputPath(page));
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    fs.writeFileSync(dest, result.text);
    reports.push(result.report);
    nav.push(navRecord(page, result.title, result.report.status === 'skipped'));
    for (const [from, to] of Object.entries(redirectsOf(opts.base, page))) {
      const claimed = redirects[from] ?? htmlRedirects[from];
      if (claimed && claimed !== to) siteErrors.push(`redirect ${from} is claimed by two pages`);
      // A redirect never shadows another page: that page keeps the URL.
      else if ([from, from + '.html', from + '/'].some((u) => (site.byUrl.get(u) ?? page) !== page)) {
        siteWarnings.push(`redirect ${from} of ${page.rel} dropped: another page is served there`);
      } else if (from.endsWith('.html')) htmlRedirects[from] = to;
      else redirects[from] = to;
    }
  }
  for (const [from, to] of Object.entries(htmlRedirects)) {
    if (site.assets.has(from) || from.startsWith(`/${OWN_PUBLIC}/`)) {
      siteErrors.push(`redirect ${from}: a file of docs/ or the site is served there`);
      continue;
    }
    const dest = path.join(opts.publicDir, from.slice(1));
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    fs.writeFileSync(dest, redirectFile(to));
  }
  for (const asset of [...usedAssets].sort()) {
    const from = path.join(opts.src, asset.slice(1));
    if (asset.startsWith(`/${OWN_PUBLIC}/`)) {
      siteErrors.push(`${asset}: docs/${OWN_PUBLIC}/ would land in the site's own public/${OWN_PUBLIC}/`);
      continue;
    }
    const dest = path.join(opts.publicDir, asset.slice(1));
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    fs.copyFileSync(from, dest);
  }
  const { sidebar, orphans } = buildSidebar(nav);
  siteWarnings.push(...orphans.map((o) => `navigation: ${o}`));
  writeJson(path.join(opts.dataDir, 'nav.json'), nav);
  writeJson(path.join(opts.dataDir, 'sidebar.json'), sidebar satisfies SidebarItem[]);
  writeJson(path.join(opts.dataDir, 'redirects.json'), redirects);
  return { pages: reports, siteWarnings, siteErrors, redirects, htmlRedirects, assets: [...usedAssets].sort() };
}

function writeJson(file: string, value: unknown): void {
  fs.writeFileSync(file, JSON.stringify(value, null, 2) + '\n');
}

export type { FrontMatter };
