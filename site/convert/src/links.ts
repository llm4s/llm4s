// Link rewriting. Jekyll resolves a relative link against the page's URL (`/guide/providers.html`), while Starlight
// serves `/guide/providers/` and resolves no link at all. So each link is resolved to a Jekyll URL first, looked up
// among the pages and files Jekyll serves, and written again as an absolute URL under the version's base.
import path from 'node:path';
import type { JekyllSite, SourcePage } from './jekyll.ts';
import { mapOutsideCode } from './markdown.ts';

export const LIVE_ORIGIN = 'https://llm4s.org';

export interface LinkContext {
  site: JekyllSite;
  /** The version's base path, with both slashes: `/next/`, `/1.1/`. */
  base: string;
  /** A page's URL on the new site, base included, ending in `/`. */
  newUrl: (page: SourcePage) => string;
  /** Static files the pages link, by Jekyll URL: the converter copies them under the version. */
  usedAssets: Set<string>;
}

export interface LinkResult {
  output: string;
  errors: string[];
}

/**
 * Generated on the deployed site, not pages of docs/: where each goes. The Scaladoc is built for every version, beside
 * its pages; the llms.txt files and the feeds belong to the live site.
 */
const GENERATED: Array<{ prefix: string; to: 'version' | 'live' }> = [
  { prefix: '/scaladoc', to: 'version' },
  { prefix: '/llms.txt', to: 'live' },
  { prefix: '/llms-full.txt', to: 'live' },
  { prefix: '/llms', to: 'live' },
  { prefix: '/llm4s-rules.md', to: 'live' },
  { prefix: '/feed.xml', to: 'live' },
  { prefix: '/feed', to: 'live' },
  { prefix: '/sitemap.xml', to: 'live' },
];

const SCHEME = /^[a-z][a-z0-9+.-]*:/i;
const LIVE = /^https?:\/\/(?:www\.)?llm4s\.org(?=\/|$|[?#])/i;

/** The directory a page's relative links resolve against: a directory-style URL is its own directory. */
export function directoryOf(url: string): string {
  return url.endsWith('/') ? url : url.slice(0, url.lastIndexOf('/') + 1);
}

/** Resolves one link target found on `page`. Returns the new target, or an error. */
export function rewriteTarget(ctx: LinkContext, page: SourcePage, target: string): { target: string } | { error: string } {
  const raw = target.trim();
  if (raw === '' || raw.startsWith('#')) return { target: raw === '#top' ? '#_top' : raw };
  if (raw.startsWith('//')) return { target: raw };
  let live = false;
  let rest = raw;
  if (SCHEME.test(raw)) {
    const m = LIVE.exec(raw);
    if (!m) return { target: raw };
    live = true;
    rest = raw.slice(m[0].length) || '/';
  }
  const hashAt = rest.indexOf('#');
  let fragment = hashAt >= 0 ? rest.slice(hashAt) : '';
  const beforeHash = hashAt >= 0 ? rest.slice(0, hashAt) : rest;
  const queryAt = beforeHash.indexOf('?');
  const query = queryAt >= 0 ? beforeHash.slice(queryAt) : '';
  const pathPart = queryAt >= 0 ? beforeHash.slice(0, queryAt) : beforeHash;
  if (fragment === '#top') fragment = '#_top';

  let url = pathPart.startsWith('/') ? pathPart : path.posix.join(directoryOf(page.url), pathPart);
  url = path.posix.normalize(url);
  if ((pathPart.endsWith('/') || pathPart === '') && !url.endsWith('/')) url += '/';
  if (pathPart === '' && !live) url = page.url;

  for (const g of GENERATED) {
    if (url === g.prefix || url.startsWith(g.prefix + '/') || url.startsWith(g.prefix + '.')) {
      if (g.prefix === '/llms' && !(url === '/llms' || url.startsWith('/llms/'))) continue;
      if (g.prefix === '/feed' && !(url === '/feed' || url.startsWith('/feed/'))) continue;
      if (live && g.to === 'live') return { target: raw };
      return { target: g.to === 'version' ? ctx.base + url.slice(1) + query + fragment : LIVE_ORIGIN + url + query + fragment };
    }
  }
  let decoded = url;
  try {
    decoded = decodeURI(url);
  } catch {
    // keep the URL as written
  }
  const target_ = ctx.site.byUrl.get(url) ?? ctx.site.byUrl.get(decoded);
  if (target_) return { target: ctx.newUrl(target_) + query + fragment };
  const asset = ctx.site.assets.has(url) ? url : ctx.site.assets.has(decoded) ? decoded : null;
  if (asset) {
    ctx.usedAssets.add(asset);
    return { target: ctx.base + asset.slice(1) + query + fragment };
  }
  if (live) return { target: raw };
  if (/\.md$/.test(url) && ctx.site.byUrl.has(url.replace(/\.md$/, ''))) {
    return { error: `link ${raw} names a page's .md source, which Jekyll serves as a 404: drop the .md` };
  }
  return { error: `link ${raw} resolves to ${url}, which no page or file of docs/ serves` };
}

const INLINE_LINK = /(\]\(\s*<?)([^)\s>]+)(>?(?:\s+(?:"[^"]*"|'[^']*'))?\s*\))/g;
const REFERENCE_DEF = /^( {0,3}\[[^\]\n]+\]:[ \t]*<?)(\S+?)(>?(?:[ \t]+.*)?)$/gm;
const HTML_ATTR = /(\s(?:href|src)\s*=\s*)(["'])([^"']*)\2/g;

/** Rewrites every Markdown, reference-style and raw-HTML link of a page, outside code. */
export function rewriteLinks(ctx: LinkContext, page: SourcePage, text: string): LinkResult {
  const errors: string[] = [];
  const fix = (t: string): string => {
    const r = rewriteTarget(ctx, page, t);
    if ('error' in r) {
      errors.push(r.error);
      return t;
    }
    return r.target;
  };
  const output = mapOutsideCode(text, (prose) =>
    prose
      .replace(INLINE_LINK, (_m, a: string, t: string, b: string) => a + fix(t) + b)
      .replace(REFERENCE_DEF, (_m, a: string, t: string, b: string) => a + fix(t) + b)
      .replace(HTML_ATTR, (_m, a: string, q: string, t: string) => a + q + fix(t) + q),
  );
  return { output, errors };
}
