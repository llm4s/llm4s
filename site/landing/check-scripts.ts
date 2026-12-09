// node landing/check-scripts.ts <built version dir> [scripts json]
//
// Every <script> of the hand-built pages (the events countdown and lists on the home and events pages) must reach the
// built HTML exactly as the page's Liquid renders it. A Markdown step that touched one (a blank line inside a script
// ending an HTML block, so the rest is read as Markdown) breaks the script silently; this fails the build instead.
// landing/render.ts writes the scripts it expects to src/generated/landing-scripts.json. Exits 1 on a difference.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export function missingScripts(expected: Record<string, string[]>, readPage: (slug: string) => string | null): string[] {
  const problems: string[] = [];
  for (const [slug, scripts] of Object.entries(expected)) {
    if (!scripts.length) continue;
    const html = readPage(slug);
    if (html === null) {
      problems.push(`/${slug}: no built page`);
      continue;
    }
    scripts.forEach((s, i) => {
      if (!html.includes(s)) problems.push(`/${slug}: script ${i + 1} of ${scripts.length} (${s.length} bytes) is not in the built page as written`);
    });
  }
  return problems;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const dest = process.argv[2];
  const file = process.argv[3] ?? fileURLToPath(new URL('../src/generated/landing-scripts.json', import.meta.url));
  const expected = JSON.parse(fs.readFileSync(file, 'utf8')) as Record<string, string[]>;
  const problems = missingScripts(expected, (slug) => {
    const f = path.join(dest, slug, 'index.html');
    return fs.existsSync(f) ? fs.readFileSync(f, 'utf8') : null;
  });
  const total = Object.values(expected).reduce((n, s) => n + s.length, 0);
  for (const p of problems) process.stderr.write(`  SCRIPT ${p}\n`);
  process.stdout.write(`landing scripts: ${total - problems.length} of ${total} intact\n`);
  process.exit(problems.length ? 1 : 0);
}
