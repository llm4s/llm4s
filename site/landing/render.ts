// node landing/render.ts --src <docs dir> --base /next/ [--edit-links yes|no] [--out DIR] [--public DIR] [--data DIR]
//
// The pages convert/manifest.yml skips (the home page, the landing-layout pages and the community pages with HTML
// includes) are built here, after the converter has run, from the same docs/ at the same ref (#3782). Each page's own
// source is rendered as Jekyll renders it: its Liquid, with the HTML includes reading docs/_data at build time, then
// its kramdown and its links, through the converter's own functions. So these pages carry no copied content, and an
// edit to docs/index.md or docs/_data/events.yml on main reaches the new site with no change here. The result replaces
// the converter's placeholder in the content collection; the styling of the landing classes (lp-*) is
// src/styles/landing.css. The home page also gets the persona band (personas.yml beside this file). It also writes
// src/generated/site.json, the site facts Head.astro's structured data states.
//
// Exits 1 when a page fails to render (Liquid, a link that resolves to nothing), as the converter does.
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse as parseYaml, stringify as stringifyYaml } from 'yaml';
import { convertPage, newUrlOf, outputPath, slugOf, OWN_PUBLIC, safeDest, safeWrite } from '../convert/src/convert.ts';
import type { PageContext } from '../convert/src/convert.ts';
import { readSite } from '../convert/src/jekyll.ts';
import { createLiquid, renderLiquid } from '../convert/src/liquid.ts';
import { readManifest } from '../convert/src/manifest.ts';
import { renderPersonaBand } from './personas.ts';
import { htmlSafeForMarkdown } from './html.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function arg(name: string, fallback?: string): string {
  const i = process.argv.indexOf(`--${name}`);
  const v = i >= 0 ? process.argv[i + 1] : fallback;
  if (v === undefined) {
    process.stderr.write(`landing: --${name} is required\n`);
    process.exit(2);
  }
  return v;
}

const src = path.resolve(arg('src'));
const base = arg('base');
const out = path.resolve(arg('out', path.join(SITE, 'src', 'content', 'docs')));
const publicDir = path.resolve(arg('public', path.join(SITE, 'public')));
const dataDir = path.resolve(arg('data', path.join(SITE, 'src', 'generated')));
const manifest = readManifest(path.join(SITE, 'convert', 'manifest.yml'));

const site = readSite(src);
const usedAssets = new Set<string>();
const ctx: PageContext = {
  site,
  liquid: createLiquid(site),
  links: { site, base, newUrl: (p) => newUrlOf(base, p), usedAssets },
  base,
  editLinks: arg('edit-links', 'no') === 'yes',
};

let failed = 0;
const built: string[] = [];
// Each page's scripts as its Liquid renders them: landing/check-scripts.ts finds every one, byte for byte, in the
// built page, so no Markdown step can have touched them (the events countdown, the event lists).
const scripts: Record<string, string[]> = {};
for (const entry of manifest) {
  const page = site.pages.find((p) => p.rel === entry.page);
  if (!page) continue;
  const { text, report } = convertPage(ctx, page);
  if (report.errors.length) {
    failed++;
    for (const e of report.errors) process.stdout.write(`  FAILED ${page.rel}: ${e}\n`);
    continue;
  }
  const rendered = renderLiquid(ctx.liquid, page.body, { ...page.frontMatter, url: page.url, path: page.rel }).output;
  scripts[slugOf(page.url)] = rendered.match(/<script\b[^>]*>[\s\S]*?<\/script>/gi) ?? [];
  const m = /^---\n([\s\S]*?)\n---\n\n([\s\S]*)$/.exec(text);
  if (!m) throw new Error(`landing: ${page.rel}: unexpected converter output`);
  const fm = parseYaml(m[1]) as Record<string, unknown>;
  let body = m[2];
  const landing = page.frontMatter.layout === 'landing';
  if (page.rel === 'index.md') body = insertAfterFirstSection(body, renderPersonaBand(ctx, page));
  if (landing) {
    // A landing page is its own design: full width, no table of contents, its own first heading, and none of
    // Starlight's Markdown styles (`not-content`).
    fm.template = 'splash';
    fm.tableOfContents = false;
    fm.landing = true;
    body = `<div class="llm4s-landing not-content">\n${htmlSafeForMarkdown(body)}\n</div>`;
  }
  // The community pages are Markdown with HTML includes (the event cards, the follow links): Markdown as converted.
  const err = safeWrite(out, outputPath(page), `---\n${stringifyYaml(fm, { lineWidth: 0 })}---\n\n${body.replace(/\s*$/, '\n')}`);
  if (err) {
    failed++;
    process.stdout.write(`  FAILED ${page.rel}: ${err}\n`);
    continue;
  }
  built.push(page.rel);
}

// The files these pages link (event photos, people's pictures), copied as the converter copies its own.
for (const asset of [...usedAssets].sort()) {
  const from = safeDest(src, asset);
  const err = 'error' in from ? from.error : safeWrite(publicDir, asset, { from: from.path }, [OWN_PUBLIC]);
  if (err) {
    failed++;
    process.stdout.write(`  FAILED ${asset}: ${err}\n`);
  }
}

// The facts Head.astro's structured data states, read from docs/ at this ref as the Jekyll site's structured-data.html read them.
const cfg = site.config as Record<string, unknown>;
const data = ctx.liquid.site.data as Record<string, Record<string, unknown> | undefined>;
const social = (cfg.social as { links?: unknown } | undefined)?.links;
const siteMeta = {
  title: String(cfg.title ?? 'LLM4S'),
  description: String(cfg.description ?? '').trim(),
  url: String(cfg.url ?? 'https://llm4s.org'),
  logo: typeof cfg.logo === 'string' ? cfg.logo : null,
  social: Array.isArray(social) ? social.map(String) : [],
  repo: typeof data.project?.repo_url === 'string' ? data.project.repo_url : null,
  latestRelease: data.project?.latest_release !== undefined ? String(data.project.latest_release) : null,
};
const metaErr =
  safeWrite(dataDir, 'site.json', JSON.stringify(siteMeta, null, 2) + '\n') ??
  safeWrite(dataDir, 'landing-scripts.json', JSON.stringify(scripts, null, 2) + '\n');
if (metaErr) throw new Error(`landing: ${metaErr}`);

process.stdout.write(`landing ${base}: ${built.length} hand-built pages rendered, ${failed} failed; ${usedAssets.size} files\n`);
process.exit(failed ? 1 : 0);

/** The persona band goes right after the hero, the page's first section. */
function insertAfterFirstSection(body: string, band: string): string {
  const at = body.indexOf('</section>');
  if (at < 0) return band + '\n\n' + body;
  const end = at + '</section>'.length;
  return `${body.slice(0, end)}\n${band}\n${body.slice(end)}`;
}
