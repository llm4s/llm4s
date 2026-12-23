// The Scaladoc's types in the new site's search (#3784): a Pagefind index of one record per class, trait, object, enum
// and type alias, which every Starlight version merges into its own search (Pagefind's mergeIndex), so one search box
// finds a type's API page next to the guides, as the live site's does (#2291).
//
//   node search/scaladoc-index.ts --scaladoc <dir> [--out <dir>]
//
//   --scaladoc  the `sbt docs/doc` output, as the site serves it at /scaladoc/ (pages.yml: the Pages artifact's scaladoc/)
//   --out       where the index is written (default: <scaladoc>/pagefind, served at /scaladoc/pagefind/)
//
// The records are scripts/add-scaladoc-to-search.py's (`--records`), the entries the live site adds to its own index:
// the same types, described the same way. A version merges the index when it is built with DOCS_SCALADOC_SEARCH set to
// the index's path on the site (astro.config.mjs); pages.yml sets it, so the deployed versions search the Scaladoc.
// The Pagefind here is the one Starlight's search box runs (package.json pins it): an index is read only by its own
// release.
//
// Exit 0: written. 1: the Scaladoc has no types, or Pagefind failed. 2: a usage error.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const RECORDS_SCRIPT = path.join(SITE, '..', 'scripts', 'add-scaladoc-to-search.py');

export interface TypeRecord {
  title: string;
  content: string;
  relUrl: string;
}

/** The type records add-scaladoc-to-search.py reads from a Scaladoc folder. Throws with the script's message. */
export function readTypeRecords(scaladoc: string): TypeRecord[] {
  const r = spawnSync('python3', [RECORDS_SCRIPT, '--records', scaladoc], { encoding: 'utf8' });
  if (r.status !== 0) throw new Error((r.stderr || r.stdout || `exit ${r.status}`).trim());
  const records = JSON.parse(r.stdout) as TypeRecord[];
  if (!Array.isArray(records) || records.length === 0) throw new Error(`${scaladoc} lists no types`);
  return records;
}

/**
 * Writes the Pagefind index of the records into `out`. The text a reader searches is the type's name, then the line
 * the live site's index holds for it; the title shown is the name.
 */
export async function writeIndex(records: TypeRecord[], out: string): Promise<number> {
  const pagefind = await import('pagefind');
  const { index, errors } = await pagefind.createIndex({ forceLanguage: 'en' });
  if (!index) throw new Error(`pagefind: ${errors.join('; ')}`);
  try {
    for (const r of records) {
      const added = await index.addCustomRecord({ url: r.relUrl, content: `${r.title}. ${r.content}`, language: 'en', meta: { title: r.title } });
      if (added.errors.length) throw new Error(`pagefind: ${r.relUrl}: ${added.errors.join('; ')}`);
    }
    const written = await index.writeFiles({ outputPath: out });
    if (written.errors.length) throw new Error(`pagefind: ${written.errors.join('; ')}`);
  } finally {
    await pagefind.close();
  }
  return records.length;
}

function arg(name: string, fallback?: string): string {
  const i = process.argv.indexOf(`--${name}`);
  const v = i >= 0 ? process.argv[i + 1] : fallback;
  if (v === undefined) {
    process.stderr.write(`scaladoc-index: --${name} is required\n`);
    process.exit(2);
  }
  return v;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const scaladoc = path.resolve(arg('scaladoc'));
  const out = path.resolve(arg('out', path.join(scaladoc, 'pagefind')));
  if (!fs.existsSync(scaladoc)) {
    process.stderr.write(`scaladoc-index: no such folder: ${scaladoc}\n`);
    process.exit(2);
  }
  try {
    const n = await writeIndex(readTypeRecords(scaladoc), out);
    process.stdout.write(`scaladoc-index: ${n} Scaladoc types indexed into ${out}\n`);
  } catch (e) {
    process.stderr.write(`scaladoc-index: ${(e as Error).message}\n`);
    process.exit(1);
  }
}
