// #3780 spike: one build per git ref. build.sh sets DOCS_BASE (/1.1/, /next/), DOCS_VERSION and OUT_DIR.
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
import starlightSidebarTopics from 'starlight-sidebar-topics';
import fs from 'node:fs';

const base = process.env.DOCS_BASE ?? '/next/';
const nav = JSON.parse(fs.readFileSync(new URL('./src/content/spike-nav.json', import.meta.url)));
const slug = (f) => f.replace(/\.md$/, '').replace(/(^|\/)index$/, '');
const TABS = ['Learn', 'Guides', 'Reference', 'Upgrade', 'Evaluate', 'Project'];
const topics = TABS.map((tab) => {
  const pages = nav.filter((p) => p.tab === tab);
  return { label: tab, link: '/' + slug(pages[0].file) + '/', items: pages.map((p) => slug(p.file)) };
});

export default defineConfig({
  site: 'https://llm4s.org',
  base,
  outDir: process.env.OUT_DIR ?? './dist',
  trailingSlash: 'always',
  integrations: [
    starlight({
      title: 'LLM4S',
      description: 'LLM4S - Large Language Models for Scala.',
      social: [{ icon: 'github', label: 'GitHub', href: 'https://github.com/llm4s/llm4s' }],
      editLink: { baseUrl: 'https://github.com/llm4s/llm4s/edit/main/docs/' },
      tableOfContents: { minHeadingLevel: 2, maxHeadingLevel: 3 },
      components: { SocialIcons: './src/components/HeaderExtras.astro' },
      plugins: [starlightSidebarTopics(topics, { exclude: ['/'] })],
    }),
  ],
});
