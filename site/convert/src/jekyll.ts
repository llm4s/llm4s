// The Jekyll side of the conversion: which files under docs/ Jekyll renders, their front matter, and the URL each is
// served at. The rules are the ones scripts/check-docs-site-links.sh checked against llm4s.org.
import fs from 'node:fs';
import path from 'node:path';
import { parse as parseYaml } from 'yaml';

/** A front matter mapping, as YAML 1.2 reads it: dates stay strings, as Jekyll's Liquid prints them. */
export type FrontMatter = Record<string, unknown>;

export interface SourcePage {
  /** Path under docs/, with `/` separators: `guide/agents/index.md`, `_posts/2026-11-25-llm4s-1.0.0.md`. */
  rel: string;
  frontMatter: FrontMatter;
  /** The page's Markdown after the front matter. */
  body: string;
  /** The URL Jekyll serves the page at: `/guide/providers.html`, `/guide/agents/`, `/news/2026/11/25/llm4s-1.0.0/`. */
  url: string;
  /** Every URL that reaches the page: the canonical one, `/a/b` beside `/a/b.html`, `/dir/index.html`, ... */
  accepted: string[];
  isPost: boolean;
}

export interface JekyllSite {
  root: string;
  config: FrontMatter;
  pages: SourcePage[];
  /** URLs of the static files Jekyll copies (images, JSON), each `/`-rooted. */
  assets: Set<string>;
  /** Markdown files with no front matter: Jekyll copies them raw, so they are not pages. Reported, never dropped silently. */
  rawMarkdown: string[];
  /** Any accepted URL to its page. */
  byUrl: Map<string, SourcePage>;
}

/** A front matter block; it may be empty (`---` then `---`), which still makes the file a page. */
// The empty block is tried first: otherwise the lazy body would run on to a later `---` (a thematic break) in the page.
const FRONT_MATTER = /^---[ \t]*\r?\n(?:---[ \t]*(?:\r?\n|$)|([\s\S]*?)\r?\n---[ \t]*(?:\r?\n|$))/;
const POST_FILE = /^(\d{4})-(\d{2})-(\d{2})-(.+)\.(?:md|markdown)$/;
/** Directories and files Jekyll serves that are not pages of the docs: they belong to the deploy, not a version. */
const DEPLOY_ONLY = new Set(['CNAME', 'robots.txt', 'Gemfile', 'Gemfile.lock']);

export function splitFrontMatter(text: string): { frontMatter: FrontMatter | null; body: string } {
  const m = FRONT_MATTER.exec(text);
  if (!m) return { frontMatter: null, body: text };
  const parsed = parseYaml(m[1] ?? '') as unknown;
  const frontMatter = parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as FrontMatter) : {};
  return { frontMatter, body: text.slice(m[0].length) };
}

/** The `exclude:` names of _config.yml, as Jekyll matches them: a path prefix under docs/. */
function isExcluded(rel: string, excludes: string[]): boolean {
  return excludes.some((e) => {
    const name = e.replace(/\/$/, '');
    return rel === name || rel.startsWith(name + '/');
  });
}

/** The date of a post's URL: its `date:` front matter (in UTC, as `timezone: Etc/UTC` makes Jekyll read it), else the file name's. */
export function postDate(fm: FrontMatter, fileDate: [string, string, string]): [string, string, string] {
  const raw = fm.date === undefined ? '' : String(fm.date).trim();
  const m = /^(\d{4})-(\d{2})-(\d{2})(?:[ T](\d{2}):(\d{2})(?::(\d{2}))?\s*(Z|[+-]\d{2}:?\d{2})?)?/.exec(raw);
  if (!m) return fileDate;
  if (m[4] !== undefined && m[7] !== undefined) {
    const zone = m[7] === 'Z' ? 'Z' : m[7].replace(/^([+-]\d{2})(\d{2})$/, '$1:$2');
    const d = new Date(`${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}:${m[6] ?? '00'}${zone}`);
    if (!Number.isNaN(d.getTime())) {
      const iso = d.toISOString();
      return [iso.slice(0, 4), iso.slice(5, 7), iso.slice(8, 10)];
    }
  }
  return [m[1], m[2], m[3]];
}

/** The canonical URL and the other URLs Jekyll serves a page at. */
export function pageUrls(rel: string, fm: FrontMatter): { url: string; accepted: string[] } {
  const post = /^_posts\/(.+)$/.exec(rel);
  if (post) {
    const m = POST_FILE.exec(post[1]);
    if (!m) throw new Error(`${rel}: not a post file name (YYYY-MM-DD-slug.md)`);
    const [y, mo, d] = postDate(fm, [m[1], m[2], m[3]]);
    const url = typeof fm.permalink === 'string' ? fm.permalink : `/news/${y}/${mo}/${d}/${m[4]}/`;
    return { url, accepted: acceptedFor(url) };
  }
  if (typeof fm.permalink === 'string') {
    const url = fm.permalink.startsWith('/') ? fm.permalink : '/' + fm.permalink;
    return { url, accepted: acceptedFor(url) };
  }
  const stem = rel.replace(/\.(md|markdown)$/, '');
  if (path.posix.basename(stem) === 'index') {
    const dir = '/' + path.posix.dirname(stem);
    const url = dir === '/.' ? '/' : dir.endsWith('/') ? dir : dir + '/';
    const accepted = [url, url + 'index.html', url + 'index'];
    if (url !== '/') accepted.push(url.slice(0, -1));
    return { url, accepted };
  }
  const url = '/' + stem + '.html';
  return { url, accepted: [url, '/' + stem] };
}

function acceptedFor(url: string): string[] {
  if (url.endsWith('/')) {
    const out = [url, url + 'index.html', url + 'index'];
    if (url !== '/') out.push(url.slice(0, -1));
    return out;
  }
  if (url.endsWith('.html')) return [url, url.slice(0, -5)];
  return [url, url + '.html'];
}

function walk(dir: string, root: string, out: string[]): void {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
    const full = path.join(dir, entry.name);
    const rel = path.relative(root, full).split(path.sep).join('/');
    if (entry.isDirectory()) walk(full, root, out);
    else if (entry.isFile()) out.push(rel);
  }
}

/** Reads a Jekyll docs tree (docs/ at some ref) the way Jekyll would. */
export function readSite(root: string): JekyllSite {
  const configText = fs.readFileSync(path.join(root, '_config.yml'), 'utf8');
  const config = (parseYaml(configText) ?? {}) as FrontMatter;
  const excludes = Array.isArray(config.exclude) ? config.exclude.map(String) : [];
  const files: string[] = [];
  walk(root, root, files);
  const pages: SourcePage[] = [];
  const assets = new Set<string>();
  const rawMarkdown: string[] = [];
  for (const rel of files) {
    const parts = rel.split('/');
    const hidden = parts.some((p) => p.startsWith('.'));
    const underscore = parts.some((p) => p.startsWith('_'));
    const isPost = parts[0] === '_posts' && parts.length === 2 && POST_FILE.test(parts[1]);
    if (hidden || (underscore && !isPost) || isExcluded(rel, excludes) || DEPLOY_ONLY.has(rel)) continue;
    if (/\.(md|markdown)$/.test(rel)) {
      const { frontMatter, body } = splitFrontMatter(fs.readFileSync(path.join(root, rel), 'utf8'));
      if (frontMatter === null) {
        // Jekyll copies a Markdown file without front matter as it is: a raw file, not a page.
        assets.add('/' + rel);
        rawMarkdown.push(rel);
        continue;
      }
      const { url, accepted } = pageUrls(rel, frontMatter);
      pages.push({ rel, frontMatter, body, url, accepted, isPost });
    } else if (!rel.endsWith('.html') || !hasFrontMatter(path.join(root, rel))) {
      assets.add('/' + rel);
    } else {
      throw new Error(`${rel}: an HTML page with front matter; the converter reads only Markdown pages`);
    }
  }
  const byUrl = new Map<string, SourcePage>();
  for (const p of pages) {
    for (const u of p.accepted) {
      const prev = byUrl.get(u);
      if (prev && prev !== p) throw new Error(`${p.rel} and ${prev.rel} are both served at ${u}`);
      byUrl.set(u, p);
    }
  }
  // jekyll-redirect-from serves a redirect at each `redirect_from:` URL: a link to one reaches the page.
  for (const p of pages) {
    const from = p.frontMatter.redirect_from;
    const list = Array.isArray(from) ? from.map(String) : typeof from === 'string' ? [from] : [];
    for (const f of list) {
      const url = f.startsWith('/') ? f : '/' + f;
      for (const u of acceptedFor(url)) if (!byUrl.has(u)) byUrl.set(u, p);
    }
  }
  return { root, config, pages, assets, rawMarkdown, byUrl };
}

function hasFrontMatter(file: string): boolean {
  return FRONT_MATTER.test(fs.readFileSync(file, 'utf8').slice(0, 4096));
}

/** Data files under _data/, as `site.data.<name>`. */
export function readData(root: string): Record<string, unknown> {
  const dir = path.join(root, '_data');
  const data: Record<string, unknown> = {};
  if (!fs.existsSync(dir)) return data;
  for (const name of fs.readdirSync(dir).sort()) {
    const m = /^(.+)\.(ya?ml|json)$/.exec(name);
    if (!m) continue;
    const text = fs.readFileSync(path.join(dir, name), 'utf8');
    data[m[1]] = m[2] === 'json' ? JSON.parse(text) : (parseYaml(text) ?? {});
  }
  return data;
}
