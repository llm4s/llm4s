// The versioned docs site (#3783), from site/versions.yml:
//
//   node versions/cli.ts list [--kind starlight|jekyll] [--latest yes]
//       one line per version: version, ref, base (tab-separated); --latest yes: only the latest one
//   node versions/cli.ts build --kind starlight [--ref <version>=<ref>]... [--strict <version>]...
//       site/build.sh <ref> <base> for each Starlight version, with DOCS_PREVIEW from the file. --ref builds a version
//       from another ref (CI builds `next` from the pull request's HEAD); --strict forces that version's strict page map.
//       Builds each version independently: one that fails does not stop the others. Each that builds is recorded in
//       out/built/ (deleted before its build starts); exits 1 naming the failures.
//   node versions/cli.ts build --kind jekyll --bundle-dir <dir>
//       each frozen version: the ref's docs/ extracted into .work/frozen-<version>, built there by `bundle exec jekyll
//       build` with <dir>/Gemfile's bundle (site/frozen in CI, whose gems setup-ruby installed) and baseurl <base>, then
//       frozen (noindex, no edit links, root-relative links kept in the version, Scaladoc and llms.txt links to the
//       live site's); recorded in out/built/ the same way
//   node versions/cli.ts json [--include <v,v> | --built yes]
//       writes out/site/versions.json (for a local preview of out/site)
//   node versions/cli.ts merge --into <dir> (--include <v,v> | --built yes)
//       copies out/site/<v> for each listed version (or each recorded as built) into <dir> and writes
//       <dir>/versions.json listing exactly those, so the menu offers only versions deployed. Each version's images,
//       fonts and PDFs go to the shared pool <dir>/_assets/, one file per content, and its references are rewritten to
//       it (versions/assets.ts). Refuses, writing nothing, when <dir> already has one of those paths or /_assets/, or
//       when a reference would point at a missing file
//   node versions/cli.ts root --into <dir>
//       after merge, at the cutover (#3785): writes what is served outside the versions (versions/root.ts): / and
//       every unversioned URL as a redirect into the latest version, 404.html, robots.txt, sitemap.xml and the feeds
//
// The output root is SITE_OUT (default site/out), as for build.sh. Exits 2 on a usage error or an invalid versions.yml.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { realResolve, safeRemove, safeWrite } from '../convert/src/safe-fs.ts';
import { builtVersions, clearBuilt, FROZEN_CONFIG, freezeJekyll, isSafeRef, pagesWithEditLinks, mergeInto, readVersions, recordBuilt, releaseOf, versionsJson } from './versions.ts';
import type { Kind, Versions } from './versions.ts';
import { writeRoot } from './root.ts';
import type { PathMap } from './root.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const FILE = process.env.SITE_VERSIONS ?? path.join(SITE, 'versions.yml');
const OUT = path.resolve(process.env.SITE_OUT ?? path.join(SITE, 'out'));
const BUILT = path.join(OUT, 'built');
const ROOT = spawnSync('git', ['-C', SITE, 'rev-parse', '--show-toplevel'], { encoding: 'utf8' }).stdout.trim();

function usage(msg: string): never {
  process.stderr.write(`versions: ${msg}\n`);
  process.exit(2);
}

function parseArgs(argv: string[]): Map<string, string[]> {
  const out = new Map<string, string[]>();
  for (let i = 0; i < argv.length; i += 2) {
    const k = argv[i];
    if (!k.startsWith('--') || i + 1 >= argv.length) usage(`bad argument ${k}`);
    out.set(k.slice(2), [...(out.get(k.slice(2)) ?? []), argv[i + 1]]);
  }
  return out;
}

function one(args: Map<string, string[]>, key: string): string | undefined {
  const v = args.get(key);
  if (v && v.length > 1) usage(`--${key} given more than once`);
  return v?.[0];
}

function list(s: string | undefined): string[] {
  return (s ?? '').split(',').map((x) => x.trim()).filter(Boolean);
}

/**
 * `origin/<ref>` when git has it (a branch: the remote's, not a stale local copy, and CI may have only the
 * remote-tracking ref), else `ref` (a tag).
 */
function resolveRef(ref: string): string {
  for (const r of [`origin/${ref}`, ref]) {
    if (spawnSync('git', ['-C', ROOT, 'rev-parse', '--verify', '-q', `${r}^{commit}`]).status === 0) return r;
  }
  throw new Error(`git knows neither origin/${ref} nor ${ref}: fetch it`);
}

function buildStarlight(v: Versions, overrides: Map<string, string>, strict: string[]): number {
  const failed: string[] = [];
  for (const x of v.versions.filter((y) => y.kind === 'starlight')) {
    clearBuilt(BUILT, x.version);
    let ref: string;
    try {
      ref = overrides.get(x.version) ?? resolveRef(x.ref);
    } catch (e) {
      process.stderr.write(`versions: ${(e as Error).message}\n`);
      failed.push(x.version);
      continue;
    }
    process.stdout.write(`\n== ${x.version}: site/build.sh ${ref} ${x.base} (preview: ${v.preview})\n`);
    const env: NodeJS.ProcessEnv = { ...process.env, DOCS_PREVIEW: v.preview ? 'yes' : 'no' };
    delete env.SITE_STRICT_MAP;
    if (strict.includes(x.version)) env.SITE_STRICT_MAP = 'yes';
    const r = spawnSync('bash', [path.join(SITE, 'build.sh'), ref, x.base], { env, stdio: 'inherit' });
    if (r.status === 0) recordBuilt(BUILT, x.version);
    else failed.push(x.version);
  }
  if (failed.length) {
    process.stderr.write(`versions: failed to build ${failed.join(', ')}\n`);
    return 1;
  }
  return 0;
}

function buildJekyll(v: Versions, bundleDir: string): number {
  const failed: string[] = [];
  const workRoot = path.join(SITE, '.work');
  const siteRoot = path.join(OUT, 'site');
  for (const x of v.versions.filter((y) => y.kind === 'jekyll')) {
    try {
      clearBuilt(BUILT, x.version);
      const ref = resolveRef(x.ref);
      process.stdout.write(`\n== ${x.version}: Jekyll at ${ref} into ${x.base} (frozen)\n`);
      const work = path.join(workRoot, `frozen-${x.version}`);
      const dest = path.join(siteRoot, x.version);
      fs.mkdirSync(workRoot, { recursive: true });
      fs.mkdirSync(siteRoot, { recursive: true });
      safeRemove(work, workRoot);
      safeRemove(dest, siteRoot);
      fs.mkdirSync(work);
      const extract = spawnSync('bash', ['-c', 'set -o pipefail; git -C "$1" archive "$2" docs | tar -x -C "$3"', '_', ROOT, ref, work], { stdio: 'inherit' });
      if (extract.status !== 0) throw new Error(`could not extract docs/ at ${ref}`);
      const release = releaseOf(x.ref);
      const project = path.join(work, 'docs', '_data', 'project.yml');
      if (release && fs.existsSync(project)) {
        // The install snippets of a release's docs name that release (pages.yml writes the same two lines for the live site).
        const text = fs.readFileSync(project, 'utf8').replace(/^(version|latest_release):.*$/gm, `$1: "${release}"`);
        const err = safeWrite(path.join(work, 'docs'), '_data/project.yml', text);
        if (err) throw new Error(err);
      }
      // Settings over the ref's _config.yml, beside docs/ so Jekyll does not publish it (FROZEN_CONFIG).
      const frozenConfig = path.join(work, 'frozen-config.yml');
      const cfgErr = safeWrite(work, 'frozen-config.yml', FROZEN_CONFIG);
      if (cfgErr) throw new Error(cfgErr);
      // Run in the ref's docs/, never in another site's folder: Jekyll takes _layouts from the working directory when it
      // has one, before the source's. The gems are <bundle-dir>'s (BUNDLE_GEMFILE), installed by the caller.
      const r = spawnSync(
        'bundle',
        ['exec', 'jekyll', 'build', '--source', '.', '--destination', dest, '--baseurl', x.base.replace(/\/$/, ''), '--config', `_config.yml,${frozenConfig}`],
        {
          cwd: path.join(work, 'docs'),
          env: { ...process.env, JEKYLL_ENV: 'production', BUNDLE_GEMFILE: path.join(bundleDir, 'Gemfile') },
          stdio: 'inherit',
        },
      );
      if (r.status !== 0) throw new Error(`jekyll build failed (exit ${r.status ?? r.error?.message})`);
      process.stdout.write(`froze ${freezeJekyll(dest, x.base)} pages of ${x.version}\n`);
      const editable = pagesWithEditLinks(dest);
      if (editable.length) throw new Error(`${editable.length} page(s) still link to edit the source, e.g. ${editable[0]}`);
      recordBuilt(BUILT, x.version);
    } catch (e) {
      process.stderr.write(`versions: ${x.version}: ${(e as Error).message}\n`);
      failed.push(x.version);
    }
  }
  if (failed.length) {
    process.stderr.write(`versions: failed to build ${failed.join(', ')}\n`);
    return 1;
  }
  return 0;
}

/** The versions --include names, or with `--built yes` those recorded in out/built/; undefined when neither is given. */
function selected(v: Versions, args: Map<string, string[]>): string[] | undefined {
  const built = one(args, 'built');
  if (built !== undefined && built !== 'yes') usage(`--built must be yes: ${built}`);
  if (built && args.has('include')) usage('give --include or --built yes, not both');
  if (built) return builtVersions(v, BUILT);
  return args.has('include') ? list(one(args, 'include')) : undefined;
}

const [command, ...rest] = process.argv.slice(2);
const args = parseArgs(rest);
let versions: Versions;
try {
  versions = readVersions(FILE);
} catch (e) {
  usage((e as Error).message);
}

switch (command) {
  case 'list': {
    const kind = one(args, 'kind');
    const latest = one(args, 'latest') === 'yes';
    for (const x of versions.versions.filter((y) => (!kind || y.kind === kind) && (!latest || y.latest))) process.stdout.write(`${x.version}\t${x.ref}\t${x.base}\n`);
    break;
  }
  case 'build': {
    const kind = one(args, 'kind') as Kind | undefined;
    if (kind === 'starlight') {
      const overrides = new Map<string, string>();
      for (const o of args.get('ref') ?? []) {
        const m = /^([^=]+)=(.+)$/.exec(o);
        if (!m || !versions.versions.some((x) => x.version === m[1] && x.kind === 'starlight')) usage(`--ref must be <starlight version>=<ref>: ${o}`);
        if (!isSafeRef(m[2])) usage(`--ref ${o}: not a plain tag or branch name`);
        overrides.set(m[1], m[2]);
      }
      const strict = args.get('strict') ?? [];
      for (const s of strict) if (!versions.versions.some((x) => x.version === s)) usage(`--strict ${s}: not in versions.yml`);
      process.exit(buildStarlight(versions, overrides, strict));
    } else if (kind === 'jekyll') {
      const bundleDir = one(args, 'bundle-dir');
      if (!bundleDir) usage('--bundle-dir <dir with the Gemfile> is required');
      process.exit(buildJekyll(versions, path.resolve(bundleDir)));
    }
    usage('build --kind starlight|jekyll');
  }
  case 'json': {
    const include = selected(versions, args);
    let content: string;
    try {
      content = versionsJson(versions, include);
    } catch (e) {
      usage((e as Error).message);
    }
    fs.mkdirSync(path.join(OUT, 'site'), { recursive: true });
    const err = safeWrite(realResolve(path.join(OUT, 'site')), 'versions.json', content);
    if (err) usage(err);
    process.stdout.write(content);
    break;
  }
  case 'merge': {
    const into = one(args, 'into');
    if (!into) usage('--into <the Pages site folder> is required');
    const include = selected(versions, args);
    if (!include) usage('--include <v,v> or --built yes is required');
    const mb = (n: number): string => `${(n / 1e6).toFixed(1)} MB`;
    const problems = mergeInto(versions, path.join(OUT, 'site'), path.resolve(into), include, (r) => {
      process.stdout.write(
        `pooled ${r.pooledFiles} asset files (${mb(r.pooledBytes)}) into /_assets/ as ${r.poolFiles} (${mb(r.poolBytes)}); ` +
          `dropped ${r.droppedFiles} unreferenced frozen image_assets files (${mb(r.droppedBytes)}); rewrote ${r.rewrittenFiles} files; kept ${r.pinnedFiles} files (${mb(r.pinnedBytes)}) at their URL for Pagefind, scripts, data and text\n`,
      );
      if (r.unreferencedKept.length) {
        process.stdout.write(`kept in place, no reference resolves to them: ${r.unreferencedKept.length} files, e.g. ${r.unreferencedKept.slice(0, 3).join(', ')}\n`);
      }
    });
    if (problems.length) {
      process.stderr.write(`versions: nothing merged: ${problems.length} problem(s):\n  ${problems.join('\n  ')}\n`);
      process.exit(1);
    }
    process.stdout.write(`merged ${include.join(', ')}, /_assets/ and versions.json into ${into}\n`);
    break;
  }
  case 'root': {
    const into = one(args, 'into');
    if (!into) usage('--into <the Pages site folder, after merge> is required');
    const latest = versions.versions.find((x) => x.latest && x.kind === 'starlight');
    if (!latest) usage('the latest version must be a Starlight one');
    // The latest version's path map first: `next` only adds the pages the latest release does not have.
    const order = [latest, ...versions.versions.filter((x) => x.kind === 'starlight' && x !== latest)];
    const maps = order
      .map((x) => path.join(OUT, 'reports', x.version, 'path-map.json'))
      .filter((f, i) => i === 0 || fs.existsSync(f))
      .map((f) => JSON.parse(fs.readFileSync(f, 'utf8')) as PathMap);
    const problems = writeRoot(versions, path.resolve(into), maps, path.join(SITE, '.work', latest.version, 'docs'));
    if (problems.length) {
      process.stderr.write(`versions: the root is incomplete: ${problems.length} problem(s):\n  ${problems.join('\n  ')}\n`);
      process.exit(1);
    }
    process.stdout.write(`wrote the root of ${into}: / and the unversioned URLs redirect to ${latest.base}\n`);
    break;
  }
  default:
    usage('command must be list, build, json, merge or root');
}
