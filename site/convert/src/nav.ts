// just-the-docs navigation (nav_order, parent, grand_parent, has_children, nav_exclude) as data the new site reads:
// one record per page in nav.json, and a Starlight sidebar built from it that keeps the Jekyll site's tree. The
// scaffold (#3782) replaces the sidebar with its tabs; the records stay its input.

export interface NavPage {
  /** The page's Starlight slug ('' for the root page). */
  slug: string;
  /** The source file under docs/. */
  source: string;
  /** The page heading (Starlight's `title`). */
  title: string;
  /** The navigation label: just-the-docs' `title`. */
  label: string;
  order: number | null;
  parent: string | null;
  grandParent: string | null;
  hasChildren: boolean;
  /** nav_exclude, a news post, or a page with no title. */
  hidden: boolean;
  /** Skipped by the manifest: a placeholder for now. */
  skipped: boolean;
  post: { date: string; tags: string[] } | null;
}

export type SidebarItem =
  | { label: string; slug: string }
  | { label: string; link: string }
  | { label: string; collapsed: boolean; items: SidebarItem[] };

/** A link to a page: Starlight names the root page by `link`, every other one by `slug`. */
function pageItem(p: NavPage): SidebarItem {
  return p.slug === '' ? { label: p.label, link: '/' } : { label: p.label, slug: p.slug };
}

function byNavOrder(a: NavPage, b: NavPage): number {
  if (a.order !== null && b.order !== null && a.order !== b.order) return a.order - b.order;
  if (a.order !== null && b.order === null) return -1;
  if (a.order === null && b.order !== null) return 1;
  return a.label.localeCompare(b.label);
}

/** The parent page of `p`, found as just-the-docs finds it: by title, under `grand_parent` when one is given. */
export function findParent(pages: NavPage[], p: NavPage): NavPage | undefined {
  if (!p.parent) return undefined;
  const candidates = pages.filter((q) => q !== p && q.label === p.parent);
  if (p.grandParent) return candidates.find((q) => q.parent === p.grandParent);
  return candidates.find((q) => !q.parent) ?? candidates[0];
}

/** The sidebar: top-level pages in nav_order, a page with children as a collapsed group that opens with the page. */
export function buildSidebar(pages: NavPage[]): { sidebar: SidebarItem[]; orphans: string[] } {
  const visible = pages.filter((p) => !p.hidden);
  const children = new Map<NavPage, NavPage[]>();
  const top: NavPage[] = [];
  const orphans: string[] = [];
  for (const p of visible) {
    const parent = p.parent ? findParent(visible, p) : undefined;
    if (p.parent && !parent) orphans.push(`${p.source}: parent "${p.parent}"${p.grandParent ? ` under "${p.grandParent}"` : ''} not found`);
    if (parent) {
      const list = children.get(parent) ?? [];
      list.push(p);
      children.set(parent, list);
    } else top.push(p);
  }
  const item = (p: NavPage, depth: number): SidebarItem => {
    const kids = (children.get(p) ?? []).sort(byNavOrder);
    if (kids.length === 0 || depth > 6) return pageItem(p);
    return { label: p.label, collapsed: true, items: [pageItem(p), ...kids.map((k) => item(k, depth + 1))] };
  };
  return { sidebar: top.sort(byNavOrder).map((p) => item(p, 0)), orphans };
}
