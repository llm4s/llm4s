// The links of one built version of the new site that the links validator does not see (#3784).
//
//   node checks/links.ts --root <dir> --base /next/
//
// starlight-links-validator checks every link in the pages' content, anchors included, and with sameSitePolicy
// 'validate' (astro.config.mjs) the links written with the site's address too. It does not read what the theme adds
// around the content: the tabs, the header, the banner, the version menu, the <head> (canonical URL, share image,
// favicon, scripts and styles), or the redirect pages Astro writes for each page's old URLs. This check reads every
// `href` and `src` of every built page (the share image's `content` too), and fails on a link into the site that names
// nothing it serves:
//
//   - a path in this version (`/next/...`, or https://llm4s.org/next/...) must be a file of the build, a folder's
//     index.html for a path ending in `/`;
//   - a path the live site serves for every version is accepted: `/` (the live docs, which the preview banner links),
//     the Scaladoc, llms.txt and the feeds (convert/src/links.ts, isLiveOnlyLink), and /versions.json, which the deploy
//     writes;
//   - another version's folder (from site/versions.yml) is accepted: that version is checked on its own;
//   - any other path on the site is an error: it is a page of no version, served only by the live Jekyll site until the
//     cutover (#3785) and by nothing after it.
//
// Exit 0: every link resolves. 1: a link does not. 2: a usage error.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { isLiveOnlyLink, LIVE_ORIGIN } from '../convert/src/links.ts';
import { readVersions, rewriteUrlAttributes } from '../versions/versions.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const LIVE = /^https?:\/\/(?:www\.)?llm4s\.org(?=\/|$|[?#])/i;
const OTHER_SCHEME = /^[a-z][a-z0-9+.-]*:/i;

export function htmlFiles(dir: string): string[] {
  const out: string[] = [];
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) out.push(...htmlFiles(p));
    else if (e.name.endsWith('.html')) out.push(p);
  }
  return out.sort();
}

/** Every URL a page links or loads: href and src attributes, and the share image of its <head>. */
export function urlsOf(html: string): string[] {
  const urls: string[] = [];
  rewriteUrlAttributes(html, (v) => {
    urls.push(v);
    return v;
  });
  for (const m of html.matchAll(/<meta\s[^>]*(?:property|name)="(?:og:image|twitter:image)"[^>]*>/gi)) {
    const c = /\scontent="([^"]*)"/.exec(m[0]);
    if (c) urls.push(c[1]);
  }
  return urls.map((u) => u.replace(/&amp;/g, '&'));
}

export interface LinkContext {
  /** The folder served at the site's root. */
  root: string;
  /** This version's folder, `/next/`. */
  base: string;
  /** Every version's folder, this one's included. */
  bases: string[];
}

/** Why `url`, found on the page served at `pageUrl`, names nothing; null when it resolves or is not the site's. */
export function problemOf(ctx: LinkContext, pageUrl: string, url: string): string | null {
  const raw = url.trim();
  if (raw === '' || raw.startsWith('#') || raw.startsWith('//')) return null;
  let p: string;
  if (LIVE.test(raw)) {
    if (isLiveOnlyLink(raw)) return null;
    p = raw.replace(LIVE, '') || '/';
  } else if (OTHER_SCHEME.test(raw)) {
    return null;
  } else if (raw.startsWith('/')) {
    if (isLiveOnlyLink(LIVE_ORIGIN + raw)) return null;
    p = raw;
  } else {
    p = path.posix.join(pageUrl.endsWith('/') ? pageUrl : path.posix.dirname(pageUrl) + '/', raw);
    if (raw.endsWith('/') && !p.endsWith('/')) p += '/';
  }
  p = p.split('#')[0].split('?')[0];
  if (p === '' || p === '/' || p === '/versions.json') return null;
  if (!p.startsWith(ctx.base)) {
    return ctx.bases.some((b) => p.startsWith(b)) ? null : `${raw} is in no version of the site`;
  }
  let decoded: string;
  try {
    decoded = p.split('/').map(decodeURIComponent).join('/');
  } catch {
    return `${raw} is not a valid URL path`;
  }
  const file = path.join(ctx.root, decoded.endsWith('/') ? decoded + 'index.html' : decoded);
  return fs.existsSync(file) && fs.statSync(file).isFile() ? null : `${raw} names nothing the build serves`;
}

/** Every broken link of the version, as `<page>: <reason>`. */
export function checkLinks(ctx: LinkContext): { pages: number; links: number; problems: string[] } {
  const dir = path.join(ctx.root, ctx.base);
  const problems: string[] = [];
  let links = 0;
  const files = htmlFiles(dir);
  for (const f of files) {
    const rel = path.relative(ctx.root, f).split(path.sep).join('/');
    const pageUrl = '/' + rel.replace(/(^|\/)index\.html$/, '$1');
    const seen = new Set<string>();
    let html = fs.readFileSync(f, 'utf8');
    // The 404 page is served for any missing path; Starlight gives it a canonical URL of <base>404/, which is not one.
    if (rel === ctx.base.slice(1) + '404.html') html = html.replace(/<link\s[^>]*rel="canonical"[^>]*>/gi, '');
    for (const u of urlsOf(html)) {
      links++;
      const why = problemOf(ctx, pageUrl, u);
      if (why && !seen.has(why)) {
        seen.add(why);
        problems.push(`${rel}: ${why}`);
      }
    }
  }
  return { pages: files.length, links, problems };
}

function arg(name: string): string {
  const i = process.argv.indexOf(`--${name}`);
  const v = i >= 0 ? process.argv[i + 1] : undefined;
  if (v === undefined) {
    process.stderr.write(`links: --${name} is required\n`);
    process.exit(2);
  }
  return v;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const root = path.resolve(arg('root'));
  const base = arg('base');
  if (!/^\/([A-Za-z0-9._-]+\/)+$/.test(base) || !fs.existsSync(path.join(root, base))) {
    process.stderr.write(`links: --base must be a built version's folder, like /next/: ${base}\n`);
    process.exit(2);
  }
  const versions = readVersions(process.env.SITE_VERSIONS ?? path.join(SITE, 'versions.yml'));
  const bases = [...new Set([base, ...versions.versions.map((v) => v.base)])];
  const { pages, links, problems } = checkLinks({ root, base, bases });
  for (const p of problems) process.stdout.write(`::error::${p}\n`);
  if (problems.length) {
    process.stderr.write(`links: ${problems.length} broken link(s) in ${base}\n`);
    process.exit(1);
  }
  process.stdout.write(`ok: ${links} links of ${pages} pages of ${base} resolve\n`);
}
