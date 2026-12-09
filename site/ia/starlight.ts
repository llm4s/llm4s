// The scaffold's part of the Starlight configuration (#3782), kept out of astro.config.mjs so the converter's
// configuration and this one change apart: the tabs (starlight-sidebar-topics, from ia/topics.ts), the component
// overrides (header, version menu, sidebar, banner, head), the theme and the search ranking.
import { fileURLToPath } from 'node:url';
import starlightSidebarTopics from 'starlight-sidebar-topics';
import { safeWrite } from '../convert/src/safe-fs.ts';
import { loadInformationArchitecture } from './topics.ts';

const SITE = new URL('../', import.meta.url);

export function scaffold(base: string) {
  // Strict in the build of main (build.sh sets DOCS_STRICT_MAP); `astro build` run by hand is strict too.
  const strict = (process.env.DOCS_STRICT_MAP ?? 'yes') === 'yes';
  const ia = loadInformationArchitecture(SITE, base, strict);
  // build.sh counts these lines in the build log.
  for (const w of ia.warnings) console.warn(`[page-map] ${w}`);
  // Head.astro reads the tabs and each page's trail for its breadcrumb structured data.
  const err = safeWrite(
    fileURLToPath(new URL('src/generated/', SITE)),
    'ia.json',
    JSON.stringify({ topics: ia.topics.map(({ label, link }) => ({ label, link })), trail: ia.trail }, null, 2) + '\n',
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
    plugins: [starlightSidebarTopics(ia.topics, { exclude: ia.offSidebar })],
  };
}
