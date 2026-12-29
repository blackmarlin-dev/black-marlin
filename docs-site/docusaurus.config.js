// @ts-check
const {themes: prismThemes} = require('prism-react-renderer');
// Old URLs to their pages after the restructure (ADR 0071), so shared links keep working.
const redirects = require('./redirects.json');

/** @type {import('@docusaurus/types').Config} */
const config = {
  title: 'Black Marlin',
  tagline: 'Express-simple to start, structured when you grow. Wiring you can read. A CLI that knows your app.',
  favicon: 'img/marlin-badge.svg',
  // The docs workflow sets these; until blackmarlin.dev is live the site is served from GitHub Pages.
  url: process.env.DOCS_URL || 'https://blackmarlin.dev',
  baseUrl: process.env.DOCS_BASE_URL || '/',
  organizationName: 'blackmarlin-dev',
  projectName: 'black-marlin',
  onBrokenLinks: 'throw',
  markdown: {
    mermaid: true,
    hooks: {onBrokenMarkdownLinks: 'throw'},
  },
  themes: [
    '@docusaurus/theme-mermaid',
    // Local search: the index is built with the site, no outside service (ADR 0071).
    ['@easyops-cn/docusaurus-search-local', {hashed: true, indexBlog: false, docsRouteBasePath: '/docs',
      highlightSearchTermsOnTargetPage: true, explicitSearchResultPath: true}],
  ],
  plugins: [['@docusaurus/plugin-client-redirects', {redirects}]],
  clientModules: [require.resolve('./src/clientModules/searchWidth.js')],
  i18n: {defaultLocale: 'en', locales: ['en']},

  presets: [
    [
      'classic',
      /** @type {import('@docusaurus/preset-classic').Options} */
      ({
        docs: {
          sidebarPath: require.resolve('./sidebars.js'),
          editUrl: 'https://github.com/blackmarlin-dev/black-marlin/edit/main/docs-site/',
        },
        blog: false,
        theme: {customCss: require.resolve('./src/css/custom.css')},
      }),
    ],
  ],

  themeConfig:
    /** @type {import('@docusaurus/preset-classic').ThemeConfig} */
    ({
      colorMode: {respectPrefersColorScheme: true},
      navbar: {
        title: 'Black Marlin',
        logo: {alt: 'Black Marlin', src: 'img/marlin-leap.svg', srcDark: 'img/marlin-leap-dark.svg'},
        items: [
          {type: 'docSidebar', sidebarId: 'docs', position: 'left', label: 'Docs'},
          {to: '/docs/recipes', label: 'Recipes', position: 'left'},
          {to: '/docs/cli/overview', label: 'CLI', position: 'left'},
          {to: '/docs/ai/agentic', label: 'Agentic', position: 'left'},
          {href: 'https://github.com/blackmarlin-dev/black-marlin', label: 'GitHub', position: 'right'},
        ],
      },
      footer: {
        style: 'dark',
        links: [
          {
            title: 'Docs',
            items: [
              {label: 'Getting started', to: '/docs/introduction/getting-started'},
              {label: 'Modules and wiring', to: '/docs/overview/modules'},
              {label: 'CLI', to: '/docs/cli/overview'},
            ],
          },
          {
            title: 'Project',
            items: [
              {label: 'Roadmap', to: '/docs/project/roadmap'},
              {label: 'GitHub', href: 'https://github.com/blackmarlin-dev/black-marlin'},
            ],
          },
        ],
        copyright: `© 2026 SAULTECH SOLUTION NIG LTD · Apache License 2.0`,
      },
      prism: {
        theme: prismThemes.github,
        darkTheme: prismThemes.dracula,
        additionalLanguages: ['java', 'bash', 'kotlin', 'yaml', 'json', 'toml'],
      },
      mermaid: {theme: {light: 'neutral', dark: 'dark'}},
    }),
};

module.exports = config;
