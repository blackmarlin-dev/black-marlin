// @ts-check
const {themes: prismThemes} = require('prism-react-renderer');
// Old URLs to their pages after the restructure (ADR 0071), so shared links keep working.
const redirectsUnderDocs = require('./redirects.json');

// One source, two sites. MARLIN_SITE=docs (the default) builds the docs at the root of
// docs.blackmarlin.dev; MARLIN_SITE=landing builds only the landing page, for blackmarlin.dev.
const SITE = process.env.MARLIN_SITE === 'landing' ? 'landing' : 'docs';
const HOME_URL = 'https://blackmarlin.dev';
const DOCS_URL = 'https://docs.blackmarlin.dev';
const GITHUB = 'https://github.com/blackmarlin-dev/black-marlin';
const docs = SITE === 'docs';

// A link to a docs page: inside the site when building the docs, across to it from the landing
// page. `to` rather than `href`, so it opens in the same tab without the external-link arrow.
const docLink = (label, path, extra = {}) =>
  docs ? {label, to: path, ...extra} : {label, to: DOCS_URL + path, target: '_self', ...extra};

// The docs moved from blackmarlin.dev/docs/... to the root of docs.blackmarlin.dev.
const unprefixed = (path) => path.replace(/^\/docs(?=\/|$)/, '') || '/';
const redirects = redirectsUnderDocs.map(({from, to}) => ({from: unprefixed(from), to: unprefixed(to)}));

// robots.txt for whichever site is built, pointing search engines at its own sitemap.
function robots() {
  return {
    name: 'marlin-robots',
    async postBuild({siteConfig, outDir}) {
      const text = `User-agent: *\nAllow: /\n\nSitemap: ${siteConfig.url}/sitemap.xml\n`;
      require('fs').writeFileSync(require('path').join(outDir, 'robots.txt'), text);
    },
  };
}

// How many decisions are written down in docs/adr, counted at build time for the landing page.
function adrCount() {
  const dir = require('path').join(__dirname, '..', 'docs', 'adr');
  return require('fs').readdirSync(dir).filter((f) => /^\d{4}-.*\.md$/.test(f)).length;
}

/** @type {import('@docusaurus/types').Config} */
const config = {
  title: 'Black Marlin',
  tagline: 'Express-simple to start, structured when you grow. Wiring you can read. A CLI that knows your app.',
  favicon: 'img/marlin-badge.svg',
  url: docs ? DOCS_URL : HOME_URL,
  baseUrl: '/',
  customFields: {docsUrl: docs ? '' : DOCS_URL, adrCount: adrCount()},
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
    ...(docs ? [['@easyops-cn/docusaurus-search-local', {hashed: true, indexBlog: false, docsRouteBasePath: '/',
      highlightSearchTermsOnTargetPage: true, explicitSearchResultPath: true}]] : []),
  ],
  plugins: [robots, ...(docs ? [['@docusaurus/plugin-client-redirects', {redirects}]] : [])],
  clientModules: docs ? [require.resolve('./src/clientModules/searchWidth.js')] : [],
  i18n: {defaultLocale: 'en', locales: ['en']},

  presets: [
    [
      'classic',
      /** @type {import('@docusaurus/preset-classic').Options} */
      ({
        docs: docs && {
          routeBasePath: '/',
          sidebarPath: require.resolve('./sidebars.js'),
          editUrl: `${GITHUB}/edit/main/docs-site/`,
        },
        // The landing page (src/pages) is only in the landing site; the docs' home is why-marlin.md.
        pages: !docs && {},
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
          docs
            ? {type: 'docSidebar', sidebarId: 'docs', position: 'left', label: 'Docs'}
            : docLink('Docs', '/', {position: 'left'}),
          docLink('Recipes', '/recipes', {position: 'left'}),
          docLink('CLI', '/cli/overview', {position: 'left'}),
          docLink('Agentic', '/ai/agentic', {position: 'left'}),
          {href: GITHUB, label: 'GitHub', position: 'right'},
        ],
      },
      footer: {
        style: 'dark',
        links: [
          {
            title: 'Docs',
            items: [
              docLink('Getting started', '/introduction/getting-started'),
              docLink('Modules and wiring', '/overview/modules'),
              docLink('CLI', '/cli/overview'),
            ],
          },
          {
            title: 'Project',
            items: [
              ...(docs ? [{label: 'blackmarlin.dev', href: HOME_URL}] : []),
              docLink('Roadmap', '/project/roadmap'),
              {label: 'GitHub', href: GITHUB},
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
