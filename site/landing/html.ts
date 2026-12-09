// A landing page's body is HTML, written for kramdown, which reads an HTML block to its closing tag. CommonMark ends
// an HTML block at the first blank line, and reads a line indented four spaces after one as code. So the HTML is
// written again with no blank lines and no indentation, except inside a fenced code block and inside <pre>, <script>,
// <style> and <textarea>, which each start a block of their own (a blank line before them) that CommonMark leaves
// untouched to the closing tag. kramdown's `markdown="1"` (Markdown inside an HTML element) becomes the CommonMark form: the element's
// lines, a blank line, the Markdown, a blank line, the closing tag.

const RAW_OPEN = /^\s*<(pre|script|style|textarea)\b/i;
const FENCE = /^\s*(`{3,}|~{3,})/;

export function htmlSafeForMarkdown(body: string): string {
  const lines = body.split('\n');
  const out: string[] = [];
  let raw: string | null = null;
  let fence: string | null = null;
  // The open markdown="1" elements: their tag name and the nesting depth of that tag at which each closes.
  let md: { tag: string; depth: number } | null = null;
  let mdIndent = -1;
  for (const line of lines) {
    if (raw) {
      out.push(line);
      if (new RegExp(`</${raw}>`, 'i').test(line)) raw = null;
      continue;
    }
    if (md) {
      if (mdIndent < 0 && line.trim() !== '') mdIndent = leading(line);
      const f = FENCE.exec(line);
      if (fence) {
        out.push(line.slice(Math.min(Math.max(mdIndent, 0), leading(line))));
        if (f && f[1][0] === fence[0] && f[1].length >= fence.length && line.trim() === f[1]) fence = null;
        continue;
      }
      if (f) fence = f[1];
      md.depth += count(line, new RegExp(`<${md.tag}\\b`, 'gi')) - count(line, new RegExp(`</${md.tag}>`, 'gi'));
      if (md.depth <= 0) {
        out.push('', line.trim());
        md = null;
        continue;
      }
      out.push(line.slice(Math.min(Math.max(mdIndent, 0), leading(line))));
      continue;
    }
    if (line.trim() === '') continue;
    const r = RAW_OPEN.exec(line);
    if (r) {
      // A blank line first: CommonMark starts a raw HTML block (type 1) here, which runs to the closing tag, blank
      // lines included. Without it the tag would continue the HTML block before it, which a blank line inside the
      // script ends, and Markdown would read the rest of the script.
      out.push('', line.trimStart());
      if (!new RegExp(`</${r[1]}>`, 'i').test(line)) raw = r[1];
      continue;
    }
    const m = /^\s*<([a-z][a-z0-9-]*)\b[^>]*\smarkdown=["']1["'][^>]*>\s*$/i.exec(line);
    if (m) {
      out.push(line.trim().replace(/\smarkdown=["']1["']/i, ''), '');
      md = { tag: m[1], depth: 1 };
      mdIndent = -1;
      continue;
    }
    out.push(line.trim());
  }
  return out.join('\n');
}

function leading(line: string): number {
  return line.length - line.trimStart().length;
}

function count(line: string, re: RegExp): number {
  return (line.match(re) ?? []).length;
}
