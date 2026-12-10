// The site's information architecture (#3782, part of #3770): six top-level tabs, each with its own sidebar, built from
// the page map (ia/page-map.json) and the converter's record of every page (src/generated/nav.json).
//
// page-map.json is the source of truth for where a page goes. It is the docs review's page map: one row per page,
// `[section, group, path, action, note]`, in reading order. `path` is the page's source under docs/; a row whose path
// starts `new: ` is a page still to be written, and is skipped until it exists (then the row drops the prefix).
// `action` is what the restructure does to the page (keep, move, merge, split, trim, rewrite, new, off); `off` takes a
// page off the sidebar. Sections become tabs (TAB_OF_SECTION); groups are the sidebar's groups, in the map's order;
// within a group, a folder's index page comes first, then pages follow their `nav_order`, then the map's order.
//
// The map follows main, and cannot drift from it: in the build of main (`strict`, build.sh's DOCS_STRICT_MAP), a page
// with no row, or a row naming a page that does not exist, fails the build. Any other ref (a release tag, built long
// after the map moved on) is placed leniently: a row naming a page the ref does not have is ignored, and a page with
// no row goes where its folder's other pages are (else to a "More" group on the Reference tab), with a warning.
// A duplicated row and a section with no tab fail every build. News posts need no row: they belong to the news page,
// off the sidebar.
import fs from 'node:fs';
import type { NavPage } from '../convert/src/nav.ts';

export type MapRow = [section: string, group: string, path: string, action: string, note: string];

export const TABS = ['Learn', 'Guides', 'Reference', 'Upgrade', 'Evaluate', 'Project'] as const;
export type Tab = (typeof TABS)[number];

/** The tab of each section of the map. Sections not listed are off the sidebar (community, Scala AI search pages). */
export const TAB_OF_SECTION: Record<string, Tab> = {
  Home: 'Learn',
  'Get started': 'Learn',
  Tutorials: 'Learn',
  Cookbook: 'Learn',
  Guides: 'Guides',
  Reference: 'Reference',
  Upgrading: 'Upgrade',
  Evaluate: 'Evaluate',
  Project: 'Project',
};

/** Groups of a section that belong to another tab: they become a section of that tab. */
const MOVED_GROUPS: Array<{ section: string; group: string; tab: Tab }> = [
  { section: 'Guides', group: 'Coming from another library', tab: 'Learn' },
];

/**
 * Groups drawn without a heading, at the top of their section: a section's index pages ("Path" is the five steps of
 * Get started), and the single group of a one-group section.
 */
const UNLABELLED_GROUPS = new Set(['', 'Section index', 'Path', 'Look-up']);

/** Pages in a sidebar section that still stay off every sidebar. */
const ALWAYS_OFF = new Set(['404.md']);

export type SidebarEntry =
  | { label: string; slug: string }
  | { label: string; link: string }
  | { label: string; collapsed?: boolean; items: SidebarEntry[] };

export interface Topic {
  label: Tab;
  /** The tab's link: its first page, under the version's base. */
  link: string;
  /** The topic id, the tab's name in lower case: a page names it in `topic:` to join a tab it is not listed in. */
  id: string;
  items: SidebarEntry[];
}

export interface InformationArchitecture {
  topics: Topic[];
  /** The pages on no sidebar (starlight-sidebar-topics' `exclude`), as `/<slug>` patterns. */
  offSidebar: string[];
  /** For each page on a sidebar, its breadcrumb: the tab, the section and the group it sits in. */
  trail: Record<string, string[]>;
  /** Pages placed by the folder fallback (a lenient build only). */
  warnings: string[];
}

export function readPageMap(file: URL | string): MapRow[] {
  const rows = JSON.parse(fs.readFileSync(file, 'utf8')) as unknown;
  if (!Array.isArray(rows)) throw new Error(`${file}: expected a JSON array of rows`);
  rows.forEach((r, i) => {
    if (!Array.isArray(r) || r.length !== 5 || !r.every((c) => typeof c === 'string')) {
      throw new Error(`${file}: row ${i + 1} is not [section, group, path, action, note]`);
    }
  });
  return rows as MapRow[];
}

export interface MapCheck {
  /** Fail the build. */
  errors: string[];
  /** Pages with no row, placed by the folder fallback: only outside the strict build. */
  warnings: string[];
}

/** Where the map and the pages disagree. `strict` (the build of main) makes every disagreement an error. */
export function checkPageMap(rows: MapRow[], pages: NavPage[], strict = true): MapCheck {
  const problems: string[] = [];
  const warnings: string[] = [];
  const sources = new Set(pages.map((p) => p.source));
  const seen = new Map<string, number>();
  rows.forEach(([section, , p], i) => {
    if (p.startsWith('new: ')) return;
    if (seen.has(p)) problems.push(`page-map.json row ${i + 1}: ${p} already has row ${seen.get(p)! + 1}`);
    seen.set(p, i);
    if (!sources.has(p) && strict) problems.push(`page-map.json row ${i + 1}: ${p} is not a page of docs/ (a page still to write is "new: ${p}")`);
    if (!(section in TAB_OF_SECTION) && !/off the sidebar/.test(section)) {
      problems.push(`page-map.json row ${i + 1}: section "${section}" maps to no tab; add it to TAB_OF_SECTION or mark it off the sidebar`);
    }
  });
  for (const page of pages) {
    if (page.post) continue;
    if (seen.has(page.source)) continue;
    if (strict) problems.push(`${page.source} has no row in site/ia/page-map.json: give it a section and group`);
    else warnings.push(`${page.source} has no row in site/ia/page-map.json; placed by its folder`);
  }
  return { errors: problems, warnings };
}

/** The group a page with no row joins: the first row of a page in the same folder, else Reference's "More". */
export function fallbackRow(rows: MapRow[], pages: NavPage[], page: NavPage): MapRow {
  const sources = new Set(pages.map((p) => p.source));
  const folder = (p: string) => (p.includes('/') ? p.slice(0, p.lastIndexOf('/')) : '');
  const near = rows.find(
    ([section, , p, action]) =>
      !p.startsWith('new: ') && sources.has(p) && folder(p) === folder(page.source) && action !== 'off' && section in TAB_OF_SECTION,
  );
  return near ? [near[0], near[1], page.source, 'fallback', ''] : ['Reference', 'More', page.source, 'fallback', ''];
}

/**
 * A group's order: its index pages (a folder's `index.md`) first, in the map's order, then `nav_order`, then the
 * map's order. The index
 * comes first because pages moved into one group bring `nav_order`s from different Jekyll parents, and a section's
 * index (`getting-started/index.md`, order 2 at the top level) would otherwise follow its own children (order 1).
 */
function byNavOrder(a: { page: NavPage; index: number }, b: { page: NavPage; index: number }): number {
  const ia = /(^|\/)index\.md$/.test(a.page.source);
  const ib = /(^|\/)index\.md$/.test(b.page.source);
  if (ia !== ib) return ia ? -1 : 1;
  // Two index pages in one group (reference/index.md and api/index.md): the map's order.
  if (ia && ib) return a.index - b.index;
  const x = a.page.order;
  const y = b.page.order;
  if (x !== null && y !== null && x !== y) return x - y;
  if (x !== null && y === null) return -1;
  if (x === null && y !== null) return 1;
  return a.index - b.index;
}

function item(page: NavPage): SidebarEntry {
  return page.slug === '' ? { label: page.label, link: '/' } : { label: page.label, slug: page.slug };
}

/** Builds the tabs from the map and the pages. Throws when the map and the pages disagree (see checkPageMap). */
export function buildInformationArchitecture(
  mapRows: MapRow[],
  pages: NavPage[],
  base: string,
  strict = true,
): InformationArchitecture {
  const { errors: problems, warnings } = checkPageMap(mapRows, pages, strict);
  if (problems.length) {
    throw new Error(`site/ia/page-map.json does not match docs/ (${problems.length}):\n  ${problems.join('\n  ')}`);
  }
  const mapped = new Set(mapRows.map((r) => r[2]));
  const rows = [...mapRows, ...pages.filter((p) => !p.post && !mapped.has(p.source)).map((p) => fallbackRow(mapRows, pages, p))];
  const bySource = new Map(pages.map((p) => [p.source, p]));
  // tab -> section -> group -> pages, each level in the map's order
  const tree = new Map<Tab, Map<string, Map<string, Array<{ page: NavPage; index: number }>>>>();
  const offSidebar: string[] = [];
  const trail: Record<string, string[]> = {};
  rows.forEach(([section, group, p, action], index) => {
    const page = bySource.get(p);
    if (!page) return;
    const moved = MOVED_GROUPS.find((m) => m.section === section && m.group === group);
    const tab = moved?.tab ?? TAB_OF_SECTION[section];
    if (!tab || action === 'off' || ALWAYS_OFF.has(p)) {
      offSidebar.push('/' + page.slug);
      return;
    }
    // A moved group is a section of its new tab, named after the group.
    const sectionName = moved ? group : section;
    const groupName = moved ? '' : group;
    const sections = tree.get(tab) ?? new Map();
    tree.set(tab, sections);
    const groups = sections.get(sectionName) ?? new Map();
    sections.set(sectionName, groups);
    const list = groups.get(groupName) ?? [];
    groups.set(groupName, list);
    list.push({ page, index });
    // Only Learn has several sections; in the other tabs the section is the tab.
    const crumbs: string[] = [tab];
    if (tab === 'Learn' && sectionName !== 'Home') crumbs.push(sectionName);
    if (!UNLABELLED_GROUPS.has(groupName)) crumbs.push(groupName);
    trail[page.slug] = crumbs;
  });
  for (const page of pages) if (page.post) offSidebar.push('/' + page.slug);

  const topics: Topic[] = TABS.map((tab) => {
    const sections = tree.get(tab) ?? new Map();
    // A tab of one section (Guides, Reference, ...) shows its groups at the top level; Learn shows its sections.
    const single = sections.size === 1;
    const items: SidebarEntry[] = [];
    let first: NavPage | undefined;
    for (const [sectionName, groups] of sections) {
      const sectionItems: SidebarEntry[] = [];
      for (const [groupName, list] of groups) {
        const sorted = [...list].sort(byNavOrder).map((x) => x.page);
        if (sectionName !== 'Home') first ??= sorted[0];
        const entries = sorted.map(item);
        if (UNLABELLED_GROUPS.has(groupName)) sectionItems.push(...entries);
        else sectionItems.push({ label: groupName, collapsed: true, items: entries });
      }
      if (single || sectionName === 'Home') items.push(...sectionItems);
      else items.push({ label: sectionName, items: sectionItems });
    }
    if (!first) throw new Error(`site/ia/page-map.json: the ${tab} tab has no page at this ref`);
    return { label: tab, id: tab.toLowerCase(), link: `${base}${first.slug === '' ? '' : first.slug + '/'}`, items };
  });
  return { topics, offSidebar, trail, warnings };
}

/**
 * A tab's link as starlight-sidebar-topics takes it: the page's path without the version's base (`/guide/`). The
 * plugin adds the base itself, and finds a page's tab by comparing the link with the page's slug.
 */
export function topicLink(link: string, base: string): string {
  return link.startsWith(base) ? '/' + link.slice(base.length) : link;
}

/** The information architecture of the content the converter last wrote. */
export function loadInformationArchitecture(siteRoot: URL, base: string, strict: boolean): InformationArchitecture {
  const nav = JSON.parse(fs.readFileSync(new URL('src/generated/nav.json', siteRoot), 'utf8')) as NavPage[];
  return buildInformationArchitecture(readPageMap(new URL('ia/page-map.json', siteRoot)), nav, base, strict);
}
