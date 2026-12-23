// Navigation of one built version of the new site (#3784): every page can be reached from the tabs, except the pages
// the page map takes off them on purpose.
//
//   node checks/nav.ts --root <dir> --base /next/ [--ia <ia.json>]
//
// A page is reachable when a tab links it (the header's tabs), or the sidebar of a reachable page does: the check walks
// from each tab's destination along the sidebars the pages it reaches draw. A landing page has no sidebar by design;
// its cards (the body of `div.llm4s-landing`) are its navigation, so the walk follows them instead. The sidebars are read from the built pages
// themselves, page by page, so this checks what a reader can click, not what ia/topics.ts meant to draw; a page linked
// only from its own sidebar, or from pages nobody reaches, is not reachable. The pages taken off the tabs are ia.json's offSidebar (the
// page map's `off` rows, sections with no tab, the 404 page and the news posts), which build.sh copies into the
// version's reports (default --ia: out/reports<base>ia.json). Astro's redirect pages are not pages.
//
// Also fails when a page is listed off the tabs and a sidebar links it anyway, or a tab links no page of the version.
//
// Exit 0: every page is reachable. 1: one is not. 2: a usage error.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { htmlFiles } from './links.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

/** The content of the first element starting at `open` (a `<ul ` or `<nav ` index), up to its balanced close tag. */
export function element(html: string, open: number, tag: string): string {
  const re = new RegExp(`<(/?)${tag}\\b`, 'gi');
  re.lastIndex = open;
  let depth = 0;
  for (let m = re.exec(html); m; m = re.exec(html)) {
    depth += m[1] ? -1 : 1;
    if (depth === 0) return html.slice(open, m.index);
  }
  return html.slice(open);
}

const hrefs = (html: string): string[] => [...html.matchAll(/<a\s[^>]*?href="([^"]*)"/gi)].map((m) => m[1]);

/**
 * The links of a page's tabs (`nav.llm4s-tabs`, drawn twice: header and sidebar), of its sidebar (`ul.top-level`),
 * and, on a landing page (`div.llm4s-landing`, which has no sidebar by design: landing/render.ts), of its body, whose
 * cards are that page's navigation.
 */
export function navLinks(html: string): { tabs: string[]; sidebar: string[]; landing: string[] } {
  const tabs: string[] = [];
  for (const m of html.matchAll(/<nav\s[^>]*class="llm4s-tabs\b/gi)) tabs.push(...hrefs(element(html, m.index!, 'nav')));
  const sidebar: string[] = [];
  const at = html.search(/<ul\s[^>]*class="top-level"/i);
  if (at >= 0) sidebar.push(...hrefs(element(html, at, 'ul')));
  const landing: string[] = [];
  const lp = html.search(/<div\s[^>]*class="llm4s-landing\b/i);
  if (lp >= 0) landing.push(...hrefs(element(html, lp, 'div')));
  return { tabs, sidebar, landing };
}

/** A link or a page path as the page's slug under the version: `/next/guide/x/#a` -> `/guide/x`, `/next/` -> `/`. */
export function slugOf(url: string, base: string): string | null {
  const p = url.replace(/^https?:\/\/(?:www\.)?llm4s\.org/i, '').split('#')[0].split('?')[0];
  if (!p.startsWith(base)) return null;
  const rest = p.slice(base.length).replace(/(^|\/)index\.html$/, '$1').replace(/\.html$/, '').replace(/\/$/, '');
  return '/' + rest;
}

const isRedirect = (html: string): boolean => /<meta\s[^>]*http-equiv="refresh"/i.test(html.split('</head>')[0]);

export interface NavResult {
  pages: number;
  reachable: number;
  off: number;
  problems: string[];
}

export function checkNav(root: string, base: string, offSidebar: string[]): NavResult {
  const dir = path.join(root, base);
  const pages = new Map<string, string>();
  const tabLinks = new Set<string>();
  // Each page's own navigation links: a reader reaches a page by clicking a tab, then the sidebar (or a landing page's
  // cards) of each page they reach.
  const sidebarOf = new Map<string, string[]>();
  const onSidebar = new Set<string>();
  const problems: string[] = [];
  for (const f of htmlFiles(dir)) {
    const rel = path.relative(dir, f).split(path.sep).join('/');
    const html = fs.readFileSync(f, 'utf8');
    if (rel === '404.html' || isRedirect(html)) continue;
    const slug = slugOf(base + rel, base)!;
    pages.set(slug, rel);
    const { tabs, sidebar, landing } = navLinks(html);
    for (const t of tabs) {
      const s = slugOf(t, base);
      if (s === null) problems.push(`${rel}: a tab links ${t}, outside ${base}`);
      else tabLinks.add(s);
    }
    const slugs = (links: string[]) => links.map((l) => slugOf(l, base)).filter((s): s is string => s !== null);
    for (const s of slugs(sidebar)) onSidebar.add(s);
    sidebarOf.set(slug, slugs([...sidebar, ...landing]));
  }
  const off = new Set(offSidebar.map((s) => (s.replace(/\/$/, '') || '/')));
  for (const t of tabLinks) {
    if (!pages.has(t)) problems.push(`a tab links ${base}${t === '/' ? '' : t.slice(1) + '/'}, which is no page of ${base}`);
  }
  // Walk from the tabs' destinations along the sidebars of the pages reached.
  const reached = new Set<string>();
  const todo = [...tabLinks].filter((t) => pages.has(t));
  for (let s = todo.pop(); s !== undefined; s = todo.pop()) {
    if (reached.has(s)) continue;
    reached.add(s);
    for (const l of sidebarOf.get(s) ?? []) if (pages.has(l) && !reached.has(l)) todo.push(l);
  }
  let reachable = 0;
  for (const [slug, rel] of [...pages].sort()) {
    if (off.has(slug)) {
      if (onSidebar.has(slug)) problems.push(`${rel}: the page map takes it off the tabs, but a sidebar links it`);
    } else if (reached.has(slug)) reachable++;
    else problems.push(`${rel}: no tab, or sidebar of a page reached from one, links it; give it a row on a tab in site/ia/page-map.json, or mark it off`);
  }
  return { pages: pages.size, reachable, off: [...pages.keys()].filter((s) => off.has(s)).length, problems };
}

function arg(name: string, fallback?: string): string {
  const i = process.argv.indexOf(`--${name}`);
  const v = i >= 0 ? process.argv[i + 1] : fallback;
  if (v === undefined) {
    process.stderr.write(`nav: --${name} is required\n`);
    process.exit(2);
  }
  return v;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const root = path.resolve(arg('root'));
  const base = arg('base');
  if (!/^\/([A-Za-z0-9._-]+\/)+$/.test(base) || !fs.existsSync(path.join(root, base))) {
    process.stderr.write(`nav: --base must be a built version's folder, like /next/: ${base}\n`);
    process.exit(2);
  }
  const iaFile = path.resolve(arg('ia', path.join(process.env.SITE_OUT ?? path.join(SITE, 'out'), 'reports' + base, 'ia.json')));
  if (!fs.existsSync(iaFile)) {
    process.stderr.write(`nav: ${iaFile} is missing: build the version with site/build.sh\n`);
    process.exit(2);
  }
  const ia = JSON.parse(fs.readFileSync(iaFile, 'utf8')) as { offSidebar?: string[] };
  if (!Array.isArray(ia.offSidebar)) {
    process.stderr.write(`nav: ${iaFile} has no offSidebar list\n`);
    process.exit(2);
  }
  const r = checkNav(root, base, ia.offSidebar);
  for (const p of r.problems) process.stdout.write(`::error::${p}\n`);
  if (r.problems.length) {
    process.stderr.write(`nav: ${r.problems.length} problem(s) in ${base}\n`);
    process.exit(1);
  }
  process.stdout.write(`ok: ${r.reachable} of ${r.pages} pages of ${base} are on a tab; the other ${r.off} are off the tabs by the page map\n`);
}
