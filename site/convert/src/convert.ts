// Converts a Jekyll docs tree (docs/ at one git ref) into the Starlight content of one version: one Markdown file per
// page, the static files they link, nav.json, sidebar.json, redirects.json and a report of every page.
import fs from 'node:fs';
import path from 'node:path';
import { stringify as stringifyYaml } from 'yaml';
import type { FrontMatter, JekyllSite, SourcePage } from './jekyll.ts';
import { readData, readSite } from './jekyll.ts';
import { convertKramdown } from './kramdown.ts';
import { createLiquid, renderLiquid } from './liquid.ts';
import type { LiquidSite } from './liquid.ts';
import { LIVE_ORIGIN, directoryOf, rewriteLinks } from './links.ts';
import type { LinkContext } from './links.ts';
import type { ManifestEntry } from './manifest.ts';
import { fencedLines, inlineText } from './markdown.ts';
import { buildSidebar } from './nav.ts';
import { checkPaths, safeDest, safeRemove, safeWrite } from './safe-fs.ts';
import { kramdownIds, kramdownSlug } from '../../plugins/heading-ids.ts';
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

/** The folders given to the converter would let its cleanup reach the source or another output. */
export class UnsafePathsError extends Error {
  readonly problems: string[];
  constructor(problems: string[]) {
    super(`unsafe folders:\n  ${problems.join('\n  ')}`);
    this.problems = problems;
  }
}

export interface ConvertOptions {
  /** The folder every output must be strictly inside: site/. Nothing outside it is ever written or deleted. */
  root: string;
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
  /** Give each page an edit link to its docs/ source on main: only for the build of main (build.sh decides). */
  editLinks?: boolean;
  /**
   * The release this version documents, `X.Y.Z`: a page whose `since` is newer gets a "New in" label (#3779). build.sh
   * passes it for a release tag (`v1.1.0`); otherwise it is `latest_release` in the ref's `_data/project.yml`.
   */
  release?: string;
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
  /** Every page's source and its addresses, for the cutover's file moves (#3784): the CLI writes it as path-map.json. */
  pathMap: PathMapEntry[];
}

/**
 * One page of the path map: its source in the repository, the URL the live Jekyll site serves it at, its URL in this
 * version, and its `redirect_from:` values as the front matter writes them, for the cutover's move script to carry over.
 * The redirects the build generates under the version use normalised route keys instead (`redirectsOf`).
 */
export interface PathMapEntry {
  source: string;
  liveUrl: string;
  url: string;
  redirectFrom: string[];
}

export interface PageContext {
  site: JekyllSite;
  liquid: LiquidSite;
  links: LinkContext;
  base: string;
  editLinks?: boolean;
  /** The release this version documents (ConvertOptions.release), or null when it is not known. */
  release?: string | null;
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

// `{% raw %}...{% endraw %}` and `{% comment %}...{% endcomment %}` (with `-` trimming), and inline `{% # ... %}` comments.
const LIQUID_INERT = /\{%-?\s*raw\s*-?%\}[\s\S]*?\{%-?\s*endraw\s*-?%\}|\{%-?\s*comment\s*-?%\}[\s\S]*?\{%-?\s*endcomment\s*-?%\}|\{%-?\s*#[\s\S]*?-?%\}/g;

/** The body without its raw blocks and Liquid comments: the tags Liquid will run. */
export function liquidCode(body: string): string {
  return body.replace(LIQUID_INERT, '');
}

/** Why a page needs components rather than conversion, or null when it converts. */
export function needsComponents(page: SourcePage): string | null {
  if (page.frontMatter.layout === 'landing' && !page.isPost) return 'uses the landing layout';
  // A Markdown include (`_includes/*.md`) renders to Markdown through Liquid, so it converts; HTML includes are
  // components and need a hand-built page.
  const includes = [...new Set([...liquidCode(page.body).matchAll(LANDING_INCLUDE)].map((m) => m[1]))].filter(
    (name) => !name.endsWith('.md'),
  );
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
  // As the link rewriter resolves: against the page's directory, which a directory-style URL (`/guide/agents/`) is itself.
  const abs = path.posix.normalize(p.startsWith('/') ? p : path.posix.join(directoryOf(page.url), p));
  if (!ctx.site.assets.has(abs)) return { error: `${p} is not a file of docs/` };
  ctx.links.usedAssets.add(abs);
  return { url: `${LIVE_ORIGIN}${ctx.base}${abs.slice(1)}` };
}

const HEADING = /^ {0,3}(#{1,6})[ \t]+(.*?)(?:[ \t]+#+)?[ \t]*$/;
const EXPLICIT_ID = /\s*\{:?\s*#([A-Za-z][\w:.-]*)\s*\}\s*$/;

/**
 * Takes the page's first level-1 heading out of the body: Starlight renders `title` as the heading. The heading's
 * kramdown id (or its explicit `{#id}`) stays, as an empty anchor at the top of the body, so links to it still land.
 * Headings after it keep the ids kramdown gave them: one that repeats its text (`foo-1`) is given that id explicitly,
 * because the heading-ids plugin no longer sees the title to count it.
 */
export function extractTitle(body: string): { title: string | null; body: string; extraH1: number; titleId: string | null } {
  const lines = body.split('\n');
  const fenced = fencedLines(lines);
  let title: string | null = null;
  let titleId: string | null = null;
  let extraH1 = 0;
  // Repeat counters per slug: kramdown's (which saw the title) and the heading-ids plugin's (which will not).
  const kramdown = new Map<string, number>();
  const rendered = new Map<string, number>();
  const take = (seen: Map<string, number>, slug: string, commit: boolean) => {
    const n = (seen.get(slug) ?? -1) + 1;
    if (commit) seen.set(slug, n);
    return n > 0 ? `${slug}-${n}` : slug;
  };
  for (let i = 0; i < lines.length; i++) {
    if (fenced[i]) continue;
    const m = HEADING.exec(lines[i]);
    if (!m) continue;
    const explicit = EXPLICIT_ID.exec(m[2]);
    const text = m[2].replace(EXPLICIT_ID, '');
    const slug = kramdownSlug(inlineText(text));
    const id = explicit ? explicit[1] : take(kramdown, slug, true);
    if (title === null && m[1] === '#') {
      title = inlineText(text);
      titleId = id;
      let n = 1;
      while (i + n < lines.length && lines[i + n].trim() === '' && !fenced[i + n]) n++;
      lines.splice(i, n);
      fenced.splice(i, n);
      i--;
      continue;
    }
    if (m[1] === '#') extraH1++;
    if (explicit) continue;
    // The plugin counts only the headings it names; one given an explicit id here is not counted.
    if (take(rendered, slug, false) === id) take(rendered, slug, true);
    else lines[i] = `${lines[i].replace(/[ \t]+#+[ \t]*$/, '').replace(/[ \t]+$/, '')} {#${id}}`;
  }
  while (lines.length && lines[0].trim() === '') lines.shift();
  // A thematic break `---` that now opens the body would read as a second front matter block: write it as `***`.
  if (lines.length && /^ {0,3}-{3,}\s*$/.test(lines[0])) lines[0] = '***';
  if (titleId) lines.unshift(`<span id="${titleId}"></span>`, '');
  return { title, body: lines.join('\n'), extraH1, titleId };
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

const VERSION = /^(\d+)\.(\d+)\.(\d+)$/;

/**
 * The "New in" label of a page (#3779): its `since` front matter (`X.Y.Z`, the release that first shipped what the page
 * documents) when that is newer than the release this version documents; otherwise null. No `since`, a malformed one
 * (scripts/check-doc-front-matter.sh fails it in Quick Checks) or an unknown release gives no label.
 */
export function newInLabel(since: unknown, release: string | null | undefined): string | null {
  const s = VERSION.exec(typeof since === 'string' ? since.trim() : '');
  const r = VERSION.exec(typeof release === 'string' ? release.trim() : '');
  if (!s || !r) return null;
  for (let i = 1; i <= 3; i++) {
    const d = Number(s[i]) - Number(r[i]);
    if (d > 0) return s[3] === '0' ? `New in ${s[1]}.${s[2]}` : `New in ${s[0]}`;
    if (d < 0) return null;
  }
  return null;
}

/** The release a version documents when build.sh names none: `latest_release` of the ref's `_data/project.yml`. */
export function releaseOfSite(site: JekyllSite): string | null {
  const project = readData(site.root).project as Record<string, unknown> | undefined;
  return project?.latest_release !== undefined ? String(project.latest_release) : null;
}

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
  const newIn = newInLabel(page.frontMatter.since, ctx.release);
  const sidebar = sidebarFrontMatter(page);
  if (newIn) sidebar.badge = { text: newIn, variant: 'tip' };
  const fm: Record<string, unknown> = {
    title,
    description: typeof page.frontMatter.description === 'string' ? page.frontMatter.description : undefined,
    slug: slugField(page),
    sidebar,
    // Drawn under the heading by src/components/PageTitle.astro.
    newIn: newIn ?? undefined,
    head: head.length ? head : undefined,
    pagefind: page.frontMatter.search_exclude === true ? false : undefined,
    // Only the build of main links to the source: an older version's page may no longer exist there, or say otherwise.
    editUrl: ctx.editLinks ? editUrlOf(page) : false,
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
/** A page's `redirect_from:` values exactly as its front matter writes them (`/learn/`, `old.html`). */
export function redirectFromOf(page: SourcePage): string[] {
  const from = page.frontMatter.redirect_from;
  return Array.isArray(from) ? from.map(String) : typeof from === 'string' ? [from] : [];
}

export function redirectsOf(base: string, page: SourcePage): Record<string, string> {
  const list = redirectFromOf(page);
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

/** Empties the public folder of what an earlier run copied, keeping the site's own public/site/. */
function clearPublic(dir: string): void {
  if (!fs.existsSync(dir)) return;
  for (const name of fs.readdirSync(dir)) {
    if (name !== OWN_PUBLIC) safeRemove(path.join(dir, name), dir);
  }
}

/** Converts every page of `src` into `out`. Clears `out`, the copied files in `publicDir` and the data files first. */
export function convertSite(opts: ConvertOptions): ConvertResult {
  // Before any filesystem work: the cleanup below deletes `out` and empties `publicDir`.
  const unsafe = checkPaths(opts.root, opts.src, { out: opts.out, public: opts.publicDir, data: opts.dataDir });
  if (unsafe.length) throw new UnsafePathsError(unsafe);
  const site = readSite(opts.src);
  const liquid = createLiquid(site, opts.now);
  const usedAssets = new Set<string>();
  const links: LinkContext = { site, base: opts.base, newUrl: (p) => newUrlOf(opts.base, p), usedAssets };
  const ctx: PageContext = {
    site,
    liquid,
    links,
    base: opts.base,
    editLinks: opts.editLinks ?? false,
    release: opts.release ?? releaseOfSite(site),
  };
  const manifest = new Map(opts.manifest.map((e) => [e.page, e]));
  const siteWarnings: string[] = [];
  const siteErrors: string[] = [];
  for (const e of opts.manifest) {
    if (!site.pages.some((p) => p.rel === e.page)) siteWarnings.push(`manifest: ${e.page} is not a page at this ref`);
  }
  for (const rel of site.rawMarkdown) {
    siteWarnings.push(`not a page: ${rel} has no front matter, so Jekyll serves it as a raw file; add front matter to make it a page`);
  }
  safeRemove(opts.out, opts.root);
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
    const written = safeWrite(opts.out, outputPath(page), result.text);
    if (written) {
      result.report.errors.push(written);
      result.report.status = 'failed';
    }
    reports.push(result.report);
    nav.push(navRecord(page, result.title, result.report.status === 'skipped'));
    for (const [from, to] of Object.entries(redirectsOf(opts.base, page))) {
      const claimed = redirects[from] ?? htmlRedirects[from];
      if (from.split('/').some((seg) => /^\.+$/.test(seg))) siteErrors.push(`redirect ${from} of ${page.rel}: a . or .. segment`);
      else if ((from.split('/')[1] ?? '').toLowerCase() === OWN_PUBLIC) {
        siteErrors.push(`redirect ${from} of ${page.rel}: /${OWN_PUBLIC}/ holds the site's own files`);
      }
      else if (claimed && claimed !== to) siteErrors.push(`redirect ${from} is claimed by two pages`);
      // A redirect never shadows another page: that page keeps the URL.
      else if ([from, from + '.html', from + '/'].some((u) => (site.byUrl.get(u) ?? page) !== page)) {
        siteWarnings.push(`redirect ${from} of ${page.rel} dropped: another page is served there`);
      } else if (from.endsWith('.html')) htmlRedirects[from] = to;
      else redirects[from] = to;
    }
  }
  for (const [from, to] of Object.entries(htmlRedirects)) {
    if (site.assets.has(from)) {
      siteErrors.push(`redirect ${from}: a file of docs/ is served there`);
      continue;
    }
    const err = safeWrite(opts.publicDir, from, redirectFile(to), [OWN_PUBLIC]);
    if (err) siteErrors.push(`redirect ${from}: ${err}`);
  }
  for (const asset of [...usedAssets].sort()) {
    const from = safeDest(opts.src, asset);
    const err = 'error' in from ? from.error : safeWrite(opts.publicDir, asset, { from: from.path }, [OWN_PUBLIC]);
    if (err) siteErrors.push(`${asset}: ${err}`);
  }
  const { sidebar, orphans } = buildSidebar(nav);
  siteWarnings.push(...orphans.map((o) => `navigation: ${o}`));
  writeJson(opts.dataDir, 'nav.json', nav);
  writeJson(opts.dataDir, 'sidebar.json', sidebar satisfies SidebarItem[]);
  writeJson(opts.dataDir, 'redirects.json', redirects);
  const pathMap: PathMapEntry[] = site.pages
    .map((p) => ({ source: `docs/${p.rel}`, liveUrl: p.url, url: newUrlOf(opts.base, p), redirectFrom: redirectFromOf(p) }))
    .sort((a, b) => a.source.localeCompare(b.source));
  return { pages: reports, siteWarnings, siteErrors, redirects, htmlRedirects, assets: [...usedAssets].sort(), pathMap };
}

function writeJson(dir: string, name: string, value: unknown): void {
  const err = safeWrite(dir, name, JSON.stringify(value, null, 2) + '\n');
  if (err) throw new Error(err);
}

export type { FrontMatter };

export { safeDest, safeWrite } from './safe-fs.ts';
