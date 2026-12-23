// Heading ids as kramdown (the GFM parser the Jekyll site uses) makes them, so every `#anchor` that worked on the
// Jekyll site works on the new one, and an explicit `{#id}` at the end of a heading sets the id.
//
// kramdown-parser-gfm 1.1 (generate_gfm_header_id): the heading's text, lower-cased, with every character that is not
// a word character (\p{Word}: letters, marks, decimal digits, connector punctuation), `-`, a space or a tab removed,
// then spaces and tabs turned into `-` one for one (so `a - b` gives `a---b`), and `-1`, `-2` ... added to a repeat.
// github-slugger, which Starlight uses, agrees on most headings but not all, so the site sets the ids itself.
//
// It runs on the mdast, before Starlight's hast plugins: Astro's heading-id plugin keeps an id that is already set,
// and so the table of contents and the heading links use these ids.
//
// The plugin is a plain Sätteri plugin object (what satteri's defineMdastPlugin returns), so it needs no import of
// satteri, which Astro and Starlight each pin at their own version.

interface TextNode {
  type: 'text';
  value: string;
}
interface HeadingNode {
  type: 'heading';
  children: Array<TextNode | { type: string }>;
  data?: Record<string, unknown>;
}
interface VisitorContext {
  setProperty(node: unknown, key: string, value: unknown): void;
  textContent(node: unknown, options?: { includeHtml?: boolean; includeImageAlt?: boolean }): string;
}
export interface HeadingIdsPlugin {
  name: string;
  heading(node: HeadingNode, ctx: VisitorContext): void;
}

const NON_WORD = /[^\p{L}\p{M}\p{Nd}\p{Pc}\- \t]/gu;
/** A trailing `{#id}` (or kramdown's `{: #id}`) on a heading's last line. */
export const EXPLICIT_ID = /[ \t]*\{:?[ \t]*#([A-Za-z][\w:.–—-]*)[ \t]*\}[ \t]*$/;

/** kramdown's id for a heading's text, before the repeat counter. */
export function kramdownSlug(text: string): string {
  return text.toLowerCase().replace(NON_WORD, '').replace(/[ \t]/g, '-');
}

/** A per-page id generator: the first `foo` is `foo`, the next `foo-1`, as kramdown counts. */
export function kramdownIds(): (text: string) => string {
  const seen = new Map<string, number>();
  return (text: string) => {
    const slug = kramdownSlug(text);
    const n = (seen.get(slug) ?? -1) + 1;
    seen.set(slug, n);
    return n > 0 ? `${slug}-${n}` : slug;
  };
}

/** The Sätteri mdast plugin. A factory, so each page gets its own repeat counter. */
export function headingIds(): () => HeadingIdsPlugin {
  return () => {
    const next = kramdownIds();
    return {
      name: 'llm4s-kramdown-heading-ids',
      heading(node, ctx) {
        const hProperties = (node.data?.hProperties as Record<string, unknown> | undefined) ?? {};
        if (typeof hProperties.id === 'string') return;
        const last = node.children[node.children.length - 1];
        const lastText = last && last.type === 'text' ? (last as TextNode) : null;
        const explicit = lastText ? EXPLICIT_ID.exec(lastText.value) : null;
        let id: string;
        if (lastText && explicit) {
          // Smart punctuation has already made `--` an en dash and `---` an em dash, inside the braces too.
          id = explicit[1].replace(/—/g, '---').replace(/–/g, '--');
          ctx.setProperty(lastText, 'value', lastText.value.slice(0, explicit.index));
        } else {
          id = next(ctx.textContent(node, { includeHtml: false }));
        }
        ctx.setProperty(node, 'data', { ...(node.data ?? {}), hProperties: { ...hProperties, id } });
      },
    };
  };
}
