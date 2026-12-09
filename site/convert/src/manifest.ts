// The pages the converter does not convert: landing and community pages built from HTML includes and the landing
// layout's styles. The scaffold (#3782) builds each as components; until then the converter writes a placeholder at
// the page's URL, so links to it still resolve, and reports it as skipped.
import fs from 'node:fs';
import { parse as parseYaml } from 'yaml';

export interface ManifestEntry {
  page: string;
  reason: string;
}

export function readManifest(file: string): ManifestEntry[] {
  const doc = parseYaml(fs.readFileSync(file, 'utf8')) as { skip?: unknown } | null;
  const skip = doc?.skip;
  if (!Array.isArray(skip)) throw new Error(`${file}: needs a \`skip:\` list`);
  return skip.map((e, i) => {
    const entry = e as Partial<ManifestEntry>;
    if (typeof entry.page !== 'string' || typeof entry.reason !== 'string') {
      throw new Error(`${file}: entry ${i + 1} needs \`page\` and \`reason\``);
    }
    return { page: entry.page, reason: entry.reason };
  });
}
