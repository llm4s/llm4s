// The conversion report: totals, then every page with its status and problems, as Markdown (for a CI job summary).
import type { ConvertResult } from './convert.ts';

export function totals(r: ConvertResult): { total: number; converted: number; skipped: number; failed: number; warnings: number } {
  const count = (s: string) => r.pages.filter((p) => p.status === s).length;
  return {
    total: r.pages.length,
    converted: count('converted'),
    skipped: count('skipped'),
    failed: count('failed'),
    warnings: r.pages.reduce((n, p) => n + p.warnings.length, 0) + r.siteWarnings.length,
  };
}

function cell(s: string): string {
  return s.replace(/\|/g, '\\|').replace(/\n/g, ' ');
}

export function renderReport(r: ConvertResult, meta: { ref: string; base: string; seconds: number }): string {
  const t = totals(r);
  const lines = [
    `# Docs conversion: ${meta.ref || '(working tree)'} into ${meta.base}`,
    '',
    `| Pages | Converted | Skipped (manifest) | Failed | Warnings | Seconds |`,
    `|---|---|---|---|---|---|`,
    `| ${t.total} | ${t.converted} | ${t.skipped} | ${t.failed} | ${t.warnings} | ${meta.seconds} |`,
    '',
  ];
  if (r.siteErrors.length || r.siteWarnings.length) {
    lines.push('## Site', '');
    for (const e of r.siteErrors) lines.push(`- **error** ${e}`);
    for (const w of r.siteWarnings) lines.push(`- warning: ${w}`);
    lines.push('');
  }
  lines.push('## Pages', '', '| Source | Status | URL | Problems |', '|---|---|---|---|');
  const rank = { failed: 0, skipped: 1, converted: 2 } as const;
  const pages = [...r.pages].sort((a, b) => rank[a.status] - rank[b.status] || a.source.localeCompare(b.source));
  for (const p of pages) {
    const problems = [...p.errors.map((e) => `error: ${e}`), ...p.warnings.map((w) => `warning: ${w}`)];
    if (p.reason) problems.unshift(`skipped: ${p.reason}`);
    lines.push(`| ${cell(p.source)} | ${p.status} | ${cell(p.url)} | ${cell(problems.join('; '))} |`);
  }
  return lines.join('\n') + '\n';
}
