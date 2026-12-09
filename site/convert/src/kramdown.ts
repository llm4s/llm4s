// kramdown and just-the-docs constructs, rewritten for Starlight's Markdown:
//
//   - A block attribute line (`{: ... }`) right after a block applies to that block; one that stands alone, or
//     starts a block, applies to the next block (kramdown's rule: after and before, the preceding one wins).
//   - `.note`, `.tip`, `.warning`, `.important`, `.new` (and their `-title` forms, whose blockquote's first line is
//     the title) become Starlight asides.
//   - The table of contents (`1. TOC` + `{:toc}`, with or without its `Table of contents` heading) is removed:
//     Starlight draws its own. `.no_toc`, `.text-delta` and the heading sizes (`.fs-9`) are dropped.
//   - The lead paragraph (`.fs-6 .fw-300`) becomes `<div class="lead">`, one style for every page.
//   - `.label` (with `.label-<colour>`) becomes `<span class="badge badge-<variant>">`.
//   - A heading's `{: #id }` becomes a trailing `{#id}`, which the site's heading-id plugin reads.
//   - An inline attribute list after a link (`[Go](x){: .btn .btn-primary }`) makes the link an `<a class="btn ...">`.
import { fencedLines, mapOutsideCode } from './markdown.ts';

export interface KramdownResult {
  output: string;
  warnings: string[];
  errors: string[];
}

const IAL_LINE = /^ {0,3}\{:(?!:)\s*([^}]*)\}\s*$/;
const ATX = /^ {0,3}(#{1,6})(?:[ \t]+(.*?))?[ \t]*$/;

/** just-the-docs callout classes to Starlight aside variants (note, tip, caution, danger). */
export const ASIDES: Record<string, string> = {
  note: 'note',
  tip: 'tip',
  new: 'tip',
  important: 'caution',
  warning: 'caution',
  danger: 'danger',
};

/** just-the-docs label colours to the site's badge variants. */
export const BADGES: Record<string, string> = {
  blue: 'default',
  green: 'success',
  purple: 'note',
  yellow: 'caution',
  red: 'danger',
};

/** Classes that only set just-the-docs typography or TOC membership: dropped without a word. */
const DROPPED = new Set(['no_toc', 'text-delta', 'fs-1', 'fs-2', 'fs-3', 'fs-4', 'fs-5', 'fs-7', 'fs-8', 'fs-9', 'fs-10', 'fw-500', 'fw-700', 'mr-2', 'mb-4']);

interface Attrs {
  classes: string[];
  id?: string;
  /** `{:toc}`: the list it follows is the table of contents. */
  toc: boolean;
  other: string[];
}

export function parseAttrs(src: string): Attrs {
  const attrs: Attrs = { classes: [], toc: false, other: [] };
  for (const token of src.trim().split(/\s+/).filter(Boolean)) {
    if (token === 'toc') attrs.toc = true;
    else if (token.startsWith('.')) attrs.classes.push(token.slice(1));
    else if (token.startsWith('#')) attrs.id = token.slice(1);
    else attrs.other.push(token);
  }
  return attrs;
}

function merge(a: Attrs, b: Attrs): Attrs {
  return { classes: [...a.classes, ...b.classes], id: b.id ?? a.id, toc: a.toc || b.toc, other: [...a.other, ...b.other] };
}

type Segment = { kind: 'blank'; lines: string[] } | { kind: 'block'; lines: string[]; attrs: Attrs | null; fenced: boolean };

/** Splits a page into blank-line runs and blocks, keeping each fenced code block whole, and attaches attribute lines. */
function segments(text: string): Segment[] {
  const lines = text.split('\n');
  const fenced = fencedLines(lines);
  const out: Segment[] = [];
  let pending: Attrs | null = null;
  // The block being read; a holder, so the closures below can replace it.
  const st: { current: { lines: string[]; attrs: Attrs | null; fenced: boolean } | null } = { current: null };
  const close = () => {
    if (st.current) out.push({ kind: 'block', ...st.current });
    st.current = null;
  };
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!fenced[i] && line.trim() === '') {
      close();
      const last = out[out.length - 1];
      if (last && last.kind === 'blank') last.lines.push(line);
      else out.push({ kind: 'blank', lines: [line] });
      continue;
    }
    const ial = fenced[i] ? null : IAL_LINE.exec(line);
    const current = st.current;
    if (ial) {
      const attrs = parseAttrs(ial[1]);
      if (current) {
        // After a block, with no blank line: it applies to that block.
        current.attrs = current.attrs ? merge(current.attrs, attrs) : attrs;
        close();
      } else pending = pending ? merge(pending, attrs) : attrs;
      continue;
    }
    const heading = !fenced[i] && ATX.test(line);
    if (!current || heading || (ATX.test(current.lines[0]) && !current.fenced)) {
      // A heading is a block of its own, and so is whatever follows one.
      close();
      st.current = { lines: [line], attrs: pending, fenced: fenced[i] };
      pending = null;
    } else {
      current.lines.push(line);
      if (fenced[i]) current.fenced = true;
    }
  }
  close();
  if (pending) out.push({ kind: 'block', lines: [], attrs: pending, fenced: false });
  return out;
}

function stripQuote(lines: string[]): string[] {
  return lines.map((l) => l.replace(/^ {0,3}> ?/, ''));
}

function escapeHtml(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

/** Rewrites one page's kramdown constructs. */
export function convertKramdown(text: string): KramdownResult {
  const warnings: string[] = [];
  const errors: string[] = [];
  const segs = segments(text);
  const out: string[][] = [];
  for (let s = 0; s < segs.length; s++) {
    const seg = segs[s];
    if (seg.kind === 'blank') {
      out.push(seg.lines);
      continue;
    }
    let lines = [...seg.lines];
    const attrs = seg.attrs;
    if (!attrs) {
      out.push(lines);
      continue;
    }
    if (lines.length === 0) {
      warnings.push(`attribute list {: ${[...attrs.classes.map((c) => '.' + c)].join(' ')} } at the end of the page applies to nothing`);
      continue;
    }
    const heading = ATX.exec(lines[0]);
    if (attrs.toc) {
      // The TOC list, and its `Table of contents` heading just before it.
      removeTocHeading(out);
      continue;
    }
    const used = new Set<string>();
    if (heading && attrs.id) {
      lines[0] = `${lines[0].replace(/\s*\{#[^}]*\}\s*$/, '')} {#${attrs.id}}`;
    } else if (attrs.id) {
      lines = [`<a id="${escapeHtml(attrs.id)}"></a>`, '', ...lines];
    }
    const aside = attrs.classes.find((c) => ASIDES[c.replace(/-title$/, '')] !== undefined);
    const lead = attrs.classes.includes('fs-6') || attrs.classes.includes('fw-300');
    const label = attrs.classes.includes('label');
    if (aside && !heading) {
      used.add(aside);
      lines = toAside(aside, lines);
    } else if (lead && !heading) {
      used.add('fs-6').add('fw-300');
      lines = ['<div class="lead">', '', ...lines, '', '</div>'];
    } else if (label && !heading) {
      used.add('label');
      const colour = attrs.classes.find((c) => c.startsWith('label-'));
      if (colour) used.add(colour);
      const variant = colour ? (BADGES[colour.slice(6)] ?? 'default') : 'default';
      lines = [`<span class="badge badge-${variant}">${lines.join(' ').trim()}</span>`];
    }
    for (const c of attrs.classes) {
      if (used.has(c) || DROPPED.has(c)) continue;
      if (heading && (c === 'fs-6' || c === 'fw-300')) continue;
      warnings.push(`class .${c} dropped`);
    }
    for (const o of attrs.other) warnings.push(`attribute ${o} dropped`);
    out.push(lines);
  }
  let output = out.map((l) => l.join('\n')).join('\n');
  output = inlineAttributes(output, warnings);
  return { output, warnings, errors };
}

/** Drops the `Table of contents` heading (or any `.text-delta` heading) right before a removed TOC. */
function removeTocHeading(out: string[][]): void {
  let i = out.length - 1;
  while (i >= 0 && out[i].every((l) => l.trim() === '')) i--;
  if (i >= 0 && out[i].length === 1 && /^ {0,3}#{1,6}\s+table of contents\s*$/i.test(out[i][0])) {
    out.splice(i, out.length - i);
  }
}

function toAside(cls: string, lines: string[]): string[] {
  const variant = ASIDES[cls.replace(/-title$/, '')];
  const quoted = lines.every((l) => /^ {0,3}>/.test(l) || l.trim() === '');
  let body = quoted ? stripQuote(lines) : lines;
  let title = '';
  if (cls.endsWith('-title')) {
    title = body[0].trim();
    body = body.slice(1);
    while (body.length && body[0].trim() === '') body.shift();
  }
  while (body.length && body[body.length - 1].trim() === '') body.pop();
  const head = title ? `:::${variant}[${title.replace(/([[\]])/g, '\\$1')}]` : `:::${variant}`;
  return [head, ...body, ':::'];
}

const INLINE_LINK_IAL = /(!?)\[([^\]]*)\]\(([^)\s]+)(?:\s+"([^"]*)")?\)\{:\s*([^}]*)\}/g;
const INLINE_IAL = /\{:(?!:)\s*[^}]*\}/g;

/** Inline attribute lists: on a link, the link becomes HTML with the classes; anywhere else, dropped and reported. */
function inlineAttributes(text: string, warnings: string[]): string {
  return mapOutsideCode(text, (prose) =>
    prose
      .replace(INLINE_LINK_IAL, (_m, bang: string, label: string, href: string, title: string | undefined, ial: string) => {
        const attrs = parseAttrs(ial);
        if (bang) {
          warnings.push(`attributes on an image dropped: {: ${ial.trim()} }`);
          return `![${label}](${href}${title ? ` "${title}"` : ''})`;
        }
        const classes = attrs.classes.filter((c) => !DROPPED.has(c));
        const t = title ? ` title="${escapeHtml(title)}"` : '';
        const idAttr = attrs.id ? ` id="${escapeHtml(attrs.id)}"` : '';
        return `<a class="${classes.join(' ')}" href="${escapeHtml(href)}"${t}${idAttr}>${label}</a>`;
      })
      .replace(INLINE_IAL, (m) => {
        warnings.push(`inline attribute list dropped: ${m}`);
        return '';
      }),
  );
}
