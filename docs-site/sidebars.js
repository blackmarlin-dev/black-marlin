/** @type {import('@docusaurus/plugin-content-docs').SidebarsConfig} */
module.exports = {
  docs: [
    'intro',
    'getting-started',
    {
      type: 'category',
      label: 'Guides',
      collapsed: false,
      items: [
        'guides/modules',
        'guides/requests',
        'guides/interceptors',
        'guides/logging',
        'guides/health-and-shutdown',
        'guides/servers',
        'guides/styles',
        'guides/configuration',
        'guides/cli',
        'guides/dev-mode',
        'guides/deployment',
        'guides/testing',
        'guides/security',
        'guides/data',
        'guides/data-and-security',
        'guides/redis',
        'guides/http-client',
        'guides/scheduler',
        'guides/agentic',
      ],
    },
    'roadmap',
  ],
};
