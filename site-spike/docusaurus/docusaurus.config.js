// #3780 spike: one build per git ref. build.sh sets DOCS_BASE (/1.1/, /next/) and DOCS_VERSION.
// Docusaurus' own versioning (versioned_docs/) copies the docs tree per version, which #3770 rules out, so each ref is
// built on its own with baseUrl set to its folder and the version menu is filled from /versions.json at run time.
const version = process.env.DOCS_VERSION ?? 'next';
const TABS = ['Learn', 'Guides', 'Reference', 'Upgrade', 'Evaluate', 'Project'];

module.exports = {
  title: 'LLM4S',
  tagline: 'Large Language Models for Scala',
  url: 'https://llm4s.org',
  baseUrl: process.env.DOCS_BASE ?? '/next/',
  trailingSlash: true,
  onBrokenLinks: 'warn',
  onBrokenMarkdownLinks: 'warn',
  markdown: { format: 'detect' },
  presets: [
    [
      'classic',
      {
        // numberPrefixParser: false, or rfcs/0001-agent-baseline loses its number from its id and URL.
        docs: { routeBasePath: '/', numberPrefixParser: false, sidebarPath: require.resolve('./sidebars.js'),
                editUrl: 'https://github.com/llm4s/llm4s/edit/main/docs/' },
        blog: false,
        theme: { customCss: require.resolve('./src/custom.css') },
      },
    ],
  ],
  plugins: [],
  themes: [
    [require.resolve('@easyops-cn/docusaurus-search-local'), { hashed: true, docsRouteBasePath: '/', indexBlog: false }],
  ],
  clientModules: [require.resolve('./src/client/versions.js')],
  customFields: { docsVersion: version },
  themeConfig: {
    prism: { additionalLanguages: ['java', 'scala', 'bash', 'json', 'yaml', 'kotlin'] },
    tableOfContents: { minHeadingLevel: 2, maxHeadingLevel: 3 },
    navbar: {
      title: 'LLM4S',
      items: [
        ...TABS.map((t) => ({ type: 'docSidebar', sidebarId: t.toLowerCase(), label: t, position: 'left' })),
        { type: 'html', position: 'right',
          value: `<select class="spike-version" aria-label="Documentation version" data-current="${version}"><option>${version}</option></select>` },
        { href: 'https://github.com/llm4s/llm4s', label: 'GitHub', position: 'right' },
      ],
    },
  },
};
