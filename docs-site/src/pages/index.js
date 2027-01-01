import React, {useEffect, useRef, useState} from 'react';
import Layout from '@theme/Layout';
import Link from '@docusaurus/Link';
import CodeBlock from '@theme/CodeBlock';
import useBaseUrl from '@docusaurus/useBaseUrl';
import useDocusaurusContext from '@docusaurus/useDocusaurusContext';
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
    ['postgres', 'Repositories generated as plain JDBC', '/data/repositories'],
    ['mongo', 'Documents and generated codecs', '/data/mongodb'],
    ['redis', 'One shared store for every instance', '/data/redis'],
  ]},
  {group: 'Security', items: [
    ['security', 'JWT, identity providers and API keys', '/security/sign-in'],
    ['accounts', 'Users, passwords, tokens and sessions', '/security/accounts'],
    ['mfa', 'MFA with authenticator apps, recovery codes, step-up', '/security/second-factors'],
  ]},
  {group: 'Messaging', items: [
    ['kafka', 'Events as records, consumers checked at build', '/microservices/kafka'],
    ['grpc', 'Services from .proto files, checked at build', '/microservices/grpc'],
    ['webhooks', 'Signed and retried out, verified in', '/techniques/webhooks'],
  ]},
  {group: 'Shipping', items: [
    ['docker', 'A Dockerfile with a trained AOT cache', '/deployment/docker'],
    ['deployment', 'A pipeline with an environment per branch', '/deployment/pipelines'],
    ['native', 'A native executable with GraalVM', '/deployment/native-and-aot'],
  ]},
];

// The docs are their own site (docs.blackmarlin.dev); links to them open in the same tab.
function Doc({to, ...props}) {
  const {siteConfig} = useDocusaurusContext();
  return <a href={siteConfig.customFields.docsUrl + to} {...props} />;
}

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

// The session's frames: how much of each command is typed, and how many of its lines are shown.
const FULL = {step: session.length, chars: 0, lines: 0};
const TYPE_MS = 45;
const LINE_MS = 70;
const PAUSE_MS = 550;

function nextFrame({step, chars, lines}) {
  const current = session[step];
  if (chars < current.cmd.length) {
    return [{step, chars: chars + 1, lines}, TYPE_MS];
  }
  if (lines < current.out.length) {
    return [{step, chars, lines: lines + 1}, lines === 0 ? PAUSE_MS / 2 : LINE_MS];
  }
  return [step + 1 < session.length ? {step: step + 1, chars: 0, lines: 0} : FULL, PAUSE_MS];
}

function Terminal() {
  // Rendered whole first, so readers without JavaScript (and the first paint) get every line.
  const [frame, setFrame] = useState(FULL);
  const [height, setHeight] = useState(undefined);
  const body = useRef(null);
  const timer = useRef(null);
  const playing = frame.step < session.length;

  const play = () => {
    clearTimeout(timer.current);
    setHeight(body.current?.offsetHeight); // keep the box its full size while lines appear
    setFrame({step: 0, chars: 0, lines: 0});
  };
  const skip = () => {
    clearTimeout(timer.current);
    setFrame(FULL);
  };

  // Plays once when the terminal first comes into view, unless the reader prefers less motion.
  useEffect(() => {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches || !('IntersectionObserver' in window)) {
      return undefined;
    }
    const observer = new IntersectionObserver((entries) => {
      if (entries.some((e) => e.isIntersecting)) {
        observer.disconnect();
        play();
      }
    }, {threshold: 0.4});
    observer.observe(body.current);
    return () => {
      observer.disconnect();
      clearTimeout(timer.current);
    };
  }, []);

  useEffect(() => {
    if (!playing) {
      return undefined;
    }
    const [next, delay] = nextFrame(frame);
    timer.current = setTimeout(() => setFrame(next), delay);
    return () => clearTimeout(timer.current);
  }, [frame, playing]);

  return (
    <figure className={styles.terminal}>
      <figcaption className={styles.terminalBar}>
        <span className={styles.terminalTitle}>Terminal</span>
        <button type="button" className={styles.terminalButton} onClick={playing ? skip : play}>
          {playing ? 'Skip' : 'Replay'}
        </button>
      </figcaption>
      <pre ref={body} className={styles.terminalBody} style={playing ? {height} : undefined} aria-hidden="true">
        {session.map((step, i) => {
          if (i > frame.step) {
            return null;
          }
          const current = i === frame.step;
          const typed = current ? step.cmd.slice(0, frame.chars) : step.cmd;
          const shown = current ? step.out.slice(0, frame.lines) : step.out;
          const typing = current && frame.chars < step.cmd.length;
          return (
            <React.Fragment key={step.cmd}>
              <span className={styles.prompt}>$ </span>
              <span className={styles.command}>{typed}</span>
              {typing && <span className={styles.caret} />}
              {'\n'}
              {shown.map((line) => (
                <span key={line} className={styles.output}>{line}{'\n'}</span>
              ))}
              {!current && '\n'}
            </React.Fragment>
          );
        })}
      </pre>
      <div className={styles.srOnly}>
        A terminal session:{' '}
        {session.map((step) => `${step.cmd}, which prints: ${step.out.join('; ')}.`).join(' ')}
      </div>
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
              <Doc className={`button button--lg ${styles.primary}`} to="/introduction/getting-started">Get started</Doc>
              <Doc className={styles.secondary} to="/">What is Black Marlin?</Doc>
            </div>
            <Install />
            <p className={styles.installMore}>
              Or with <Doc to="/introduction/getting-started#install-the-cli">curl or cargo</Doc>.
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
              <Doc to="/fundamentals/compile-time-wiring">How compile-time wiring works</Doc>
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
              <Doc to="/security/access-rules">Authorization and the checks the build runs</Doc>
            </p>
          </div>
        </section>

        <section className={styles.section} aria-labelledby="dev-ui">
          <div className="container">
            <div className={styles.sectionHead}>
              <h2 id="dev-ui">Your app, explained while it runs</h2>
              <p>
                In development, the Dev UI at <code>/_marlin</code> shows what the build recorded: every route and
                who may call it, the modules and what each provides, the SQL each request ran with loops
                marked, logs, health and typed config.
              </p>
            </div>
            <figure className={styles.screenshot}>
              <img
                src={useBaseUrl('img/dev-ui-routes.webp')}
                width="1200"
                height="603"
                loading="lazy"
                decoding="async"
                alt="The Dev UI's Routes view for a shop app: each route with its handler and who may call it, from public and signed in to role ADMIN, or roles ADMIN or SUPPORT."
              />
            </figure>
            <p className={styles.more}>
              <Doc to="/fundamentals/dev-mode">What the Dev UI shows</Doc>
            </p>
          </div>
        </section>

        <section className={`${styles.section} ${styles.sectionAlt}`} aria-labelledby="batteries">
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
                        <Doc to={to} className={styles.battery}>
                          <code>marlin add {name}</code>
                          <span>{text}</span>
                        </Doc>
                      </li>
                    ))}
                  </ul>
                </div>
              ))}
            </div>
            <p className={styles.more}>
              <Doc to="/cli/overview">Every command in the CLI</Doc>
            </p>
          </div>
        </section>

        <section className={styles.section} aria-labelledby="open">
          <div className={`container ${styles.open}`}>
            <div>
              <h2 id="open">Open source, decided in the open</h2>
              <p>
                Black Marlin is Apache 2.0. Every feature starts as a written decision you can read and
                question before it&apos;s built, and the roadmap says what comes next.
              </p>
            </div>
            <ul className={styles.openLinks}>
              <li><Link to="https://github.com/blackmarlin-dev/black-marlin">The code on GitHub</Link></li>
              <li><Link to="https://github.com/blackmarlin-dev/black-marlin/tree/main/docs/adr">The decisions behind each feature</Link></li>
              <li><Link to="https://github.com/blackmarlin-dev/black-marlin/blob/main/CONTRIBUTING.md">How to contribute</Link></li>
              <li><Doc to="/project/roadmap">The roadmap</Doc></li>
              <li><Doc to="/project/companies">Black Marlin for companies</Doc></li>
            </ul>
          </div>
        </section>

        <section className={`${styles.section} ${styles.sectionAlt}`} aria-labelledby="next">
          <div className="container">
            <h2 id="next" className={styles.nextTitle}>Where to start</h2>
            <ul className={styles.next}>
              <li>
                <Doc to="/introduction/getting-started">Getting started</Doc>
                <span>Install the CLI, create an app and run it.</span>
              </li>
              <li>
                <Doc to="/overview/controllers">Overview</Doc>
                <span>Controllers, providers, modules and the rest every app uses.</span>
              </li>
              <li>
                <Doc to="/fundamentals/compile-time-wiring">Fundamentals</Doc>
                <span>How Marlin works underneath, and the choices it makes.</span>
              </li>
            </ul>
          </div>
        </section>
      </main>
    </Layout>
  );
}
