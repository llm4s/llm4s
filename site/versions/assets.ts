// The shared asset pool of the versioned docs site (part of #3770): each version's images, fonts and PDFs deployed once
// for every version, so a release adds its pages and only the assets no earlier version has.
//
// A merge plans everything before it writes anything (planAssets): it reads the built versions, never changes them,
// and returns either the plan or every problem found. The plan:
//   0. a file something no rewrite reaches names stays at its URL, neither pooled nor dropped, its references left as
//      they are: the thumbnail of a Pagefind result (meta.image, inside the compressed fragments), Pagefind's own
//      files, any file whose name a script (inline ones and event handlers included), inline JSON, data file,
//      manifest, sitemap, llms*.txt or a feed's text mentions, and an SVG that loads other files, with those files;
//   1. a frozen Jekyll build drops the files under image_assets/ that nothing references (Jekyll copies all of
//      docs/image_assets, linked or not);
//   2. every other binary file a page, style sheet or feed attribute resolves to goes to /_assets/<first 16 hex of its SHA-256>.<ext>, one file
//      for identical bytes in any version;
//   3. every reference to a pooled file is rewritten to the pool: in HTML the attribute values of src, href, srcset,
//      imagesrcset, poster, the content of an og:image or twitter:image meta tag, url(...) in a style attribute or a
//      <style> element, and the URL strings of JSON-LD; in CSS url(...); in a feed (XML) the url, href and src
//      attributes. Text, code (escaped in the page), comments and scripts other than JSON-LD are never touched;
//   4. every reference in the result that resolves to a binary file of a version or of the pool must name a file the
//      merge writes, or the plan fails, listing all of them.
//
// A reference is resolved to the file it names first (relative to its page or style sheet, root-relative, or absolute
// on the site's own address; HTML entities and percent-encoding decoded), and only one that resolves to a pooled file
// is rewritten. An absolute reference (a share card's og:image) stays absolute: <site>/_assets/<name>.
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { strictlyInside } from '../convert/src/safe-fs.ts';
import type { Kind } from './versions.ts';

/** The pool's folder at the site's root. */
export const POOL = '_assets';

/** Files that are never pooled: pages, style sheets, scripts, data and text, which other files name by path. */
const TEXT_EXTENSIONS = new Set(['html', 'htm', 'css', 'js', 'mjs', 'cjs', 'json', 'xml', 'txt', 'md', 'map', 'webmanifest', 'tsv', 'csv', 'yml', 'yaml']);

export interface BuiltVersion {
  /** Its folder name, `1.1`. */
  name: string;
  /** `/1.1/`. */
  base: string;
  kind: Kind;
  /** The built folder, resolved. */
  dir: string;
}

export interface AssetPlan {
  /** Pool file name (`<hash>.<ext>`) to the first source file with those bytes. */
  pool: Map<string, string>;
  /** Per version, the source files (absolute) not copied: pooled or dropped. */
  skip: Set<string>;
  /** Source file (absolute) to its rewritten content. */
  rewritten: Map<string, string>;
  stats: {
    pooledFiles: number;
    pooledBytes: number;
    poolFiles: number;
    poolBytes: number;
    droppedFiles: number;
    droppedBytes: number;
    rewrittenFiles: number;
    /** Binary files kept at their URL because Pagefind, a script, data or text file names them (and Pagefind's own). */
    pinnedFiles: number;
    pinnedBytes: number;
    /** Binary files no reference resolves to, kept where they are (their address still works). */
    unreferencedKept: string[];
  };
}

/** The extension of `file`, lower case, without the dot; '' when it has none. */
function extOf(file: string): string {
  if (file.endsWith('/')) return '';
  const b = path.posix.basename(file);
  const i = b.lastIndexOf('.');
  const e = i > 0 ? b.slice(i + 1).toLowerCase() : '';
  // A version's folder (`/1.0`) has no extension: one needs a letter.
  return /^[a-z0-9]*[a-z][a-z0-9]*$/.test(e) ? e : '';
}

/** A binary asset: a file with an extension that is not a page, style sheet, script, data or text. */
export function isBinaryAsset(file: string): boolean {
  const e = extOf(file);
  return e !== '' && !TEXT_EXTENSIONS.has(e);
}

type Doc = 'html' | 'css' | 'xml';

function docKind(file: string): Doc | null {
  const e = extOf(file);
  if (e === 'html' || e === 'htm') return 'html';
  if (e === 'css') return 'css';
  if (e === 'xml') return 'xml';
  return null;
}

const ENTITIES: Record<string, string> = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ' };

/** An HTML attribute value with its character references decoded. */
export function decodeEntities(s: string): string {
  return s.replace(/&(#x[0-9a-f]+|#[0-9]+|[a-z]+);/gi, (all, e: string) => {
    if (e[0] === '#') {
      const n = e[1] === 'x' || e[1] === 'X' ? parseInt(e.slice(2), 16) : parseInt(e.slice(1), 10);
      return Number.isFinite(n) && n > 0 && n <= 0x10ffff ? String.fromCodePoint(n) : all;
    }
    return ENTITIES[e.toLowerCase()] ?? all;
  });
}

function escapeAttribute(s: string, quote: string): string {
  const out = s.replace(/&/g, '&amp;');
  return quote === '"' ? out.replace(/"/g, '&quot;') : quote === "'" ? out.replace(/'/g, '&#39;') : out;
}

/** A reference value (already entity-decoded) and what it is rewritten to; unchanged when `f` returns it as is. */
export type RefRewrite = (value: string) => string;

/** Every url(...) of a style sheet or style attribute, rewritten by `f`. */
export function rewriteCss(css: string, f: RefRewrite): string {
  return css.replace(/url\(\s*(?:"([^"]*)"|'([^']*)'|([^)'"\s]*))\s*\)/gi, (all, dq?: string, sq?: string, bare?: string) => {
    const value = dq ?? sq ?? bare ?? '';
    const next = f(value);
    if (next === value) return all;
    const q = dq !== undefined ? '"' : sq !== undefined ? "'" : '';
    return `url(${q}${next}${q})`;
  });
}

/**
 * A srcset value, each candidate's URL rewritten by `f`, parsed as the HTML standard's "parse a srcset attribute": a URL
 * runs to the next whitespace, so it may hold commas; commas at its end end the candidate (no descriptors); otherwise
 * its descriptors run to the next comma outside parentheses. Everything but the URLs is kept byte for byte.
 */
export function rewriteSrcset(srcset: string, f: RefRewrite): string {
  let out = '';
  let i = 0;
  const n = srcset.length;
  const space = (c: string): boolean => /[\t\n\f\r ]/.test(c);
  while (i < n) {
    const from = i;
    while (i < n && (space(srcset[i]) || srcset[i] === ',')) i++;
    out += srcset.slice(from, i);
    if (i >= n) break;
    const urlStart = i;
    while (i < n && !space(srcset[i])) i++;
    let urlEnd = i;
    let ended = false;
    while (urlEnd > urlStart && srcset[urlEnd - 1] === ',') {
      urlEnd--;
      ended = true;
    }
    if (urlEnd > urlStart) out += f(srcset.slice(urlStart, urlEnd));
    out += srcset.slice(urlEnd, i);
    if (ended) continue;
    // Descriptors: to the next comma outside parentheses.
    const descStart = i;
    let depth = 0;
    while (i < n && !(srcset[i] === ',' && depth === 0)) {
      if (srcset[i] === '(') depth++;
      else if (srcset[i] === ')' && depth > 0) depth--;
      i++;
    }
    out += srcset.slice(descStart, i);
  }
  return out;
}

const IMAGE_META = /^(og:image(:url|:secure_url)?|twitter:image(:src)?)$/i;
const HTML_URL_ATTRIBUTES = new Set(['src', 'href', 'poster']);
const XML_URL_ATTRIBUTES = new Set(['src', 'href', 'url']);
const ATTRIBUTE = /(\s)([^\s"'<>/=]+)(\s*=\s*)(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))/g;

/** One tag's reference attributes rewritten; every other attribute, and the tag's layout, kept byte for byte. */
function rewriteTag(tag: string, doc: Doc, f: RefRewrite): string {
  const attrs = new Map<string, string>();
  for (const m of tag.matchAll(ATTRIBUTE)) attrs.set(m[2].toLowerCase(), decodeEntities(m[4] ?? m[5] ?? m[6] ?? ''));
  const name = /^<([a-zA-Z][^\s/>]*)/.exec(tag)?.[1].toLowerCase() ?? '';
  const imageMeta = doc === 'html' && name === 'meta' && IMAGE_META.test(attrs.get('property') ?? attrs.get('name') ?? '');
  return tag.replace(ATTRIBUTE, (all, sp: string, key: string, eq: string, dq?: string, sq?: string, bare?: string) => {
    const k = key.toLowerCase();
    const raw = dq ?? sq ?? bare ?? '';
    const q = dq !== undefined ? '"' : sq !== undefined ? "'" : '';
    const value = decodeEntities(raw);
    let next = value;
    if (doc === 'xml') {
      if (XML_URL_ATTRIBUTES.has(k)) next = f(value);
    } else if (HTML_URL_ATTRIBUTES.has(k)) next = f(value);
    else if (k === 'srcset' || k === 'imagesrcset') next = rewriteSrcset(value, f);
    else if (k === 'content' && imageMeta) next = f(value);
    else if (k === 'style') next = rewriteCss(value, f);
    if (next === value) return all;
    return `${sp}${key}${eq}${q || '"'}${escapeAttribute(next, q || '"')}${q || '"'}`;
  });
}

/** The URL strings of a JSON-LD block (whole string values that are a URL or a path, not prose), rewritten by `f`. */
function rewriteJsonLd(json: string, f: RefRewrite): string {
  return json.replace(/"((?:[^"\\]|\\.)*)"/g, (all) => {
    let value: string;
    try {
      value = JSON.parse(all) as string;
    } catch {
      return all;
    }
    if (typeof value !== 'string' || !/^(https?:\/\/|\/)\S*$/.test(value)) return all;
    const next = f(value);
    return next === value ? all : JSON.stringify(next);
  });
}

/** A page's comments, CDATA, raw-text elements (script, style, textarea, with their bodies) and other tags. */
function tokens(): RegExp {
  // A tag's attributes may hold < or > inside quotes.
  return /<!--[\s\S]*?-->|<!\[CDATA\[[\s\S]*?\]\]>|<(script|style|textarea)\b((?:[^<>"']|"[^"]*"|'[^']*')*)>([\s\S]*?)<\/\1\s*>|<[a-zA-Z](?:[^<>"']|"[^"]*"|'[^']*')*>/gi;
}

/**
 * The code and data of a page that no rewrite reaches: the body of every <script> but JSON-LD (scripts, inline JSON,
 * import maps) and every on* event handler attribute. A file named there is kept at its URL.
 */
export function inlineScripts(html: string): string {
  let out = '';
  for (const m of html.matchAll(tokens())) {
    const [all, raw, attrs, body] = m;
    if (all.startsWith('<!')) continue;
    if (raw?.toLowerCase() === 'script' && !/type\s*=\s*["']?application\/ld\+json/i.test(attrs ?? '')) out += `${body}\n`;
    const tag = raw === undefined ? all : `<${raw}${attrs ?? ''}>`;
    for (const a of tag.matchAll(ATTRIBUTE)) if (/^on/i.test(a[2])) out += `${decodeEntities(a[4] ?? a[5] ?? a[6] ?? '')}\n`;
  }
  return out;
}

/**
 * The references an SVG makes to other files: href, xlink:href and src attributes on any element, url(...) in its
 * styles and attributes, and @import. Fragments (`#id`), data: and other sites' URLs are left to the caller to skip.
 */
export function svgReferences(svg: string): string[] {
  const out: string[] = [];
  for (const m of svg.matchAll(/\s(?:xlink:href|href|src)\s*=\s*(?:"([^"]*)"|'([^']*)')/gi)) out.push(decodeEntities(m[1] ?? m[2] ?? ''));
  rewriteCss(svg, (v) => (out.push(decodeEntities(v)), v));
  for (const m of svg.matchAll(/@import\s+(?:"([^"]*)"|'([^']*)')/gi)) out.push(decodeEntities(m[1] ?? m[2] ?? ''));
  return out;
}

/**
 * Every reference of a page, style sheet or feed rewritten by `f` (called with each value, decoded). Text, comments,
 * CDATA, <script> other than JSON-LD and <textarea> bodies are kept as they are.
 */
export function rewriteReferences(text: string, doc: Doc, f: RefRewrite): string {
  if (doc === 'css') return rewriteCss(text, f);
  return text.replace(tokens(), (all, raw?: string, attrs?: string, body?: string) => {
    if (all.startsWith('<!')) return all;
    if (raw === undefined || doc === 'xml') return raw === undefined ? rewriteTag(all, doc, f) : all;
    const kind = raw.toLowerCase();
    const open = rewriteTag(`<${raw}${attrs ?? ''}>`, doc, f);
    const close = all.slice(all.lastIndexOf('</'));
    let inner = body ?? '';
    if (kind === 'style') inner = rewriteCss(inner, f);
    else if (kind === 'script' && /type\s*=\s*["']?application\/ld\+json/i.test(attrs ?? '')) inner = rewriteJsonLd(inner, f);
    return `${open}${inner}${close}`;
  });
}

/** Every reference of a page, style sheet or feed, decoded, in order. */
export function referencesOf(text: string, doc: Doc): string[] {
  const out: string[] = [];
  rewriteReferences(text, doc, (v) => {
    out.push(v);
    return v;
  });
  return out;
}

export interface Resolved {
  /** The site path it names, percent-decoded: `/1.1/image_assets/a b.png`. */
  path: string;
  /** Written as an absolute URL on the site's own address. */
  absolute: boolean;
  /** The query and fragment, as written. */
  suffix: string;
}

/**
 * The site path a reference names, from a file served at `fileUrl` (`/1.1/guide/index.html`) on `site`
 * (`https://llm4s.org`): relative, root-relative, or absolute on the site's address (http or https, or
 * protocol-relative); null for another site, a fragment, data:, mailto: and the like, or a malformed encoding.
 */
export function resolveReference(value: string, fileUrl: string, site: string): Resolved | null {
  let v = value.trim();
  if (v === '' || v.startsWith('#')) return null;
  let absolute = false;
  const host = site.replace(/^https?:/, '');
  for (const prefix of [site, site.replace(/^https:/, 'http:'), host]) {
    if (v.startsWith(`${prefix}/`)) {
      v = v.slice(prefix.length);
      absolute = true;
      break;
    }
  }
  if (!absolute && (v.startsWith('//') || /^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(v))) return null;
  const m = /^([^?#]*)(.*)$/s.exec(v)!;
  let pathname: string;
  try {
    pathname = new URL(m[1], `https://site.invalid${fileUrl}`).pathname;
    pathname = decodeURIComponent(pathname);
  } catch {
    return null;
  }
  return { path: pathname, absolute, suffix: m[2] };
}

/**
 * The string values of a Pagefind fragment's `meta` (title, image, ...), or null when the file is not a fragment as
 * Pagefind 1.x writes it: gzip of the signature `pagefind_dcd` followed by the fragment's JSON.
 */
export function pagefindMeta(file: string): string[] | null {
  try {
    const data = zlib.gunzipSync(fs.readFileSync(file));
    if (data.subarray(0, 12).toString('utf8') !== 'pagefind_dcd') return null;
    const json = JSON.parse(data.subarray(12).toString('utf8')) as { meta?: Record<string, unknown> };
    return Object.values(json.meta ?? {}).filter((v): v is string => typeof v === 'string');
  } catch {
    return null;
  }
}

/** The files under `dir`, relative, '/'-separated; a symbolic link is reported, never followed. */
function listFiles(dir: string, links: string[], rel = ''): string[] {
  return fs.readdirSync(path.join(dir, rel), { withFileTypes: true }).flatMap((e) => {
    const r = rel ? `${rel}/${e.name}` : e.name;
    if (e.isSymbolicLink()) {
      links.push(r);
      return [];
    }
    if (e.isDirectory()) return listFiles(dir, links, r);
    return e.isFile() ? [r] : [];
  });
}

interface FileInfo {
  version: BuiltVersion;
  rel: string;
  abs: string;
}

/**
 * Plans the pool for the versions being merged into a site served at `site`. Reads the builds, writes nothing. Returns
 * the plan, or every problem: a symbolic link in a build, a reference left pointing at a missing binary file.
 */
export function planAssets(site: string, versions: BuiltVersion[]): { plan: AssetPlan } | { errors: string[] } {
  const errors: string[] = [];
  const files = new Map<string, FileInfo>(); // site path -> file
  const docs: FileInfo[] = [];
  const otherText = new Map<string, string>(); // version -> its scripts, data, feeds and text, concatenated
  const fragments: FileInfo[] = [];
  for (const v of versions) {
    const links: string[] = [];
    let others = '';
    for (const rel of listFiles(v.dir, links)) {
      const info = { version: v, rel, abs: path.join(v.dir, ...rel.split('/')) };
      files.set(`${v.base}${rel}`, info);
      const kind = docKind(rel);
      if (kind) docs.push(info);
      // A feed's url, href and src attributes are rewritten; the rest of it (element text, escaped HTML) is not.
      if (kind === 'xml') others += `${rewriteReferences(fs.readFileSync(info.abs, 'utf8'), 'xml', () => '')}\n`;
      else if (kind === 'html') others += inlineScripts(fs.readFileSync(info.abs, 'utf8'));
      else if (kind !== 'css' && TEXT_EXTENSIONS.has(extOf(rel))) others += `${fs.readFileSync(info.abs, 'utf8')}\n`;
      if (rel.endsWith('.pf_fragment')) fragments.push(info);
    }
    for (const l of links) errors.push(`${v.name}/${l}: a symbolic link in the build`);
    otherText.set(v.name, others);
  }
  if (errors.length) return { errors };

  // Files that must stay at their URL, because something no rewrite reaches names them: Pagefind's search results
  // (a page's meta.image, shown as the result's thumbnail, inside the compressed fragments) and every script, data
  // file, feed, manifest, sitemap, text file or inline script that mentions the file's name (scripts load files by path
  // at run time); and an SVG that loads other files, with those files (its relative links hold only where it is). They
  // are neither pooled nor dropped, and the references to them are left as they are.
  const pinned = new Set<string>();
  for (const f of fragments) {
    const meta = pagefindMeta(f.abs);
    if (meta === null) {
      errors.push(`${f.version.name}/${f.rel}: not a Pagefind fragment this merge can read (gzip, pagefind_dcd, JSON)`);
      continue;
    }
    for (const value of meta) {
      const r = resolveReference(value, f.version.base, site);
      if (!r) continue;
      pinned.add(r.path);
      pinned.add(`${f.version.base}${r.path.slice(1)}`); // a URL Pagefind wrote without the base
    }
  }
  if (errors.length) return { errors };
  for (const [sitePath, f] of files) {
    if (!isBinaryAsset(f.rel)) continue;
    const name = path.posix.basename(f.rel);
    const others = otherText.get(f.version.name)!;
    if ([name, encodeURI(name), encodeURIComponent(name)].some((n) => others.includes(n))) pinned.add(sitePath);
  }

  const text = new Map<string, string>(docs.map((d) => [d.abs, fs.readFileSync(d.abs, 'utf8')]));
  const resolveIn = (d: FileInfo, value: string): Resolved | null => resolveReference(value, `${d.version.base}${d.rel}`, site);

  // Every site path a reference names.
  const referenced = new Set<string>();
  for (const d of docs) {
    for (const value of referencesOf(text.get(d.abs)!, docKind(d.rel)!)) {
      const r = resolveIn(d, value);
      if (r) referenced.add(r.path);
    }
  }

  // An SVG that loads another file of the site stays where its links resolve, with what it loads. Only an SVG that
  // survives (referenced, pinned, or outside a frozen image_assets/ that the prune empties) pins its dependencies,
  // and a pinned dependency that is itself such an SVG pins its own: repeated until nothing changes.
  const svgDeps = new Map<string, string[]>(); // SVG site path -> the site paths it loads
  for (const [sitePath, f] of files) {
    if (extOf(f.rel) !== 'svg') continue;
    const deps = svgReferences(fs.readFileSync(f.abs, 'utf8'))
      .map((value) => resolveReference(value, sitePath, site))
      .filter((r): r is Resolved => r !== null)
      .map((r) => r.path);
    if (deps.length) svgDeps.set(sitePath, deps);
  }
  const survives = (sitePath: string): boolean => {
    const f = files.get(sitePath)!;
    return pinned.has(sitePath) || referenced.has(sitePath) || !(f.version.kind === 'jekyll' && f.rel.startsWith('image_assets/'));
  };
  for (let changed = true; changed; ) {
    changed = false;
    for (const [svg, deps] of svgDeps) {
      if (!survives(svg)) continue;
      for (const p of [svg, ...deps]) {
        if (!pinned.has(p)) {
          pinned.add(p);
          changed = true;
        }
      }
    }
  }


  const skip = new Set<string>();
  const pool = new Map<string, string>();
  const target = new Map<string, string>(); // site path -> pool file name
  const stats: AssetPlan['stats'] = {
    pooledFiles: 0,
    pooledBytes: 0,
    poolFiles: 0,
    poolBytes: 0,
    droppedFiles: 0,
    droppedBytes: 0,
    rewrittenFiles: 0,
    pinnedFiles: 0,
    pinnedBytes: 0,
    unreferencedKept: [],
  };
  for (const [sitePath, f] of files) {
    if (!isBinaryAsset(f.rel)) continue;
    const size = fs.statSync(f.abs).size;
    // Pagefind's own files are loaded by its script, by path.
    if (pinned.has(sitePath) || f.rel.split('/').includes('pagefind')) {
      stats.pinnedFiles++;
      stats.pinnedBytes += size;
      continue;
    }
    if (!referenced.has(sitePath)) {
      // A frozen Jekyll build carries all of docs/image_assets: what nothing links is dropped.
      if (f.version.kind === 'jekyll' && f.rel.startsWith('image_assets/')) {
        skip.add(f.abs);
        stats.droppedFiles++;
        stats.droppedBytes += size;
      } else stats.unreferencedKept.push(`${f.version.name}/${f.rel}`);
      continue;
    }
    const hash = crypto.createHash('sha256').update(fs.readFileSync(f.abs)).digest('hex').slice(0, 16);
    const name = `${hash}.${extOf(f.rel)}`;
    if (!pool.has(name)) {
      pool.set(name, f.abs);
      stats.poolFiles++;
      stats.poolBytes += size;
    }
    target.set(sitePath, name);
    skip.add(f.abs);
    stats.pooledFiles++;
    stats.pooledBytes += size;
  }

  // Rewrite, then check every reference of the result.
  const rewritten = new Map<string, string>();
  const broken: string[] = [];
  for (const d of docs) {
    const before = text.get(d.abs)!;
    const doc = docKind(d.rel)!;
    const after = rewriteReferences(before, doc, (value) => {
      const r = resolveIn(d, value);
      const name = r && target.get(r.path);
      if (!r || !name) return value;
      return `${r.absolute ? site : ''}/${POOL}/${name}${r.suffix}`;
    });
    if (after !== before) rewritten.set(d.abs, after);
    for (const value of referencesOf(after, doc)) {
      const r = resolveIn(d, value);
      if (!r || !isBinaryAsset(r.path)) continue;
      if (r.path.startsWith(`/${POOL}/`)) {
        if (!pool.has(r.path.slice(POOL.length + 2))) broken.push(`${d.version.name}/${d.rel}: ${value} (not in /${POOL}/)`);
        continue;
      }
      const v = versions.find((x) => r.path.startsWith(x.base));
      if (!v) continue; // the live site's, or a version not merged: not this merge's to check
      const f = files.get(r.path);
      if (!f || skip.has(f.abs) || !strictlyInside(f.abs, v.dir)) broken.push(`${d.version.name}/${d.rel}: ${value} (no ${r.path})`);
    }
  }
  if (broken.length) return { errors: broken.map((b) => `broken reference: ${b}`) };
  stats.rewrittenFiles = rewritten.size;
  return { plan: { pool, skip, rewritten, stats } };
}
