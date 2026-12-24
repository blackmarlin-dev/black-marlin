/** @type {import('@docusaurus/plugin-content-docs').SidebarsConfig} */
module.exports = {
  docs: [
    'intro',
    'getting-started',
    {
      type: 'category',
      label: 'Core Concepts',
      collapsed: false,
      items: [
        'core/controllers',
        'core/providers',
        'guides/modules',
        'guides/workspaces',
        'core/middleware',
        'core/validation-and-binding',
        'core/guards',
        'guides/interceptors',
        'core/error-handling',
      ],
    },
    {
      type: 'category',
      label: 'Architecture',
      collapsed: false,
      items: [
        'architecture/request-lifecycle',
        'architecture/compile-time-wiring',
        'guides/styles',
        'guides/servers',
        'guides/health-and-shutdown',
        'guides/testing',
      ],
    },
    {
      type: 'category',
      label: 'Integrations & Features',
      collapsed: true,
      items: [
        'guides/configuration',
        'guides/data',
        'guides/mongodb',
        'guides/caching',
        'guides/redis',
        'guides/scheduler',
        'guides/queue',
        'guides/webhooks',
        'guides/locks',
        'guides/kafka',
        'guides/mail',
        'guides/templates',
        'guides/files',
        'guides/server-sent-events',
        'guides/http-client',
        'guides/service-discovery',
        'guides/logging',
        'guides/ops',
      ],
    },
    {
      type: 'category',
      label: 'Security',
      collapsed: true,
      items: [
        'guides/security',
        'guides/data-and-security',
      ],
    },
    {
      type: 'category',
      label: 'OpenAPI & Clients',
      collapsed: true,
      items: [
        'guides/api-contracts',
        'guides/frontend-client',
      ],
    },
    {
      type: 'category',
      label: 'gRPC & Messaging',
      collapsed: true,
      items: [
        'guides/grpc',
      ],
    },
    {
      type: 'category',
      label: 'AI & Agentic',
      collapsed: true,
      items: [
        'guides/agentic',
      ],
    },
    {
      type: 'category',
      label: 'CLI & Tooling',
      collapsed: true,
      items: [
        'guides/cli',
        'guides/dev-mode',
        'guides/deployment',
      ],
    },
    {
      type: 'category',
      label: 'Project',
      collapsed: true,
      items: [
        'companies',
        'roadmap',
      ],
    },
  ],
};
