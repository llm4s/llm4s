// node convert/src/cli.ts --src <docs dir> --base /next/ [--ref <name>] [--out DIR] [--public DIR] [--data DIR]
//                          [--manifest FILE] [--report-dir DIR] [--edit-links yes|no] [--root DIR] [--release X.Y.Z]
//
// --out, --public and --data must be strictly inside --root (default site/), and none of them, nor --src, may equal or
// contain another: the converter deletes --out and empties --public.
//
// Converts docs/ (as extracted from a git ref) into the site's content collection, and writes conversion-report.json
// and conversion-report.md: every page, converted, skipped by the manifest or failed, with its problems. Also writes
// path-map.json: each page's source (docs/...), its live Jekyll URL, its URL in this version and its redirect_from
// URLs. Exits 1 when a page failed or the site has an error, 2 on a usage error.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { convertSite, isSafeBase } from './convert.ts';
import type { ConvertResult } from './convert.ts';
import { readManifest } from './manifest.ts';
import { checkPaths } from './safe-fs.ts';
import { renderReport, totals } from './report.ts';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');

function usage(msg: string): never {
  process.stderr.write(`convert: ${msg}\n`);
  process.exit(2);
}

function parseArgs(argv: string[]): Record<string, string> {
  const out: Record<string, string> = {};
  for (let i = 0; i < argv.length; i += 2) {
    const k = argv[i];
    if (!k.startsWith('--') || i + 1 >= argv.length) usage(`bad argument ${k}`);
    out[k.slice(2)] = argv[i + 1];
  }
  return out;
}

const args = parseArgs(process.argv.slice(2));
if (!args.src) usage('--src <docs dir> is required');
const base = args.base ?? '/next/';
const editLinks = args['edit-links'] ?? 'no';
if (editLinks !== 'yes' && editLinks !== 'no') usage(`--edit-links must be yes or no: ${editLinks}`);
const release = args.release;
if (release !== undefined && !/^\d+\.\d+\.\d+$/.test(release)) usage(`--release must be X.Y.Z: ${release}`);
if (!isSafeBase(base)) usage(`--base must be /<segment>/.../, segments of [A-Za-z0-9._-] that are not only dots: '${base}'`);
const root = path.resolve(args.root ?? SITE);
const src = path.resolve(args.src);
const out = path.resolve(args.out ?? path.join(SITE, 'src', 'content', 'docs'));
const publicDir = path.resolve(args.public ?? path.join(SITE, 'public'));
const dataDir = path.resolve(args.data ?? path.join(SITE, 'src', 'generated'));
// Before any filesystem work: the converter deletes --out and empties --public.
const unsafe = checkPaths(root, src, { out, public: publicDir, data: dataDir });
if (unsafe.length) usage(`unsafe folders, nothing done:\n  ${unsafe.join('\n  ')}`);
const started = performance.now();
const result: ConvertResult = convertSite({
  root,
  src,
  out,
  publicDir,
  dataDir,
  base,
  manifest: readManifest(path.resolve(args.manifest ?? path.join(SITE, 'convert', 'manifest.yml'))),
  editLinks: editLinks === 'yes',
  release,
});
const seconds = (performance.now() - started) / 1000;
const reportDir = path.resolve(args['report-dir'] ?? path.join(SITE, 'out'));
fs.mkdirSync(reportDir, { recursive: true });
const meta = { ref: args.ref ?? '', base, seconds: Math.round(seconds * 100) / 100 };
const { pathMap, ...report } = result;
fs.writeFileSync(path.join(reportDir, 'conversion-report.json'), JSON.stringify({ ...meta, ...report }, null, 2) + '\n');
// Every page's source and URLs (#3784): what the cutover's move script (#3785) reads to move files and write redirects.
fs.writeFileSync(path.join(reportDir, 'path-map.json'), JSON.stringify({ ref: meta.ref, base, pages: pathMap }, null, 2) + '\n');
fs.writeFileSync(path.join(reportDir, 'conversion-report.md'), renderReport(result, meta));
const t = totals(result);
process.stdout.write(
  `convert ${meta.ref || args.src} -> ${base}: ${t.total} pages, ${t.converted} converted, ${t.skipped} skipped, ` +
    `${t.failed} failed; ${t.warnings} warnings; ${result.assets.length} files copied; ${meta.seconds}s\n`,
);
for (const p of result.pages.filter((x) => x.status === 'failed')) {
  for (const e of p.errors) process.stdout.write(`  FAILED ${p.source}: ${e}\n`);
}
for (const e of result.siteErrors) process.stdout.write(`  ERROR ${e}\n`);
process.stdout.write(`report: ${path.join(reportDir, 'conversion-report.md')}\n`);
process.exit(t.failed > 0 || result.siteErrors.length > 0 ? 1 : 0);
