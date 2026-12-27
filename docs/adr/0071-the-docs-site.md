# 0071. The docs site: structure, depth and design

**Status:** In progress: phase 3 of 4 built · **Date:** 2026-12-26

## Context
The docs site (`docs-site/`, Docusaurus 3) has 48 pages and about 12,000 lines. The content is
accurate and mostly current, but it's hard to use:

- **The sidebar follows how the repo grew, not how a reader learns.** Four of the ten "Core
  Concepts" pages live under `guides/`. "Integrations & Features" holds 19 unrelated pages: data,
  mail, Kafka, logging and ops. Two categories ("gRPC & Messaging", "AI & Agentic") hold one page
  each.
- **Some pages are too long and some topics have no page.** `security.md` is 1,076 lines and
  covers access rules, sign-in, accounts, CORS, headers, encryption and audit. `data.md` is 833
  lines. Accounts, second factors, one-time codes, devices, the OAuth2 server, native images and
  the AOT cache have no page of their own. There's no tutorial past "getting started", no recipes,
  no FAQ, and no page for readers coming from Spring Boot or NestJS (there are a few short
  sections inside other pages).
- **There's no search.** Readers have to know which page holds a topic.
- **The design is Docusaurus' default** with a few colours changed. The landing page is a title,
  a tagline and three links.

The standard to reach is NestJS's docs: the arrangement makes it clear where everything is, each
topic is explained in depth with code, and the site looks and feels made for developers. NestJS's
site is custom Angular. Docusaurus can reach the same standard: what's missing is structure,
depth and design, not the tool. Spring's reference docs and Laravel's are the other models for
depth; Laravel's is also a model for one clear page per topic.

## Decision

### 1. Stay on Docusaurus
Docusaurus 3 already gives versioned docs, MDX, tabs, Mermaid, dark mode, edit links and broken-
link checks. Moving to another tool would cost the launch week and fix none of the problems above.

### 2. The structure
Sections in the order a reader meets them. Each section is a sidebar category, and each topic gets
one page.

| Section | Pages |
| --- | --- |
| **Introduction** | Why Marlin · Installation · First steps (a full tutorial, below) · Coming from Spring Boot · Coming from NestJS · Coming from Express |
| **Overview** (every app uses these) | Controllers · Providers · Modules · Middleware · Validation and binding · Errors · Guards · Interceptors · Configuration · Testing |
| **Fundamentals** (how Marlin works) | Compile-time wiring · Request lifecycle · Styles: Express and modules · Servers and engines · Workspaces and libraries · Health and shutdown · Builders and withers · Dev mode and the Dev UI |
| **Data** | Relational databases: entities (with soft delete, who changed a row and multi-tenancy) · repositories and transactions · queries (with keyset pages) · related rows · SQL with `Db` · migrations · schema checks · seeding · encrypted columns. Then: MongoDB · Redis · Caching |
| **Security** | Overview: deny by default · Access rules · Signing callers in (JWT, identity providers, API keys) · Accounts and sessions · Second factors · One-time codes · Sign-in with Google, GitHub and others · Devices and networks · CORS and headers · Hashing and encryption · Masking · Audit events |
| **Techniques** | Scheduler · Queues · Webhooks · Feature flags · Locks · Mail · Templates · Files · Server-sent events · HTTP client · Logging · Metrics and ops |
| **Microservices** | Kafka · gRPC · Service discovery |
| **APIs and clients** | OpenAPI contracts · TypeScript client |
| **CLI** | Overview · one page per group of commands: creating (`new`, `package`, `defaults`) · generating (`g`, `scaffold`, `remove`) · capabilities (`add`, `remove`) · running (`start`, `dev`, `build`, `test`, `lint`, `format`) · inspecting (`routes`, `graph`, `explain`, `doctor`, `config`, `topics`, `services`) · contracts and clients (`ts-client`, `contract`, `contracts`) · data (`db`, `seed`) · security and secrets (`security`, `secrets`) · operations (`ops`) · agents (`mcp`) |
| **Deployment** | Deployment files · Docker · Kubernetes · Pipelines and environments · Native images and the AOT cache · Performance and benchmarks |
| **AI and agents** | Agentic development · MCP |
| **Recipes** | Task-shaped pages that cross sections. For example: a multi-tenant SaaS API, sign-in with Auth0, uploads to S3, the outbox with Kafka, a workspace of three services |
| **Reference** | Annotations · Configuration keys · CLI commands · Error messages · Changelog · Architecture decisions (ADR index) |
| **Project** | Roadmap · Contributing · Companies using Marlin · FAQ |

Rules for the structure:
- **A page stays under about 500 lines.** Past that, it splits into pages under a category.
  `security.md` and `data.md` split as the table shows.
- **URLs follow the sections** (`/docs/security/second-factors`). Every old URL redirects to its
  new place with `@docusaurus/plugin-client-redirects`, Docusaurus' own plugin, so links people
  have shared keep working.
- **The navbar** gives Docs, CLI, Recipes and Reference, plus the version picker, search and
  GitHub.

### 3. What every page holds
A topic page follows one outline. A section can be left out when it has nothing to say:

1. **What it is and when to use it.** Two or three sentences, before any code.
2. **Quick start.** The `marlin add` or `marlin g` command and the smallest code that works.
3. **The concepts.** One section per idea, each with complete code that compiles: imports
   included, no `...` in the middle.

   The first example that uses an injected object, such as `DeviceContext` or `Mailer`, shows
   where it comes from: the class, with the field and the constructor that receive it. Later
   examples on the page can use it as a fragment.
4. **Configuration.** A table of keys, with their defaults and what each does.
5. **Testing.** How to test code that uses the feature.
6. **Coming from Spring Boot / NestJS.** A short box that maps their names to Marlin's
   (`@Service` → `@Injectable`, `@ControllerAdvice` → ...).
7. **When it fails.** The error messages a reader is likely to meet, each with its fix.
8. **Related pages.**

Code comes in tabs where Marlin has two ways of doing something: Express style or modules style,
`marlin` command or by hand, Gradle or Maven. The tab a reader picks is remembered across pages,
with Docusaurus' `groupId`.

### 4. First steps: one tutorial, end to end
"First steps" builds one small app over several pages, each ending with code that runs:
1. `marlin new`, the first route and a test;
2. a resource with `marlin g res` and Postgres;
3. validation and errors;
4. accounts and access rules;
5. the TypeScript client;
6. deployment.

Its code lives in `examples/first-steps` and is built and tested in CI, so the tutorial can't drift
from the framework.

### 5. Search
Local search with `@easyops-cn/docusaurus-search-local` at launch. It builds the index at build
time, needs no outside service and works offline. After launch, apply for Algolia DocSearch,
which is free for open-source docs and better at ranking. Moving to it is a config change.

### 6. Design
- A theme of Marlin's own, built on Docusaurus' CSS variables and a few swizzled components (the
  navbar, the doc footer, admonitions). Pages keep Docusaurus' structure, so upgrades stay easy.
- The design system comes from the UI/UX Pro Max skill, with the brand's existing colours and logo:
  - type scale, colours, spacing, code blocks;
  - light and dark themes that both meet WCAG AA;
  - focus states and keyboard navigation checked.
- **The landing page** shows what Marlin is in the first screen:
  - a real route, its test and the `marlin` commands that made them;
  - then readable generated wiring, the CLI and the Dev UI, with real screenshots;
  - then the batteries, and links into First steps.

  No performance claims until a published benchmark run backs them (AGENTS.md).
- Each phase is checked in a real browser at phone, tablet and desktop widths, in both themes,
  before it's called done.

### 7. Generated reference pages
Pages that list things are generated, so they can't go stale:
- **CLI commands:** from the CLI's own command definitions (clap), by a `marlin docs`-style
  export.
- **Configuration keys:** from the keys the framework reads, with their defaults. The typed config
  records and features already declare them.
- **Annotations:** from their javadoc.

The docs build fails when a generated page is out of date.

### 8. Versions
The docs are versioned from 0.1.0 with Docusaurus' versioning. "Next" follows main. Each release
freezes a copy, and the version picker switches between them.

### 9. Checks
These already run in CI's docs job and stay: the build, broken links and broken anchors. Added:
- the First steps example builds and passes its tests;
- the generated reference pages are current;
- a link check for outside links, run weekly so a slow site can't block a merge.

## Phases
1. **Structure.**
   - The new sections, moves and splits, with redirects from old URLs.
   - Search.
   - Pages for the modules that have none: accounts, second factors, one-time codes, devices,
     sign-in with identity providers, native images.

   Before launch.
2. **Design.** The theme, the landing page and the browser checks. Before launch.
3. **Depth.**
   - First steps and its example.
   - The three "Coming from" pages.
   - Every page brought to the outline in section 3.
   - The first five recipes and the FAQ.

   Starts before launch and continues after.
4. **Reference and versions.** The generated reference pages, versioned docs from 0.1.0 and the
   outside-link check. After launch.

## Phase 1 as built (2026-12-26)

- **Moves and splits by script.** 48 pages became 70. Each split page is a set of whole sections
  from its old page: every line was placed exactly once, and the script checked that. Every
  link, including anchors into split pages, was rewritten to its new page, and the build passes
  with no broken links or anchors. 47 redirects take old URLs (`/docs/guides/security`) to their
  pages. The README and the Express style's README link to the new URLs.
- **The split pages.**
  - `security` became twelve pages. The second-factor, one-time-code, device and
    identity-provider sections became the pages those modules lacked.
  - `data` and `data-and-security` became nine.
  - `deployment` became five, including native images and the AOT cache.
  - Pages that started on a subheading got an opening paragraph.
- **Changes from the plan.**
  - There's no OAuth2 server page: `marlin-oauth2` signs users in with Google, GitHub and others
    (ADR 0027 rules out an authorization server). The page is named for what it does.
  - Transactions (nine lines) and pagination (thirty) are sections of the repositories and
    queries pages: on their own they'd be too thin to read as pages.
  - The CLI stays one page until phase 4 generates its reference.
- **Search.** `@easyops-cn/docusaurus-search-local` 0.55.3 builds a 2.2 MB index with the site.
  - It was checked in Chrome, in both themes: the navbar box and the results page find "keyset"
    and "second factor" on their new pages.
  - Headless Chrome on macOS lays pages out at least 500 px wide, so phone widths were checked
    at 500 px, where Docusaurus already uses its phone layout.

## Phase 2 as built (2026-12-26)

- **The theme is CSS only.** It sets Docusaurus' variables and styles a few of its classes; no
  component is swizzled, so upgrades stay a version bump.
  - Colours: the logo's ink (`#0a0f1a`) and one blue. Light text is ink on white; dark pages
    are ink. Every text pair meets WCAG AA (6.2:1 to 19:1), and borders around controls meet 3:1.
  - Type: IBM Plex Sans for text and JetBrains Mono for code, self-hosted from `@fontsource`
    (OFL), so pages make no requests to font services. Prose is at most 46rem wide.
  - Sidebar sections are small capitals labels; code blocks, tables and admonitions use hairline
    borders instead of fills and shadows. The code themes (GitHub light, Dracula dark) stay.
  - Every focusable element shows a 2px outline. On the ink hero and footer it uses the dark
    theme's blue in both themes, because the light theme's blue is 2.9:1 on ink.
- **The landing page uses captured output, not mock-ups.** The terminal session, the module, the
  excerpt of its generated wiring and the compile error were copied from `marlin new shop`,
  `marlin add postgres`, `marlin g res orders`, `marlin routes` and a real build.
  - Changes from the plan: it shows the module and its wiring instead of a route and its test.
    The wiring is the point the page makes, and two code panes already fill the screen. Dev UI
    screenshots wait for phase 3, with First steps.
  - The batteries are four groups of `marlin add` commands, each linked to its page.
  - It makes no performance claims.
- **Checked in headless Chrome:**
  - the landing page at 1440, 820 and 500 px in both themes;
  - docs pages (access rules, getting started, workspaces) at 1440 and 500 px in both themes;
  - keyboard: Tab reaches every control on the landing page in reading order, and each shows
    its outline.
  - The checks found three faults, now fixed: the dark theme kept Docusaurus' grey background,
    table headers kept a fill, and a two-value `--ifm-pre-padding` moved code blocks' copy
    buttons below the block.

## Phase 3 as built (2026-12-26 to 2026-12-27)

- **First steps** is seven pages under Introduction: an overview and six parts that build
  **Shelf**, a bookmarks API. The parts are the six section 4 planned, with the resource on
  Postgres in part 2 and validation in part 3.
  - Every command was run, in order, on an app made with `marlin new`. Each part is a commit in
    that app, and the code blocks are filled from those commits by a script, so a page shows the
    code as it stood at that part.
  - The outputs are captured, not written by hand. Times in the startup banner are left out,
    since pages make no performance claims.
  - `examples/first-steps` is the app as part 6 leaves it, with project dependencies like the
    other examples. CI's `./gradlew build` runs its 19 tests against Postgres in Docker. Its
    TypeScript script was run against the app twice, since running it again must work.
- **What the walk-through found**, each fixed in its own commit:
  - a failed check in a module also warned that the module "comes from a library", which isn't
    true;
  - the 401 message joined sign-in hints with "or", and the session's hint repeated the bearer
    one;
  - `marlin add accounts` copied migrations without saying `db/schema.json` was then out of date.
- **Coming from Spring Boot, NestJS and Express** are three pages after First steps. Each shows
  the same small feature in both frameworks side by side, then a table of names, the
  differences that matter, and what isn't here yet.
- **The ten Overview pages follow the outline.** Each gained what it lacked: a quick start
  with the `marlin g` command and its captured output, a Testing section, a table for readers
  coming from Spring Boot or NestJS, "When it fails" and related pages.
  - The tests on the pages were run as written against the First steps app.
  - The messages in "When it fails" were captured by breaking that app on purpose, one mistake
    at a time, and building it.
  - Breaking it found four faults, each fixed in its own commit: a missing provider's message
    didn't name the module to export it from or import; a provider with two constructors was
    reported three times; tests couldn't add `Main`'s middleware (now
    `TestApp.builder(...).configure(...)`); `marlin g itc` wrote a middleware, and the test
    `marlin g test` wrote for an interceptor didn't compile.
- **The twelve Security pages follow the outline** the same way. The startup and 401 messages
  were captured by running the app with the mistake in it; the defaults in the configuration
  tables were checked against the code.
  - Breaking it found two faults, each fixed in its own commit: an access rule mistake on a
    controller was reported once per route; `marlin add` said "Updated" for files it had just
    created.
  - One example was wrong: a non-static `@Provides` method in a module, now static.
- **The twelve Data pages follow the outline.** Their examples ran in the First steps app with an
  `orders` resource added (customers, orders, order items, products) and in a new MongoDB app;
  the startup failures were captured from the running app, one mistake at a time.
  - Breaking them found eight faults, each fixed in its own commit: `marlin g en` and
    `marlin g repo` ignored Postgres and wrote a plain record and an empty class; the duplicate
    409 said "A Order"; an `@Encrypt` component on a text column was called a `byte[]`; a
    drafted migration's header said it drafted no keys or indexes; a `@CacheEvict` error had no
    file or line; a MongoDB finder error didn't say which word was wrong; Redis's "can't reach"
    message ended "..".
  - The Caching page's test failed as written: it read a product that didn't exist, and empty
    results aren't cached. It now stores one first.
- **The twelve Techniques pages follow the outline.** Their examples ran in the First steps app
  with each capability added (flags, files, the HTTP client, locks, logging, mail, ops, queues,
  the scheduler, server-sent events, templates and webhooks), one example and test per page; the
  build errors, startup failures and logs were captured by running the app with the mistake in
  it.
  - Breaking them found seventeen faults, each fixed in its own commit:
    - processor: a missing provider in an incremental build had no file or line; a nested form
      field, a generic `@Body` and a `@Worker` payload were named with their packages; a list of
      validated records as a `@Body` gave two errors; an `@HttpClient` built in a `@Provides`
      method was warned as unlisted; a client parameter without an annotation didn't suggest
      `@Query`; duplicate job, worker, leader and listener names read `com.x.Feed#read`, and a
      failed check was also reported as "unlisted"; `Metrics` couldn't be injected, though the
      Ops page said to; a `@Worker` with the wrong parameters was told to take an `Email`; event
      stream errors named the method without its controller; a webhook route without access
      rules got the general access error instead of "add `@Public`";
    - runtime: `Check.contentType` listed accepted types as a Java list; a failing service didn't
      name the client's retries setting; a metric tag without a value read "1 strings were
      given"; a schedule read from configuration didn't name its setting, and a zone given as a
      city wasn't matched to its region; a failed jte render didn't say which model value was
      wrong; a refused webhook signature didn't name the secret setting in the log;
    - CLI: modules `marlin add` writes had their imports out of order.
  - Two examples were wrong: the Ops page's `Checkout` couldn't compile (the `Metrics` fault
    above), and the Templates page didn't say `View` is in `dev.blackmarlin.core.http`. The
    Templates page also said a jte compile error names the template; it names the Java file jte
    generated from it, and now says so.
- **The FAQ and the first five recipes (2026-12-27).** The FAQ answers what readers ask before
  choosing Marlin. Each recipe is a real app built with the CLI, with tests passing against
  Postgres, Kafka or RustFS in Docker, and its output is what the app printed: a multi-tenant
  SaaS API, sign-in with Auth0, uploads to S3, the outbox with Kafka, and a workspace of three
  services run with `marlin dev`. Recipes has its own sidebar section and navbar item. Building
  them found eight gaps, each fixed with a test:
  - testing: no way to sign an access token for an app whose issuer is `StubOidcProvider`;
  - security: the 503 for unreachable discovery named the address with two slashes when the
    issuer ends in one, as Auth0's does;
  - logging: the Kafka client's start-up lines filled the console and test reports;
  - CLI: `marlin g event` in a library pointed to `marlin add kafka`, which a library refuses;
    `marlin g consumer` didn't look in the app's workspace libraries; `marlin g client` for a
    sibling app wrote a URL that could be the app's own port; `marlin services` and
    `marlin topics` in a workspace listed the folders beside it; and SIGTERM to `marlin dev`
    left its apps running.
- **Fundamentals (2026-12-27).** Every page follows the outline. The wiring page shows the
  `_Wiring` file the build wrote for its example, and lists what the processor generates under
  their real names (`<Repository>_Impl`, not `<Entity>_Repository`). The request lifecycle had
  the access check after binding; it runs before interceptors, and only request-aware `Rule`
  checks wait for the bound values. Every error quoted was captured from a build or a run, which
  found three that named a wrong fix, each fixed with a test:
  - two providers of one interface added a second error saying the interface wasn't provided;
  - `@Default` on an `int` in a `@Builder` record suggested `if (quantity == null)`;
  - `marlin.server.engine: netty` was told to add `marlin-server-netty`, which doesn't exist.
- **APIs and clients (2026-12-27).** The OpenAPI page now starts with what most readers come
  for, the served `/openapi.json` and Swagger UI at `/docs`, which it hadn't mentioned, and a
  table of what the code puts in the document; the contract commands follow. The TypeScript
  client page was 782 lines, so the query cache moved to its own page. Each page's examples
  were run: the spec and every CLI message were captured from a scratch app, and the frontend
  tests run under Node and type-check with `tsc --strict`. Three messages and one bug were
  fixed, each with a test:
  - `contract check --requested` told an unbuilt requested route to "keep it until frontend
    stops calling it"; it now says to add the route or record an exception;
  - `marlin scaffold` required a `readOnly` id in request records, so a create without an id
    answered 400; it now shares lint's rule for fields the server supplies;
  - `ts-client --from` printed curl's error alone when the app wasn't running.
- **CLI (2026-12-27).** The command table is grouped by task, lists the five capabilities it
  had left out (mongo, devices, network, webhooks, flags) and the generator kinds it named only
  in passing; quick start, configuration (`marlin.yml`, colours), coming from, captured errors
  and related pages added. Running `marlin g test` for the page found a generated test that
  failed: the row it made first left out the create route's `Idempotency-Key`. Fixed with a
  test, and `marlin add` now suggests the capability a near miss meant.
- **Microservices (2026-12-27).** Kafka, gRPC and service discovery each gained a quick start,
  coming from, captured errors and related pages; service discovery also a settings table and a
  failover test that was run. The Kafka sample code was corrected (an `OrderPlaced` field it
  didn't have). Capturing the errors found two Kafka build errors whose fix didn't work: a
  consumer of `String` was told to add `@Event` to `String`, and a duplicate consumer group named
  no group. Both now name a fix that works, with tests. Error blocks wrap at 78 columns, the
  width a code block shows beside the table of contents.
- **Deployment (2026-12-27).** The five pages gained quick starts, configuration, testing,
  coming from, captured errors and related pages; Kubernetes grew from a table to a page that
  explains the probes, the drain, the container and the settings. The image was built and run
  with compose for the page, and `deploy.sh`, kustomize and native-build errors were captured.
  Doing so found two gaps, both fixed with tests: `marlin add deployment` skipped
  `compose.yaml` when the app had a Dockerfile, and a service added later never reached the dev
  overlay's `secrets.env`. The kind quick start wasn't run (no kind on the machine); it
  follows `scripts/deploy-check.sh`.
- **AI and agents (2026-12-27).** The one page split in two: agents inside the app
  (marlin-ai) and coding agents (`marlin mcp`, `AGENTS.md`). The old example didn't compile
  against marlin-ai (`stringParam`, `ToolSet.of` and `args.getString` don't exist); the new one
  follows `examples/support-agent`, which was run offline for the page, with its MCP endpoint
  called and its errors captured. The MCP tool table gained `marlin_package`. The page warns
  that `McpServer.mount` without a guard leaves `/mcp` open, since the app's access rules
  don't cover it.
- **Dev UI screenshots (2026-12-27).** Part 1 shows the Modules section of the new app, part 2
  the SQL section with the `bookmarks` table open. Both come from the Shelf app at those parts'
  commits, run for the page with the tutorial's own requests. They're taken at twice the pixel
  density, without the Dev UI's sidebar, so the text stays readable at the page's width; the
  SQL one links to the full image. The Overview section was left out because it shows request
  times, and the pages make no performance claims.
- **After launch,** more recipes, as pages need them; phase 4 is the generated reference.

## Not doing
- Moving off Docusaurus, or a custom site like NestJS's.
- Copying another project's docs: their structure is a model, the words are Marlin's.
- A blog, until there's someone to keep it current.
- Translations, until readers ask for a language and someone can keep it current.

## Consequences
- Every page moves, so open pull requests that touch `docs-site/docs` need rebasing after phase 1.
  The redirects keep outside links working.
- Search adds one dependency to the docs site. It isn't in the framework or in generated apps.
- New features have a fixed shape for their docs (section 3). A pull request that adds a module
  adds its page in the right section.
- The generated reference pages tie the CLI and the framework to the docs build: changing a
  command or a config key without regenerating the page fails CI.
