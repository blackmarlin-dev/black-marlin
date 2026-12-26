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
      'security/access-rules',
      'security/sign-in',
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
    section('AI and agents', [
      'ai/agentic',
    ]),
    section('Project', [
      'project/roadmap',
      'project/companies',
    ]),
  ],
};
