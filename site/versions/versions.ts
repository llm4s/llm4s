// The versions of the docs site (#3783): site/versions.yml parsed and checked, the /versions.json the version menu
// reads, the merge of the built versions into the Pages artifact, and the post-processing of a frozen Jekyll build.
//
// Every write and delete goes through convert/src/safe-fs.ts: a version's folder and /versions.json are written only
// strictly inside the folder named for them, never through a symbolic link, and never over anything already there.
import fs from 'node:fs';
import path from 'node:path';
import { parse as parseYaml } from 'yaml';
import { realResolve, safeDest, safeRemove, safeWrite, strictlyInside } from '../convert/src/safe-fs.ts';
import { planAssets, POOL } from './assets.ts';
import type { AssetPlan, BuiltVersion } from './assets.ts';

export type Kind = 'starlight' | 'jekyll';

export interface Version {
  /** Its folder, and its name in the menu and versions.json (`1.1`, `next`). */
  version: string;
  label: string;
  /** The git ref its docs/ (Starlight) or its whole site (Jekyll) is built from. */
  ref: string;
  /** `/<version>/`. */
  base: string;
  kind: Kind;
  latest: boolean;
}

export interface Versions {
  /** While the new site is a preview beside the live one: every Starlight version noindex, with a banner. */
  preview: boolean;
  /** The address the site is served at, without a trailing slash. */
  site: string;
  versions: Version[];
}

/** One entry of /versions.json, as site/src/components/VersionMenu.astro reads it. */
export interface MenuEntry {
  version: string;
  label: string;
  url: string;
}

const NAME = /^[A-Za-z0-9._-]+$/;
const KINDS: Kind[] = ['starlight', 'jekyll'];

/** A version's name: one path segment of [A-Za-z0-9._-], not only dots. */
export function isSafeName(name: string): boolean {
  return NAME.test(name) && !/^\.+$/.test(name);
}

/**
 * A git ref that is safe to hand to git and to a shell argument: [A-Za-z0-9._/-], no leading `-` (an option to git),
 * no `..`, `//`, `@{`, leading or trailing `/`, or trailing `.lock` or `.`.
 */
export function isSafeRef(ref: string): boolean {
  return (
    /^[A-Za-z0-9._/-]+$/.test(ref) &&
    !ref.startsWith('-') &&
    !ref.startsWith('/') &&
    !ref.endsWith('/') &&
    !ref.endsWith('.') &&
    !ref.endsWith('.lock') &&
    !ref.includes('..') &&
    !ref.includes('//')
  );
}

/** Parses and checks site/versions.yml. Throws one error listing every problem. */
export function parseVersions(text: string): Versions {
  const errors: string[] = [];
  let raw: unknown;
  try {
    raw = parseYaml(text);
  } catch (e) {
    throw new Error(`versions.yml: not YAML: ${(e as Error).message}`);
  }
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) throw new Error('versions.yml: expected a mapping at the top level');
  const top = raw as Record<string, unknown>;
  for (const k of Object.keys(top)) if (!['preview', 'site', 'versions'].includes(k)) errors.push(`unknown key ${k}`);
  if (typeof top.preview !== 'boolean') errors.push('preview must be true or false');
  const site = typeof top.site === 'string' ? top.site.replace(/\/$/, '') : '';
  if (!/^https:\/\/[A-Za-z0-9.-]+(:[0-9]+)?$/.test(site)) errors.push(`site must be https://<host>, with no path: ${JSON.stringify(top.site)}`);
  const versions: Version[] = [];
  if (!Array.isArray(top.versions) || top.versions.length === 0) errors.push('versions must be a non-empty list');
  else {
    top.versions.forEach((entry: unknown, i: number) => {
      const at = `versions[${i}]`;
      if (!entry || typeof entry !== 'object' || Array.isArray(entry)) {
        errors.push(`${at}: expected a mapping`);
        return;
      }
      const e = entry as Record<string, unknown>;
      for (const k of Object.keys(e)) {
        if (!['version', 'label', 'ref', 'base', 'kind', 'latest'].includes(k)) errors.push(`${at}: unknown key ${k}`);
      }
      const str = (k: string): string => {
        const v = e[k];
        if (typeof v === 'string' && v.trim() !== '') return v;
        // An unquoted 1.0 is read as the number 1, so a number is refused rather than turned back into a string.
        errors.push(`${at}: ${k} must be a non-empty string${typeof v === 'number' ? ' (quote it: YAML reads 1.0 as 1)' : ''}`);
        return '';
      };
      const version = str('version');
      const label = str('label');
      const ref = str('ref');
      const base = str('base');
      const kind = str('kind');
      if (version && !isSafeName(version)) errors.push(`${at}: version must be one segment of [A-Za-z0-9._-], not only dots: ${version}`);
      if (version === POOL) errors.push(`${at}: version ${POOL} is the shared asset pool's folder`);
      if (ref && !isSafeRef(ref)) errors.push(`${at}: ref is not a plain tag or branch name: ${ref}`);
      if (base && version && base !== `/${version}/`) errors.push(`${at}: base must be /${version}/ (the menu names a build by its base): ${base}`);
      if (kind && !KINDS.includes(kind as Kind)) errors.push(`${at}: kind must be ${KINDS.join(' or ')}: ${kind}`);
      if (e.latest !== undefined && typeof e.latest !== 'boolean') errors.push(`${at}: latest must be true or false`);
      versions.push({ version, label, ref, base, kind: kind as Kind, latest: e.latest === true });
    });
    const seen = new Set<string>();
    for (const v of versions) {
      if (v.version && seen.has(v.version)) errors.push(`version ${v.version} is listed twice`);
      seen.add(v.version);
    }
    const latest = versions.filter((v) => v.latest);
    if (latest.length !== 1) errors.push(`exactly one version must be latest: true (found ${latest.length})`);
    else if (latest[0].kind !== 'starlight') errors.push(`the latest version (${latest[0].version}) must be a Starlight build`);
  }
  if (errors.length) throw new Error(`versions.yml:\n  ${errors.join('\n  ')}`);
  return { preview: top.preview as boolean, site, versions };
}

export function readVersions(file: string): Versions {
  return parseVersions(fs.readFileSync(file, 'utf8'));
}

/**
 * /versions.json: the versions in the file's order, or only those in `include` (the ones that built). A Starlight
 * version's url is its base on this site; a frozen Jekyll build's is absolute (site + base), which the menu follows as is.
 */
export function menuEntries(v: Versions, include?: string[]): MenuEntry[] {
  const unknown = (include ?? []).filter((name) => !v.versions.some((x) => x.version === name));
  if (unknown.length) throw new Error(`not in versions.yml: ${unknown.join(', ')}`);
  return v.versions
    .filter((x) => !include || include.includes(x.version))
    .map((x) => ({ version: x.version, label: x.label, url: x.kind === 'jekyll' ? `${v.site}${x.base}` : x.base }));
}

export function versionsJson(v: Versions, include?: string[]): string {
  return JSON.stringify(menuEntries(v, include), null, 2) + '\n';
}

/** What a merge did, for its log: the pool's numbers (assets.ts). */
export type MergeReport = AssetPlan['stats'];

/**
 * Adds each included version's folder from `from` (where the builds wrote them) to `into` (the Pages artifact, the live
 * site's _site), with its binary assets moved to the shared pool /_assets/ (assets.ts), and writes `into`/versions.json.
 * Every check runs first and nothing is written unless all pass: an included version unknown or not built, a source
 * that is a symbolic link, `from` and `into` nested in each other, a version folder, /_assets/ or versions.json that
 * `into` already has (the live site emitted that path), a symbolic link inside a build, and any reference that would
 * point at a missing file once the assets are pooled. The builds in `from` are read, never changed. Returns the problems
 * (empty when it merged) and, when it merged, the pool's numbers.
 */
export function mergeInto(v: Versions, from: string, into: string, include: string[], report?: (r: MergeReport) => void): string[] {
  const errors: string[] = [];
  const realFrom = realResolve(from);
  const realInto = realResolve(into);
  if (!fs.statSync(realInto, { throwIfNoEntry: false })?.isDirectory()) return [`${into} is not a folder`];
  if (realFrom === realInto || strictlyInside(realFrom, realInto) || strictlyInside(realInto, realFrom)) {
    return [`${from} and ${into} must not be the same folder or inside each other`];
  }
  if (include.length === 0) return ['no version to merge'];
  const byName = new Map(v.versions.map((x) => [x.version, x]));
  const built: BuiltVersion[] = [];
  for (const name of include) {
    const x = byName.get(name);
    if (!x) {
      errors.push(`${name} is not in versions.yml`);
      continue;
    }
    const src = path.join(realFrom, name);
    const st = fs.lstatSync(src, { throwIfNoEntry: false });
    if (!st) errors.push(`${name} was not built: no ${src}`);
    else if (st.isSymbolicLink() || !st.isDirectory()) errors.push(`${src} is not a folder (a symbolic link is refused)`);
    else built.push({ name, base: x.base, kind: x.kind, dir: src });
    const dest = safeDest(realInto, name);
    if ('error' in dest) errors.push(dest.error);
    else if (fs.lstatSync(dest.path, { throwIfNoEntry: false })) errors.push(`collision: the site already has /${name}/ (${dest.path})`);
  }
  for (const [file, shown] of [['versions.json', '/versions.json'], [POOL, `/${POOL}/`]]) {
    const d = safeDest(realInto, file);
    if ('error' in d) errors.push(d.error);
    else if (fs.lstatSync(d.path, { throwIfNoEntry: false })) errors.push(`collision: the site already has ${shown}`);
  }
  if (errors.length) return errors;
  const planned = planAssets(v.site, built);
  if ('errors' in planned) return planned.errors;
  const { plan } = planned;
  const content = versionsJson(v, include);
  for (const b of built) {
    for (const rel of filesUnder(b.dir)) {
      const abs = path.join(b.dir, rel);
      if (plan.skip.has(abs)) continue;
      const err = safeWrite(realInto, path.join(b.name, rel), plan.rewritten.get(abs) ?? { from: abs });
      if (err) return [err];
    }
  }
  for (const [name, src] of plan.pool) {
    const err = safeWrite(realInto, path.join(POOL, name), { from: src });
    if (err) return [err];
  }
  const err = safeWrite(realInto, 'versions.json', content);
  if (err) return [err];
  report?.(plan.stats);
  return [];
}

/** The files under `dir`, relative; planAssets has already refused a build with a symbolic link in it. */
function filesUnder(dir: string, rel = ''): string[] {
  return fs.readdirSync(path.join(dir, rel), { withFileTypes: true }).flatMap((e) => {
    const r = path.join(rel, e.name);
    if (e.isDirectory()) return filesUnder(dir, r);
    return e.isFile() ? [r] : [];
  });
}

/** The HTML files under `dir`, symbolic links neither followed nor listed. */
function htmlFiles(dir: string): string[] {
  return fs.readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = path.join(dir, e.name);
    if (e.isSymbolicLink()) return [];
    if (e.isDirectory()) return htmlFiles(p);
    return e.isFile() && e.name.endsWith('.html') ? [p] : [];
  });
}

const NOINDEX = '<meta name="robots" content="noindex">';

/** Paths the frozen build leaves at the site's root on purpose: built once, for every version, by the live deploy. */
const ROOT_SHARED = ['/scaladoc', '/llms', '/llms.txt', '/llms-full.txt', '/llm4s-rules.md'];
const LLMS_FILES = ['llms.txt', 'llms-full.txt', 'llm4s-rules.md'];

/** True when the URL path `p` (root-relative, decoded) names a file of the build in `root`, as Pages would serve it. */
function servedBy(root: string, p: string): boolean {
  const candidates = p.endsWith('/') ? [`${p}index.html`] : [p, `${p}.html`, `${p}/index.html`];
  return candidates.some((c) => {
    const file = path.resolve(root, '.' + c);
    return strictlyInside(file, root) && fs.lstatSync(file, { throwIfNoEntry: false })?.isFile() === true;
  });
}

/**
 * One `href` or `src` value of a frozen page served at `base`, rewritten:
 * - `<base>scaladoc/...` to the site's `/scaladoc/...` (no Scaladoc is built per version);
 * - `<base>llms.txt` (llms-full.txt, llm4s-rules.md) to `/llms<base>...`, which pages.yml builds for the latest release
 *   and the minor before it;
 * - a root-relative link the build did not prefix (a literal `/guide/x` in Markdown: `--baseurl` changes only
 *   `relative_url`) to `<base>...` when its target is in the build, so a reader stays in the old version. Absolute and
 *   protocol-relative URLs, the root's shared paths and a target the build does not have are left alone.
 */
export function frozenUrl(root: string, base: string, value: string): string {
  if (value.startsWith(`${base}scaladoc/`)) return `/scaladoc/${value.slice(`${base}scaladoc/`.length)}`;
  const m = /^([^?#]*)(.*)$/.exec(value)!;
  if (LLMS_FILES.some((f) => m[1] === base + f)) return `/llms${value}`;
  if (!value.startsWith('/') || value.startsWith('//') || value.startsWith(base)) return value;
  let p: string;
  try {
    p = decodeURIComponent(m[1]);
  } catch {
    return value;
  }
  if (ROOT_SHARED.some((r) => p === r || p.startsWith(`${r}/`))) return value;
  return servedBy(root, p) ? `${base}${value.slice(1)}` : value;
}

/** Every `href` and `src` attribute of every tag in `html`, rewritten by `f`; text (escaped code included) is not. */
export function rewriteUrlAttributes(html: string, f: (value: string) => string): string {
  return html.replace(/<[a-zA-Z][^<>]*>/g, (tag) =>
    tag.replace(/(\s(?:href|src)\s*=\s*)(?:"([^"]*)"|'([^']*)')/gi, (all: string, pre: string, dq?: string, sq?: string) => {
      const value = dq ?? sq ?? '';
      const next = f(value);
      if (next === value) return all;
      const q = dq !== undefined ? '"' : "'";
      return `${pre}${q}${next}${q}`;
    }),
  );
}

/**
 * Freezes a Jekyll build served at `base` (`/1.0/`, a minor release): every page gets `noindex` (an old version never
 * competes with the latest in search), and every link is rewritten by frozenUrl. Returns how many pages changed.
 */
export function freezeJekyll(dir: string, base: string): number {
  let changed = 0;
  const root = realResolve(dir);
  for (const file of htmlFiles(root)) {
    const before = fs.readFileSync(file, 'utf8');
    let html = rewriteUrlAttributes(before, (v) => frozenUrl(root, base, v));
    if (!/<meta\s+name=["']robots["']/i.test(html)) html = html.replace(/<head(\s[^>]*)?>/i, (m) => `${m}${NOINDEX}`);
    if (html !== before) {
      fs.writeFileSync(file, html);
      changed++;
    }
  }
  return changed;
}

/**
 * The Jekyll configuration layered over the ref's own `_config.yml` (`--config _config.yml,<this>`), never written into
 * it: no "Edit this page" link, which would open main's source, not the frozen version's.
 */
export const FROZEN_CONFIG = '# Written by site/versions (#3783) for a frozen build: no edit links into main.\ngh_edit_link: false\n';

/** The pages under `dir` that still offer a link to edit the source (just-the-docs' or any GitHub edit URL). */
export function pagesWithEditLinks(dir: string): string[] {
  const root = realResolve(dir);
  return htmlFiles(root)
    .filter((f) => /id=["']edit-this-page["']|github\.com\/[^"'\s]+\/edit\//.test(fs.readFileSync(f, 'utf8')))
    .map((f) => path.relative(root, f));
}

/** The release a tag names (`v1.0.0` -> `1.0.0`), for a frozen build's install snippets; null for any other ref. */
export function releaseOf(ref: string): string | null {
  return /^v([0-9]+\.[0-9]+\.[0-9]+)$/.exec(ref)?.[1] ?? null;
}

/**
 * The record of which versions built: one empty file per version in `dir` (out/built/), deleted before its build
 * starts and written only when it succeeds, so a failed or partial build is never merged nor listed in versions.json.
 */
export function clearBuilt(dir: string, version: string): void {
  fs.mkdirSync(dir, { recursive: true });
  safeRemove(path.join(dir, version), dir);
}

export function recordBuilt(dir: string, version: string): void {
  fs.mkdirSync(dir, { recursive: true });
  const err = safeWrite(realResolve(dir), version, '');
  if (err) throw new Error(err);
}

/** The versions recorded as built, in versions.yml's order; a file of a name the list does not have is ignored. */
export function builtVersions(v: Versions, dir: string): string[] {
  return v.versions
    .filter((x) => fs.lstatSync(path.join(dir, x.version), { throwIfNoEntry: false })?.isFile() === true)
    .map((x) => x.version);
}
