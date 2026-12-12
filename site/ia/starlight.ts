// The scaffold's part of the Starlight configuration (#3782), kept out of astro.config.mjs so the converter's
// configuration and this one change apart: the tabs (starlight-sidebar-topics, from ia/topics.ts), the component
// overrides (header, version menu, sidebar, banner, head), the theme and the search ranking.
import { fileURLToPath } from 'node:url';
import starlightSidebarTopics from 'starlight-sidebar-topics';
import { safeWrite } from '../convert/src/safe-fs.ts';
import { loadInformationArchitecture, topicLink } from './topics.ts';

const SITE = new URL('../', import.meta.url);

export function scaffold(base: string) {
  // Strict in the build of main (build.sh sets DOCS_STRICT_MAP); `astro build` run by hand is strict too.
  const strict = (process.env.DOCS_STRICT_MAP ?? 'yes') === 'yes';
  const ia = loadInformationArchitecture(SITE, base, strict);
  // build.sh counts these lines in the build log.
  for (const w of ia.warnings) console.warn(`[page-map] ${w}`);
  // Head.astro reads the tabs and each page's trail for its breadcrumb structured data; checks/nav.ts reads offSidebar,
  // the pages the map takes off every tab (build.sh keeps a copy of this file in the version's reports).
  const err = safeWrite(
    fileURLToPath(new URL('src/generated/', SITE)),
    'ia.json',
    JSON.stringify({ topics: ia.topics.map(({ label, link }) => ({ label, link })), trail: ia.trail, offSidebar: ia.offSidebar }, null, 2) + '\n',
  );
  if (err) throw new Error(`ia/starlight.ts: ${err}`);
  return {
    favicon: '/site/favicon.png',
    components: {
      Header: './src/components/Header.astro',
      Sidebar: './src/components/Sidebar.astro',
      Banner: './src/components/Banner.astro',
      PageTitle: './src/components/PageTitle.astro',
      Head: './src/components/Head.astro',
    },
    customCss: ['./src/styles/theme.css', './src/styles/landing.css'],
    routeMiddleware: './src/route-middleware.ts',
    // A topic's link is given without the version's base: the plugin adds it (astro:i18n's getRelativeLocaleUrl), and
    // compares it with the page's slug to find the tab a page is on. Given with it, every tab linked /next/next/...
    // (found by checks/links.ts, #3784). ia.json keeps the full link for Head.astro's breadcrumbs.
    plugins: [starlightSidebarTopics(ia.topics.map((t) => ({ ...t, link: topicLink(t.link, base) })), { exclude: ia.offSidebar })],
  };
}
