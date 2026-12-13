// Renders a page's Liquid the way Jekyll 3.9 does: Jekyll's `include` syntax (`include x.html a="b"`, read as
// `include.a`), its filters, `site.data`, `site.posts` and `site.time`, and `{% raw %}`. An undefined variable renders
// empty, as in Jekyll; a second, strict pass reports it.
import path from 'node:path';
import { Liquid } from 'liquidjs';
import type { FrontMatter, JekyllSite } from './jekyll.ts';
import { readData } from './jekyll.ts';

export interface LiquidResult {
  output: string;
  /** Liquid that failed to parse or render, or Liquid syntax left in the output: the page fails. */
  errors: string[];
  /** Undefined variables, rendered empty as Jekyll renders them: reported, not failed. */
  warnings: string[];
}

export interface LiquidSite {
  engine: Liquid;
  site: Record<string, unknown>;
}

const RAW_BLOCK = /\{%-?\s*raw\s*-?%\}([\s\S]*?)\{%-?\s*endraw\s*-?%\}/g;
const PLACEHOLDER = /\u0000RAW(\d+)\u0000/g;

/** Jekyll's `relative_url`, with an empty `baseurl`: the path, `/`-rooted. Links are rewritten for the version later. */
export function relativeUrl(v: unknown, baseurl = ''): string {
  const s = v === undefined || v === null ? '' : String(v);
  if (/^[a-z][a-z0-9+.-]*:/i.test(s) || s.startsWith('//')) return s;
  return baseurl + (s.startsWith('/') ? s : '/' + s);
}

function toDate(v: unknown): Date | null {
  if (v instanceof Date) return v;
  if (v === 'now' || v === 'today') return new Date();
  const s = String(v ?? '').trim();
  // Jekyll's `2026-11-25 09:00:00 +0000` and a bare `2026-11-25`, which JavaScript does not all parse.
  const m = /^(\d{4}-\d{2}-\d{2})(?:[ T](\d{2}:\d{2}(?::\d{2})?)\s*(Z|[+-]\d{2}:?\d{2})?)?$/.exec(s);
  if (m) {
    const zone = m[3] === undefined || m[3] === 'Z' ? 'Z' : m[3].replace(/^([+-]\d{2})(\d{2})$/, '$1:$2');
    const d = new Date(`${m[1]}T${m[2] ?? '00:00:00'}${zone}`);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  const d = new Date(s);
  return Number.isNaN(d.getTime()) ? null : d;
}

export function createLiquid(site: JekyllSite, now: Date = new Date()): LiquidSite {
  const engine = new Liquid({
    root: [path.join(site.root, '_includes')],
    partials: [path.join(site.root, '_includes')],
    extname: '',
    jekyllInclude: true,
    dynamicPartials: false,
    strictFilters: true,
    lenientIf: true,
    timezoneOffset: 0,
    cache: true,
  });
  const siteUrl = typeof site.config.url === 'string' ? site.config.url.replace(/\/$/, '') : '';
  const baseurl = typeof site.config.baseurl === 'string' ? site.config.baseurl.replace(/\/$/, '') : '';
  engine.registerFilter('relative_url', (v: unknown) => relativeUrl(v, baseurl));
  engine.registerFilter('absolute_url', (v: unknown) => {
    const r = relativeUrl(v, baseurl);
    return /^[a-z][a-z0-9+.-]*:/i.test(r) ? r : siteUrl + r;
  });
  engine.registerFilter('jsonify', (v: unknown) => JSON.stringify(v ?? null));
  // markdownify's output goes back into a Markdown page, which renders it: the Markdown can stay as it is.
  engine.registerFilter('markdownify', (v: unknown) => String(v ?? ''));
  engine.registerFilter('xml_escape', (v: unknown) =>
    String(v ?? '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;'),
  );
  engine.registerFilter('date_to_xmlschema', (v: unknown) => {
    const d = toDate(v);
    return d ? d.toISOString().replace(/\.\d{3}Z$/, '+00:00') : String(v ?? '');
  });
  engine.registerFilter('slugify', (v: unknown) =>
    String(v ?? '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, ''),
  );
  const dateFilter = engine.filters['date'];
  engine.registerFilter('date', function (this: unknown, v: unknown, ...args: unknown[]) {
    const d = toDate(v);
    return (dateFilter as (...a: unknown[]) => unknown).call(this, d ?? v, ...args);
  });

  const posts = site.pages
    .filter((p) => p.isPost)
    .map((p) => {
      const fileDate = /^_posts\/(\d{4}-\d{2}-\d{2})-/.exec(p.rel)?.[1] ?? '';
      const date = toDate(p.frontMatter.date ?? fileDate);
      return { ...p.frontMatter, url: p.url, date: date ? date.toISOString() : fileDate, tags: p.frontMatter.tags ?? [] };
    })
    .sort((a, b) => (a.date < b.date ? 1 : a.date > b.date ? -1 : 0));
  const tags: Record<string, unknown[]> = {};
  for (const post of posts) for (const t of post.tags as unknown[]) (tags[String(t)] ??= []).push(post);

  return {
    engine,
    site: { ...site.config, data: readData(site.root), posts, tags, time: now.toISOString(), pages: [] },
  };
}

/** Renders one page's body: `page` is its front matter plus `url`. */
export function renderLiquid(liquid: LiquidSite, body: string, page: FrontMatter): LiquidResult {
  const errors: string[] = [];
  const warnings: string[] = [];
  const raws: string[] = [];
  const protectedBody = body.replace(RAW_BLOCK, (_m, inner: string) => {
    raws.push(inner);
    return `\u0000RAW${raws.length - 1}\u0000`;
  });
  const scope = { site: liquid.site, page, paginator: {} };
  const laxBody = protectedBody.replace(OUTPUT_TAG, (m, inner: string) => {
    try {
      liquid.engine.parse(m);
      return m;
    } catch (e) {
      // A filter the converter does not define is a gap in the converter, not lax Liquid: it fails the page below.
      if (/undefined filter/.test(firstLine(e))) return m;
      const out = laxOutput(liquid, inner, scope);
      warnings.push(
        `invalid Liquid output ${abbreviate(m)} rendered as Jekyll's lax parser does, as ${JSON.stringify(out)}: wrap it in a raw block`,
      );
      raws.push(out);
      return `\u0000RAW${raws.length - 1}\u0000`;
    }
  });
  let output = body;
  try {
    const tpl = liquid.engine.parse(laxBody);
    output = liquid.engine.renderSync(tpl, scope) as string;
    try {
      liquid.engine.renderSync(tpl, scope, { strictVariables: true });
    } catch (e) {
      warnings.push(`undefined Liquid variable, rendered empty as Jekyll does: ${firstLine(e)}`);
    }
  } catch (e) {
    errors.push(`Liquid failed: ${firstLine(e)}`);
    return { output: body, errors, warnings };
  }
  const left = output.match(/\{\{[\s\S]*?\}\}|\{%[\s\S]*?%\}/);
  if (left) errors.push(`Liquid left in the output: ${left[0].slice(0, 80)}`);
  output = output.replace(PLACEHOLDER, (_m, i: string) => raws[Number(i)]);
  return { output, errors, warnings };
}

const OUTPUT_TAG = /\{\{([\s\S]*?)\}\}/g;
/** Ruby Liquid's QuotedFragment: what its lax parser takes as the variable of an output tag it cannot parse. */
const QUOTED_FRAGMENT = /"[^"]*"|'[^']*'|(?:[^\s,|'"]|"[^"]*"|'[^']*')+/;

/**
 * What Jekyll 3.9 (Liquid 4, `error_mode: warn`) prints for an output tag strict parsing rejects: the first fragment,
 * a literal as it is, a variable's value, anything else nothing. A Scaladoc `{{{ ... }}}` block prints `}`.
 */
export function laxOutput(liquid: LiquidSite, inner: string, scope: object): string {
  const fragment = QUOTED_FRAGMENT.exec(inner.replace(/^-|-$/g, ''))?.[0] ?? '';
  if (/^(["']).*\1$/s.test(fragment)) return fragment.slice(1, -1);
  if (/^-?\d+(\.\d+)?$/.test(fragment)) return fragment;
  if (/^[A-Za-z_][\w-]*(\.[A-Za-z_][\w-]*)*$/.test(fragment)) {
    try {
      return String(liquid.engine.parseAndRenderSync(`{{ ${fragment} }}`, scope));
    } catch {
      return '';
    }
  }
  return '';
}

function abbreviate(s: string): string {
  const one = s.replace(/\s+/g, ' ');
  return one.length > 40 ? one.slice(0, 37) + '...' : one;
}

function firstLine(e: unknown): string {
  const msg = e instanceof Error ? e.message : String(e);
  return msg.split('\n')[0];
}
