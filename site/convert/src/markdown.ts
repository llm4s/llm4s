import { fromMarkdown } from 'mdast-util-from-markdown';
import type { Nodes } from 'mdast';

// Line-level helpers shared by the transformations: which lines are inside fenced code, and the text of a line with
// its inline code masked, so no transformation touches code.

/** One flag per line: true when the line belongs to a fenced code block, its fences included. */
export function fencedLines(lines: string[]): boolean[] {
  const out = new Array<boolean>(lines.length).fill(false);
  let fence: { char: string; len: number } | null = null;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (fence) {
      out[i] = true;
      const close = /^(?:\s*>)*\s*(`{3,}|~{3,})\s*$/.exec(line);
      if (close && close[1][0] === fence.char && close[1].length >= fence.len) fence = null;
      continue;
    }
    // A fence may be indented (inside a list item or a blockquote's `> `).
    const open = /^(?:\s*>)*\s*(`{3,}|~{3,})(.*)$/.exec(line);
    if (open && !(open[1][0] === '`' && open[2].includes('`'))) {
      fence = { char: open[1][0], len: open[1].length };
      out[i] = true;
    }
  }
  return out;
}

/**
 * One flag per line: true when the line belongs to a code block as CommonMark reads it, indented code blocks included.
 * The site renders with a CommonMark parser, so it decides: four spaces after a paragraph line are a continuation,
 * and inside a list item they are the item's own indentation, not code. Parsed, not matched with a pattern.
 */
export function codeBlockLines(text: string): boolean[] {
  const lines = text.split('\n');
  const out = new Array<boolean>(lines.length).fill(false);
  const visit = (node: Nodes): void => {
    if (node.type === 'code' && node.position) {
      for (let l = node.position.start.line; l <= node.position.end.line; l++) out[l - 1] = true;
    }
    if ('children' in node) for (const child of node.children) visit(child);
  };
  visit(fromMarkdown(text));
  return out;
}

/** Applies `fn` to the parts of `text` outside code blocks (fenced or indented), inline code spans and HTML comments. */
export function mapOutsideCode(text: string, fn: (prose: string) => string): string {
  const lines = text.split('\n');
  const fencedOnly = fencedLines(lines);
  const parsed = codeBlockLines(text);
  const fenced = fencedOnly.map((f, i) => f || parsed[i]);
  const out: string[] = [];
  let prose: string[] = [];
  const flush = () => {
    if (prose.length) out.push(mapOutsideInlineCode(prose.join('\n'), fn));
    prose = [];
  };
  for (let i = 0; i < lines.length; i++) {
    if (fenced[i]) {
      flush();
      out.push(lines[i]);
    } else prose.push(lines[i]);
  }
  flush();
  return out.join('\n');
}

// A code span opens with a whole backtick run and closes with a run of the same length, within its paragraph; a run
// with no partner is literal text (CommonMark), so matching never starts inside a run.
const INLINE_CODE_OR_COMMENT = /(?<!`)(`+)(?!`)(?:(?!\n[ \t]*\n)[\s\S])*?(?<!`)\1(?!`)|<!--[\s\S]*?-->/g;

function mapOutsideInlineCode(text: string, fn: (prose: string) => string): string {
  let out = '';
  let last = 0;
  for (const m of text.matchAll(INLINE_CODE_OR_COMMENT)) {
    out += fn(text.slice(last, m.index)) + m[0];
    last = m.index + m[0].length;
  }
  return out + fn(text.slice(last));
}

/** The plain text of a line of inline Markdown, as a heading's title: no code ticks, emphasis, links or HTML tags. */
export function inlineText(md: string): string {
  return md
    .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/<[^>]+>/g, '')
    .replace(/`+([^`]*?)`+/g, '$1')
    .replace(/(\*\*|__)(.+?)\1/g, '$2')
    .replace(/(^|[^\w*])[*_]([^*_\n]+)[*_](?=$|[^\w*])/g, '$1$2')
    .replace(/\\([\\`*_{}[\]()#+\-.!|])/g, '$1')
    .replace(/\s+/g, ' ')
    .trim();
}
