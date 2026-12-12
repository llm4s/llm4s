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
 * Generated on the deployed site, not pages of docs/: where each goes. All belong to the live site: the llms.txt files,
 * the feeds, and the Scaladoc, which is not built per version (#3783; whether it will be is a cost question for the
 * cutover, #3785), so every version links the one the live site serves.
 */
const GENERATED: Array<{ prefix: string; to: 'version' | 'live' }> = [
  { prefix: '/scaladoc', to: 'live' },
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

/**
 * Whether `link` is an address on llm4s.org that only the live site serves (GENERATED's `live` paths: the Scaladoc, the
 * llms.txt files, the feeds). The links validator skips these (astro.config.mjs) and validates every other llm4s.org
 * link as a page of the version (#3784).
 */
export function isLiveOnlyLink(link: string): boolean {
  const m = LIVE.exec(link);
  if (!m) return false;
  const url = (link.slice(m[0].length) || '/').split(/[?#]/)[0];
  return GENERATED.some(
    (g) => g.to === 'live' && (url === g.prefix || url.startsWith(g.prefix + '/') || url.startsWith(g.prefix + '.')),
  );
}

/** The directory a page's relative links resolve against: a directory-style URL is its own directory. */
export function directoryOf(url: string): string {
  return url.endsWith('/') ? url : url.slice(0, url.lastIndexOf('/') + 1);
}

/** A file path as a URL path: each segment percent-encoded, the slashes kept. */
export function encodePath(p: string): string {
  return p.split('/').map(encodeURIComponent).join('/');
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
    // Segment by segment, so reserved characters written escaped (`%40` for `@`, `%26` for `&`) decode too, as a
    // file server decodes them; decodeURI leaves those escaped.
    decoded = url.split('/').map(decodeURIComponent).join('/');
  } catch {
    // keep the URL as written
  }
  const target_ = ctx.site.byUrl.get(url) ?? ctx.site.byUrl.get(decoded);
  if (target_) return { target: ctx.newUrl(target_) + query + fragment };
  const asset = ctx.site.assets.has(url) ? url : ctx.site.assets.has(decoded) ? decoded : null;
  if (asset) {
    // The file's own name is for finding and copying it; the link encodes each segment again, so a name with `#`,
    // `?`, `@`, `&` or a space stays one path (`plot%23one.png`, never `plot#one.png`).
    ctx.usedAssets.add(asset);
    return { target: ctx.base + encodePath(asset.slice(1)) + query + fragment };
  }
  if (live) return { target: raw };
  if (/\.md$/.test(url) && ctx.site.byUrl.has(url.replace(/\.md$/, ''))) {
    return { error: `link ${raw} names a page's .md source, which Jekyll serves as a 404: drop the .md` };
  }
  return { error: `link ${raw} resolves to ${url}, which no page or file of docs/ serves` };
}

/**
 * Rewrites the destination of every inline link and image (`[a](dest "title")`, `![a](<dest>)`) with `fix`, read by
 * CommonMark's rules: a `<...>` destination runs to its `>` (spaces allowed, no line break, no unescaped `<`); a bare one
 * runs to whitespace or to the `)` that balances its parentheses, so `diagram(v2).png` stays whole; backslash escapes
 * count as literal characters. An optional title (`"t"`, `'t'` or `(t)`) follows after whitespace; anything that
 * does not end in `)` is not a link and is left as it is.
 */
export function rewriteInlineLinks(text: string, fix: (dest: string) => string): string {
  const isSpace = (c: string | undefined) => c === ' ' || c === '\t' || c === '\n';
  let out = '';
  let from = 0;
  let at = text.indexOf('](');
  while (at >= 0) {
    const parsed = inlineDestination(text, at + 2, isSpace);
    if (parsed && parsed.end > parsed.start) {
      out += text.slice(from, parsed.start) + fix(text.slice(parsed.start, parsed.end));
      from = parsed.end;
      at = text.indexOf('](', parsed.close);
    } else at = text.indexOf('](', at + 2);
  }
  return out + text.slice(from);
}

function inlineDestination(
  text: string,
  i: number,
  isSpace: (c: string | undefined) => boolean,
): { start: number; end: number; close: number } | null {
  let j = i;
  while (isSpace(text[j])) j++;
  let start: number;
  let end: number;
  if (text[j] === '<') {
    start = j + 1;
    let m = start;
    while (m < text.length && text[m] !== '>') {
      if (text[m] === '\n' || text[m] === '<') return null;
      m += text[m] === '\\' ? 2 : 1;
    }
    if (m >= text.length) return null;
    end = m;
    j = m + 1;
  } else {
    start = j;
    let depth = 0;
    let m = j;
    for (; m < text.length; m++) {
      const c = text[m];
      if (c === '\\' && m + 1 < text.length) {
        m++;
        continue;
      }
      if (isSpace(c) || c < ' ') break;
      if (c === '(') depth++;
      else if (c === ')') {
        if (depth === 0) break;
        depth--;
      }
    }
    if (depth !== 0) return null;
    end = m;
    j = m;
  }
  let k = j;
  while (isSpace(text[k])) k++;
  const opener = text[k];
  if (k > j && (opener === '"' || opener === "'" || opener === '(')) {
    const closer = opener === '(' ? ')' : opener;
    let m = k + 1;
    while (m < text.length && text[m] !== closer) m += text[m] === '\\' ? 2 : 1;
    if (m >= text.length) return null;
    k = m + 1;
    while (isSpace(text[k])) k++;
  }
  return text[k] === ')' ? { start, end, close: k + 1 } : null;
}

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
    rewriteInlineLinks(prose, fix)
      .replace(REFERENCE_DEF, (_m, a: string, t: string, b: string) => a + fix(t) + b)
      .replace(HTML_ATTR, (_m, a: string, q: string, t: string) => a + q + fix(t) + q),
  );
  return { output, errors };
}
