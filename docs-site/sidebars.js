/**
 * Sections in the order a reader meets them (ADR 0071). One page per topic; a page that grows
 * past about 500 lines splits into pages under its section.
 *
 * @type {import('@docusaurus/plugin-content-docs').SidebarsConfig}
 */
const section = (label, items, collapsed = true) => ({type: 'category', label, collapsed, items});

module.exports = {
  docs: [
    section('Introduction', [
      'introduction/why-marlin',
      'introduction/getting-started',
      {
        type: 'category',
        label: 'First steps',
        link: {type: 'doc', id: 'introduction/first-steps/index'},
        items: [
          'introduction/first-steps/create-the-app',
          'introduction/first-steps/bookmarks-in-postgres',
          'introduction/first-steps/validation-and-errors',
          'introduction/first-steps/authentication-and-authorization',
          'introduction/first-steps/typescript-client',
          'introduction/first-steps/deployment',
        ],
      },
      'introduction/coming-from-spring-boot',
      'introduction/coming-from-nestjs',
      'introduction/coming-from-express',
    ], false),
    section('Overview', [
      'overview/controllers',
      'overview/providers',
      'overview/modules',
      'overview/middleware',
      'overview/validation-and-binding',
      'overview/errors',
      'overview/guards',
      'overview/interceptors',
      'overview/configuration',
      'overview/testing',
    ], false),
    section('Fundamentals', [
      'fundamentals/compile-time-wiring',
      'fundamentals/request-lifecycle',
      'fundamentals/styles',
      'fundamentals/servers',
      'fundamentals/workspaces',
      'fundamentals/health-and-shutdown',
      'fundamentals/builders-and-withers',
      'fundamentals/dev-mode',
    ]),
    section('Data', [
      'data/entities',
      'data/repositories',
      'data/queries',
      'data/locks-and-updates',
      'data/relations',
      'data/sql',
      'data/migrations',
      'data/schema-checks',
      'data/seeding',
      'data/encrypted-columns',
      'data/mongodb',
      'data/redis',
      'data/caching',
    ]),
    section('Security', [
      'security/overview',
      'security/sign-in',
      'security/access-rules',
      'security/accounts',
      'security/second-factors',
      'security/one-time-codes',
      'security/social-sign-in',
      'security/devices-and-networks',
      'security/cors-and-headers',
      'security/hashing-and-encryption',
      'security/masking',
      'security/audit-events',
    ]),
    section('Techniques', [
      'techniques/scheduler',
      'techniques/queues',
      'techniques/webhooks',
      'techniques/feature-flags',
      'techniques/locks',
      'techniques/mail',
      'techniques/templates',
      'techniques/files',
      'techniques/server-sent-events',
      'techniques/http-client',
      'techniques/logging',
      'techniques/ops',
    ]),
    section('Microservices', [
      'microservices/kafka',
      'microservices/grpc',
      'microservices/service-discovery',
    ]),
    section('APIs and clients', [
      'apis/openapi',
      'apis/typescript-client',
      'apis/query-cache',
    ]),
    section('CLI', [
      'cli/overview',
    ]),
    section('Deployment', [
      'deployment/overview',
      'deployment/docker',
      'deployment/kubernetes',
      'deployment/pipelines',
      'deployment/native-and-aot',
    ]),
    {
      type: 'category',
      label: 'Recipes',
      collapsed: true,
      link: {type: 'doc', id: 'recipes/index'},
      items: [
        'recipes/multi-tenant-saas-api',
        'recipes/auth0-sign-in',
        'recipes/uploads-to-s3',
        'recipes/outbox-with-kafka',
        'recipes/workspace-of-three-services',
      ],
    },
    section('AI and agents', [
      'ai/agentic',
      'ai/coding-agents',
    ]),
    section('Project', [
      'project/roadmap',
      'project/companies',
      'project/faq',
    ]),
  ],
};
