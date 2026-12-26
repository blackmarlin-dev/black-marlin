import React, {useState} from 'react';
import Layout from '@theme/Layout';
import Link from '@docusaurus/Link';
import CodeBlock from '@theme/CodeBlock';
import useBaseUrl from '@docusaurus/useBaseUrl';
import styles from './index.module.css';

// Everything shown on this page is real: the session, the files and the error were captured from
// `marlin new shop`, `marlin add postgres` and `marlin g res orders` with marlin 0.1.0.

const session = [
  {cmd: 'marlin new shop', out: ['Created shop in shop', '  Style:     modules (NestJS style)', '  Server:    helidon (Helidon WebServer)', '  Features:  openapi, dev-ui']},
  {cmd: 'marlin add postgres', out: ['Updated build.gradle.kts', 'Updated src/main/resources/application.yml']},
  {cmd: 'marlin g res orders', out: ['Created src/main/java/…/orders/OrdersModule.java', 'Created src/main/java/…/orders/controller/OrdersController.java', '…and the entity, requests, repository, service, test and migration']},
  {cmd: 'marlin routes', out: [
    'METHOD  PATH          ACCESS  HANDLER',
    'GET     /orders       PUBLIC  OrdersController.findAll',
    'GET     /orders/{id}  PUBLIC  OrdersController.findOne',
    'POST    /orders       PUBLIC  OrdersController.create',
    'PUT     /orders/{id}  PUBLIC  OrdersController.update',
    'DELETE  /orders/{id}  PUBLIC  OrdersController.delete',
  ]},
];

const moduleSource = `@Module(
    imports = DatabaseModule.class,
    controllers = OrdersController.class,
    providers = {OrdersService.class,
                 OrdersRepository.class},
    exports = OrdersService.class
)
public final class OrdersModule {
}`;

const wiringSource = `@Override
public void wire(Container c, MarlinApp app) {
    var ordersRepository = c.provide(OrdersRepository.class,
        () -> new OrdersRepository_Impl(c.get(Db.class)));
    var ordersService = c.provide(OrdersService.class,
        () -> new OrdersService(ordersRepository));
    var ordersController = c.provide(OrdersController.class,
        () -> new OrdersController(ordersService));

    // GET /orders/{id} -> OrdersController.findOne (public)
    app.route(HttpMethod.GET, "/orders/{id}", List.of(), ctx -> {
        var result = ordersController.findOne(ctx.pathParam("id", UUID.class));
        ctx.json(result);
    }, "com.example.shop.orders.controller.OrdersController#findOne");
}`;

const buildError = `OrdersController.java:31: error: GET /orders (OrdersController.findAll) doesn't say
who may call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...)
or @Permission(...) to the method or to OrdersController, or @Authenticated to the root
module to make signed-in callers the app's default.`;

const batteries = [
  {group: 'Data', items: [
    ['postgres', 'Repositories generated as plain JDBC', '/docs/data/repositories'],
    ['mongo', 'Documents and generated codecs', '/docs/data/mongodb'],
    ['redis', 'One shared store for every instance', '/docs/data/redis'],
  ]},
  {group: 'Security', items: [
    ['security', 'JWT, identity providers and API keys', '/docs/security/sign-in'],
    ['accounts', 'Users, passwords, tokens and sessions', '/docs/security/accounts'],
    ['mfa', 'MFA with authenticator apps, recovery codes, step-up', '/docs/security/second-factors'],
  ]},
  {group: 'Messaging', items: [
    ['kafka', 'Events as records, consumers checked at build', '/docs/microservices/kafka'],
    ['grpc', 'Services from .proto files, checked at build', '/docs/microservices/grpc'],
    ['webhooks', 'Signed and retried out, verified in', '/docs/techniques/webhooks'],
  ]},
  {group: 'Shipping', items: [
    ['docker', 'A Dockerfile with a trained AOT cache', '/docs/deployment/docker'],
    ['deployment', 'A pipeline with an environment per branch', '/docs/deployment/pipelines'],
    ['native', 'A native executable with GraalVM', '/docs/deployment/native-and-aot'],
  ]},
];

const installCommand = 'brew install blackmarlin-dev/tap/marlin';

function Install() {
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(installCommand);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopied(false);
    }
  };
  return (
    <div className={styles.install}>
      <code className={styles.installCommand}>
        <span className={styles.prompt} aria-hidden="true">$ </span>{installCommand}
      </code>
      <button type="button" className={styles.copy} onClick={copy} aria-label="Copy the install command">
        {copied ? 'Copied' : 'Copy'}
      </button>
      <span className={styles.srOnly} aria-live="polite">{copied ? 'Install command copied' : ''}</span>
    </div>
  );
}

function Terminal() {
  return (
    <figure className={styles.terminal}>
      <figcaption className={styles.terminalBar}>
        <span className={styles.terminalTitle}>Terminal</span>
      </figcaption>
      <pre className={styles.terminalBody} aria-label="A terminal session: creating an app, adding Postgres, generating a resource and listing its routes">
        {session.map((step) => (
          <React.Fragment key={step.cmd}>
            <span className={styles.prompt} aria-hidden="true">$ </span>
            <span className={styles.command}>{step.cmd}</span>
            {'\n'}
            {step.out.map((line) => (
              <span key={line} className={styles.output}>{line}{'\n'}</span>
            ))}
            {'\n'}
          </React.Fragment>
        ))}
      </pre>
    </figure>
  );
}

export default function Home() {
  return (
    <Layout
      title="A Java 25 framework with wiring you can read"
      description="Black Marlin: NestJS-style modules for Java 25, wiring the compiler writes as plain Java, and a CLI that knows your app.">
      <header className={styles.hero}>
        <div className={`container ${styles.heroGrid}`}>
          <div className={styles.heroCopy}>
            <img className={styles.heroLogo} src={useBaseUrl('img/marlin-leap-dark.svg')} alt="" width="120" height="79" />
            <h1 className={styles.heroTitle}>Java backends with wiring you can read</h1>
            <p className={styles.heroLead}>
              Black Marlin is a Java 25 framework in the NestJS style: modules, controllers and providers. The
              compiler writes the wiring as plain Java, the build refuses mistakes before they ship, and
              the <code>marlin</code> CLI knows every route and module in your app.
            </p>
            <div className={styles.heroActions}>
              <Link className={`button button--lg ${styles.primary}`} to="/docs/introduction/getting-started">Get started</Link>
              <Link className={styles.secondary} to="/docs/">What is Black Marlin?</Link>
            </div>
            <Install />
            <p className={styles.installMore}>
              Or with <Link to="/docs/introduction/getting-started#install-the-cli">curl or cargo</Link>.
            </p>
          </div>
          <Terminal />
        </div>
      </header>

      <main>
        <section className={styles.section} aria-labelledby="wiring">
          <div className="container">
            <div className={styles.sectionHead}>
              <h2 id="wiring">You write the module. The build writes the wiring.</h2>
              <p>
                An annotation processor turns each module into a class of plain Java when you compile: who
                gets which dependency, and which route calls which method. Nothing is scanned or proxied
                at runtime, so you can read the wiring, search it and step into it with a debugger.
              </p>
            </div>
            <div className={styles.pair}>
              <CodeBlock language="java" title="orders/OrdersModule.java">{moduleSource}</CodeBlock>
              <CodeBlock language="java" title="build/generated/…/OrdersModule_Wiring.java">{wiringSource}</CodeBlock>
            </div>
            <p className={styles.more}>
              <Link to="/docs/fundamentals/compile-time-wiring">How compile-time wiring works</Link>
            </p>
          </div>
        </section>

        <section className={`${styles.section} ${styles.sectionAlt}`} aria-labelledby="build">
          <div className="container">
            <div className={styles.sectionHead}>
              <h2 id="build">Mistakes fail the build, with the fix</h2>
              <p>
                Routes are denied by default, so a route that doesn&apos;t say who may call it never compiles.
                Missing providers, dependency cycles, unknown config keys and invalid route parameters fail
                the same way, and every message names the change that fixes it.
              </p>
            </div>
            <CodeBlock language="text" title="./gradlew build">{buildError}</CodeBlock>
            <p className={styles.more}>
              <Link to="/docs/security/access-rules">Authorization and the checks the build runs</Link>
            </p>
          </div>
        </section>

        <section className={styles.section} aria-labelledby="batteries">
          <div className="container">
            <div className={styles.sectionHead}>
              <h2 id="batteries">One command for each capability</h2>
              <p>
                <code>marlin add</code> adds the module, its config keys and the code to start from, and{' '}
                <code>marlin remove</code> takes them out again. These are some of them.
              </p>
            </div>
            <div className={styles.batteries}>
              {batteries.map((b) => (
                <div key={b.group}>
                  <h3 className={styles.batteryGroup}>{b.group}</h3>
                  <ul className={styles.batteryList}>
                    {b.items.map(([name, text, to]) => (
                      <li key={name}>
                        <Link to={to} className={styles.battery}>
                          <code>marlin add {name}</code>
                          <span>{text}</span>
                        </Link>
                      </li>
                    ))}
                  </ul>
                </div>
              ))}
            </div>
            <p className={styles.more}>
              <Link to="/docs/cli/overview">Every command in the CLI</Link>
            </p>
          </div>
        </section>

        <section className={`${styles.section} ${styles.sectionAlt}`} aria-labelledby="next">
          <div className="container">
            <h2 id="next" className={styles.nextTitle}>Where to start</h2>
            <ul className={styles.next}>
              <li>
                <Link to="/docs/introduction/getting-started">Getting started</Link>
                <span>Install the CLI, create an app and run it.</span>
              </li>
              <li>
                <Link to="/docs/overview/controllers">Overview</Link>
                <span>Controllers, providers, modules and the rest every app uses.</span>
              </li>
              <li>
                <Link to="/docs/fundamentals/compile-time-wiring">Fundamentals</Link>
                <span>How Marlin works underneath, and the choices it makes.</span>
              </li>
            </ul>
          </div>
        </section>
      </main>
    </Layout>
  );
}
