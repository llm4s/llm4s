// The docs site (#3770): Starlight, built once per version from the content convert/ writes for one git ref.
// build.sh sets DOCS_BASE (/next/, /1.1/) and OUT_DIR. This is the minimal configuration of #3781; the tabs, theme and
// version menu are the scaffold's (#3782), in ia/starlight.ts.
import fs from 'node:fs';
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
import { satteri } from '@astrojs/markdown-satteri';
import starlightLinksValidator from 'starlight-links-validator';
import { headingIds } from './plugins/heading-ids.ts';
import { isLiveOnlyLink } from './convert/src/links.ts';
import { scaffold } from './ia/starlight.ts';

const base = process.env.DOCS_BASE ?? '/next/';
// The tabs, theme, header and head of the scaffold (#3782).
const site = scaffold(base);
const readGenerated = (name, fallback) => {
  const file = new URL(`./src/generated/${name}`, import.meta.url);
  return fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, 'utf8')) : fallback;
};

export default defineConfig({
  site: 'https://llm4s.org',
  base,
  outDir: process.env.OUT_DIR ?? './dist',
  trailingSlash: 'always',
  // redirect_from of the Jekyll pages, keyed by the old path under the version.
  redirects: readGenerated('redirects.json', {}),
  markdown: {
    processor: satteri({ mdastPlugins: [headingIds()] }),
  },
  integrations: [
    starlight({
      title: 'LLM4S',
      description: 'LLM4S - Large Language Models for Scala.',
      social: [{ icon: 'github', label: 'GitHub', href: 'https://github.com/llm4s/llm4s' }],
      // No editLink.baseUrl: it would point at src/content/docs/. The converter sets each page's editUrl to its docs/ source.
      tableOfContents: { minHeadingLevel: 2, maxHeadingLevel: 3 },
      // The Scaladoc's types join the search (#3784): DOCS_SCALADOC_SEARCH is the path of their Pagefind index on the
      // site (search/scaladoc-index.ts writes it). pages.yml sets it, beside the Scaladoc it deploys; a build without
      // it (a pull request's, a local one) searches the guides only. The records' URLs are site paths (/scaladoc/...),
      // so the index's own base is the root. Its weight: a type's record is a dozen words, and Pagefind matches the
      // parts of a compound name (`tool calling` finds ToolCall), so at full weight API pages crowd guides out of
      // `tool calling`, `ollama` and `guardrails`. At 0.05 every query of scripts/search-queries.tsv finds its page,
      // a type name its API page (#1 or #2) and a task its guide; 0.1 loses `tool calling`, 0.03 loses `VectorStore`.
      ...(process.env.DOCS_SCALADOC_SEARCH
        ? { pagefind: { mergeIndex: [{ bundlePath: process.env.DOCS_SCALADOC_SEARCH, baseUrl: '/', indexWeight: 0.05 }] } }
        : {}),
      customCss: ['./src/styles/converted.css', ...site.customCss],
      favicon: site.favicon,
      components: site.components,
      routeMiddleware: site.routeMiddleware,
      // Fence languages Rouge knew and Shiki does not: sbt files are Scala, HCL is the nearest grammar to HOCON, and PromQL
      // (Shiki has no grammar for it) is plain text.
      expressiveCode: { shiki: { langAlias: { sbt: 'scala', hocon: 'hcl', promql: 'txt' } } },
      plugins: [
        ...site.plugins,
        starlightLinksValidator({
          errorOnInvalidHashes: true,
          // The pages show `http://localhost:11434` and the like as addresses to open, on purpose.
          errorOnLocalLinks: false,
          // A link written with the site's address (https://llm4s.org/next/guide/x/, from a page that links llm4s.org on
          // purpose, such as the migration guide read on GitHub) is checked as the page it names, anchor included (#3784).
          sameSitePolicy: 'validate',
          // A bare `#` is a link the page's script fills in (the 404 page's suggestion). The Scaladoc, the llms.txt files
          // and the feeds are the live site's, linked by their absolute address (convert/src/links.ts, #3783).
          exclude: ({ link }) => link === '#' || isLiveOnlyLink(link),
        }),
      ],
    }),
  ],
});
