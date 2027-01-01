import React, {useEffect, useRef, useState} from 'react';
import Layout from '@theme/Layout';
import Head from '@docusaurus/Head';
import CodeBlock from '@theme/CodeBlock';
import useBaseUrl from '@docusaurus/useBaseUrl';
import useDocusaurusContext from '@docusaurus/useDocusaurusContext';
import {usePrismTheme} from '@docusaurus/theme-common';
import {Highlight} from 'prism-react-renderer';
import Marlin, {MarlinShape} from '../components/landing/Marlin';
import Ocean from '../components/landing/Ocean';
import DepthGauge from '../components/landing/DepthGauge';
import styles from './index.module.css';

// Everything shown on this page is real: the session, the files and the error were captured from
// `marlin new shop`, `marlin add postgres` and `marlin g res orders` with marlin 0.1.0. The wiring
// is shortened from the generated file, and says so.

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
public List<ModuleWiring> imports() {
    return List.of(new DatabaseModule_Wiring());
}

@Override
public void wire(Container c, MarlinApp app) {
    var ordersRepository = c.provide(OrdersRepository.class,
        () -> new OrdersRepository_Impl(c.get(Db.class)));
    var ordersService = c.provide(OrdersService.class,
        () -> new OrdersService(ordersRepository));
    var ordersController = c.provide(OrdersController.class,
        () -> new OrdersController(ordersService));

    // GET /orders/{id} -> OrdersController.findOne (public)
    app.route(HttpMethod.GET, "/orders/{id}", List.of(), ctx -> {
        var result = ordersController.findOne(
            ctx.pathParam("id", UUID.class));
        ctx.json(result);
    }, "…OrdersController#findOne");
}`;

// Each part of the module, the lines it's on, and the lines of wiring the build writes for it.
const parts = [
  {
    id: 'imports',
    module: [1],
    wiring: [0, 1, 2, 3, 8],
    text: 'DatabaseModule’s wiring comes in first, so c.get(Db.class) finds the database it provides.',
  },
  {
    id: 'providers',
    module: [3, 4],
    wiring: [7, 8, 9, 10],
    text: 'Each provider becomes one call to its constructor, in the order they need each other: the repository, then the service that takes it.',
  },
  {
    id: 'controllers',
    module: [2],
    wiring: [11, 12, 14, 15, 16, 17, 18, 19],
    text: 'The controller is built the same way, and each route calls its method directly, with the path parameter already a UUID.',
  },
  {
    id: 'exports',
    module: [5],
    wiring: [],
    text: 'Checked when you compile: a module that imports OrdersModule may inject OrdersService, and nothing else. No code runs for it.',
  },
];

const buildError = `OrdersController.java:31: error: GET /orders (OrdersController.findAll) doesn't say
who may call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...)
or @Permission(...) to the method or to OrdersController, or @Authenticated to the root
module to make signed-in callers the app's default.`;

const refused = [
  'A route that doesn’t say who may call it',
  'A provider nobody provides, or a cycle between them',
  'A config key the app doesn’t declare',
  'A path parameter the method doesn’t take',
  'A query naming a column your migrations don’t create',
];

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

const GITHUB = 'https://github.com/blackmarlin-dev/black-marlin';

function useReducedMotion() {
  const [reduced, setReduced] = useState(true);
  useEffect(() => {
    const query = window.matchMedia('(prefers-reduced-motion: reduce)');
    setReduced(query.matches);
    const change = () => setReduced(query.matches);
    query.addEventListener('change', change);
    return () => query.removeEventListener('change', change);
  }, []);
  return reduced;
}

// For an element that plays each time it comes into view: `enter` runs when at least `share` of
// it is on screen, and `leave` when it's gone again, ready for the next time. The page renders
// the final state, which is what readers who prefer less motion keep.
function useInView(ref, enter, leave, share = 0.5) {
  useEffect(() => {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches || !('IntersectionObserver' in window)) {
      return undefined;
    }
    const node = ref.current;
    let inside = false;
    const observer = new IntersectionObserver(([entry]) => {
      if (!inside && entry.intersectionRatio >= share) {
        inside = true;
        enter(node);
      } else if (inside && !entry.isIntersecting) {
        inside = false;
        leave(node);
      } else if (!inside && !entry.isIntersecting) {
        leave(node);
      }
    }, {threshold: [0, share]});
    observer.observe(node);
    return () => observer.disconnect();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
}

// The docs are their own site (docs.blackmarlin.dev); links to them open in the same tab.
function Doc({to, ...props}) {
  const {siteConfig} = useDocusaurusContext();
  return <a href={siteConfig.customFields.docsUrl + to} {...props} />;
}

function Depth({metres, children, id}) {
  return (
    <p className={styles.depth} data-metres={metres}>
      <span className={styles.depthValue}>{metres} m</span>
      <span className={styles.depthRule} aria-hidden="true" />
      <span id={id}>{children}</span>
    </p>
  );
}

// The main call to action. Pressing it sends a ripple out from where it was pressed.
function Primary({to, children}) {
  const ripple = (event) => {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      return;
    }
    const link = event.currentTarget;
    const box = link.getBoundingClientRect();
    const size = Math.max(box.width, box.height) * 2;
    const wave = document.createElement('span');
    wave.className = styles.ripple;
    wave.style.width = `${size}px`;
    wave.style.height = `${size}px`;
    wave.style.left = `${event.clientX - box.left - size / 2}px`;
    wave.style.top = `${event.clientY - box.top - size / 2}px`;
    link.appendChild(wave);
    wave.animate(
      [{transform: 'scale(0.1)', opacity: 0.45}, {transform: 'scale(1)', opacity: 0}],
      {duration: 600, easing: 'cubic-bezier(0.2, 0, 0, 1)'},
    ).finished.then(() => wave.remove(), () => wave.remove());
  };
  return (
    <Doc className={styles.primary} to={to} onPointerDown={ripple}>
      {children}
      <span className={styles.primaryArrow} aria-hidden="true">→</span>
    </Doc>
  );
}

const installCommand = 'brew install blackmarlin-dev/tap/marlin';

function Install() {
  const [copied, setCopied] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(installCommand);
      setCopied(true);
      window.dispatchEvent(new Event('marlin:leap'));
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

const Hero = React.forwardRef(function Hero(props, ref) {
  return (
    <header ref={ref} className={styles.hero}>
      <div className={styles.light} aria-hidden="true" />
      <div className={`container ${styles.heroGrid}`}>
        <div className={styles.heroCopy}>
          <p className={styles.kicker}>Java 25 · Open source · Apache 2.0</p>
          <h1 className={styles.heroTitle}>Java backends with wiring you can read</h1>
          <p className={styles.heroLead}>
            Modules, controllers and providers in the NestJS style. The compiler writes the wiring as
            plain Java, the build refuses mistakes before they ship, and the <code>marlin</code> CLI
            knows every route and module in your app.
          </p>
          <div className={styles.heroActions}>
            <Primary to="/introduction/getting-started">Get started</Primary>
            <Doc className={styles.secondary} to="/">What is Black Marlin?</Doc>
          </div>
          <Install />
          <p className={styles.installMore}>
            Or with <Doc to="/introduction/getting-started#install-the-cli">curl or cargo</Doc>.
          </p>
        </div>
        <div className={styles.heroArt}>
          <Marlin />
        </div>
      </div>
      <svg className={styles.surface} viewBox="0 0 1440 80" preserveAspectRatio="none" aria-hidden="true" focusable="false">
        <path d="M0 40 C240 10 480 70 720 40 C960 10 1200 70 1440 40 C1680 10 1920 70 2160 40" />
      </svg>
    </header>
  );
});

// One pane of code, with the lines of the active part lit and the rest dimmed.
// With `stagger`, the lit lines light one after another, the way the build writes them.
function Pane({title, source, lines, onLine, lineParts, note, stagger}) {
  const theme = usePrismTheme();
  const lit = new Set(lines);
  const order = new Map([...lines].sort((a, b) => a - b).map((line, i) => [line, i]));
  return (
    <figure className={`${styles.pane} ${stagger ? styles.stagger : ''}`}>
      <figcaption className={styles.paneTitle}>
        <span>{title}</span>
        {note && <span className={styles.paneNote}>{note}</span>}
      </figcaption>
      <Highlight theme={theme} code={source} language="java">
        {({tokens, getLineProps, getTokenProps}) => (
          <pre className={styles.paneCode} style={{background: 'transparent'}}>
            {tokens.map((line, i) => {
              const {className, ...rest} = getLineProps({line});
              const part = lineParts?.[i];
              const state = lines.length === 0 ? '' : lit.has(i) ? styles.lit : styles.dim;
              return (
                <div
                  key={i}
                  {...rest}
                  style={{...rest.style, '--i': order.get(i) ?? 0}}
                  className={`${className} ${styles.line} ${state} ${part ? styles.linked : ''}`}
                  onMouseEnter={part && onLine ? () => onLine(part) : undefined}>
                  {line.map((token, j) => <span key={j} {...getTokenProps({token})} />)}
                  {'\n'}
                </div>
              );
            })}
          </pre>
        )}
      </Highlight>
    </figure>
  );
}

function WiringExplorer() {
  const reduced = useReducedMotion();
  const [active, setActive] = useState('providers');
  const [touched, setTouched] = useState(false);
  const [visible, setVisible] = useState(false);
  const box = useRef(null);

  // Steps through the parts while it's on screen, until the reader picks one.
  useEffect(() => {
    if (!('IntersectionObserver' in window)) {
      return undefined;
    }
    const observer = new IntersectionObserver(([entry]) => {
      setVisible(entry.isIntersecting);
      if (!entry.isIntersecting) {
        setTouched(false); // back to stepping through the parts next time it's on screen
      }
    }, {threshold: 0.35});
    observer.observe(box.current);
    return () => observer.disconnect();
  }, []);
  useEffect(() => {
    if (reduced || touched || !visible) {
      return undefined;
    }
    const timer = setInterval(() => {
      setActive((id) => parts[(parts.findIndex((p) => p.id === id) + 1) % parts.length].id);
    }, 4200);
    return () => clearInterval(timer);
  }, [reduced, touched, visible]);

  const pick = (id) => {
    setTouched(true);
    setActive(id);
  };
  const part = parts.find((p) => p.id === active);
  const lineParts = {};
  parts.forEach((p) => p.module.forEach((line) => { lineParts[line] = p.id; }));

  return (
    <div ref={box} className={`${styles.explorer} ${styles.reveal}`}>
      <div className={styles.explorerBar} role="group" aria-label="Parts of the module">
        {parts.map((p) => (
          <button
            key={p.id}
            type="button"
            className={styles.partButton}
            aria-pressed={p.id === active}
            onClick={() => pick(p.id)}>
            {p.id}
          </button>
        ))}
      </div>
      <div className={styles.panes}>
        <Pane
          title="orders/OrdersModule.java"
          note="you write"
          source={moduleSource}
          lines={part.module}
          lineParts={lineParts}
          onLine={pick}
        />
        <svg className={styles.arrow} viewBox="0 0 48 16" aria-hidden="true" focusable="false">
          <path d="M3 8 H42 M35 2 L43 8 L35 14" />
          <circle key={active} className={styles.pulse} cx="3" cy="8" r="3" />
        </svg>
        <Pane
          title="OrdersModule_Wiring.java"
          note="the build writes"
          source={wiringSource}
          lines={part.wiring.length ? part.wiring : [-1]}
          stagger
        />
      </div>
      <p className={styles.explain} aria-live="polite">
        <code className={styles.explainPart}>{part.id}</code>
        <span>{part.text}</span>
      </p>
      <p className={styles.shortened}>
        Shortened from the generated file: package names are left out, and so is the audit wrapper around the
        repository.
      </p>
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

// The build's error, which strikes each time it comes into view.
function BuildError() {
  const panel = useRef(null);
  useInView(
    panel,
    (node) => { node.dataset.state = 'struck'; },
    (node) => { node.dataset.state = 'waiting'; },
  );
  return (
    <div ref={panel} className={`${styles.errorPanel} ${styles.reveal}`}>
      <CodeBlock language="text" title="./gradlew build">{buildError}</CodeBlock>
    </div>
  );
}

// A number that counts up from zero each time it comes into view. Screen readers get the number
// itself.
function CountUp({value}) {
  const [shown, setShown] = useState(value);
  const box = useRef(null);
  const frame = useRef(0);
  useInView(box, () => {
    cancelAnimationFrame(frame.current);
    const start = performance.now();
    const tick = (now) => {
      const t = Math.min((now - start) / 1400, 1);
      setShown(Math.round(value * (1 - (1 - t) ** 4)));
      frame.current = t < 1 ? requestAnimationFrame(tick) : 0;
    };
    frame.current = requestAnimationFrame(tick);
  }, () => {
    cancelAnimationFrame(frame.current);
    setShown(0);
  });
  useEffect(() => () => cancelAnimationFrame(frame.current), []);
  return (
    <span ref={box}>
      <span aria-hidden="true">{shown}</span>
      <span className={styles.srOnly}>{value}</span>
    </span>
  );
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

  // Plays each time the terminal comes into view; out of view it shows the whole session again.
  useInView(body, play, skip, 0.4);
  useEffect(() => () => clearTimeout(timer.current), []);

  useEffect(() => {
    if (!playing) {
      return undefined;
    }
    const [next, delay] = nextFrame(frame);
    timer.current = setTimeout(() => setFrame(next), delay);
    return () => clearTimeout(timer.current);
  }, [frame, playing]);

  return (
    <figure className={`${styles.terminal} ${styles.reveal}`}>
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
  const {siteConfig} = useDocusaurusContext();
  const decisions = siteConfig.customFields.adrCount;
  const hero = useRef(null);
  return (
    <Layout
      title="A Java 25 framework with wiring you can read"
      description="Black Marlin: NestJS-style modules for Java 25, wiring the compiler writes as plain Java, and a CLI that knows your app."
      wrapperClassName={styles.page}>
      <Head>
        <html className="marlin-landing" />
      </Head>
      <Ocean surface={hero} />
      <DepthGauge />
      <Hero ref={hero} />

      <main className={styles.main}>
        <section className={styles.section} aria-labelledby="wiring">
          <div className="container">
            <Depth metres={20}>The wiring</Depth>
            <div className={`${styles.head} ${styles.reveal}`}>
              <h2 id="wiring">You write the module. The build writes the wiring.</h2>
              <p>
                An annotation processor turns each module into a class of plain Java when you compile: who gets
                which dependency, and which route calls which method. Nothing is scanned or proxied at runtime,
                so you can read the wiring, search it and step into it with a debugger.
              </p>
            </div>
            <WiringExplorer />
            <p className={styles.more}>
              <Doc to="/fundamentals/compile-time-wiring">How compile-time wiring works</Doc>
            </p>
          </div>
        </section>

        <section className={styles.section} aria-labelledby="build">
          <div className={`container ${styles.split} ${styles.splitBuild}`}>
            <div className={styles.reveal}>
              <Depth metres={45}>The build</Depth>
              <h2 id="build" className={styles.splitTitle}>Mistakes fail the build, with the fix</h2>
              <p className={styles.splitText}>
                Routes are denied by default, so a route that doesn&apos;t say who may call it never compiles.
                Every message names the change that fixes it. The build also refuses:
              </p>
              <ul className={styles.refused}>
                {refused.map((item) => <li key={item}>{item}</li>)}
              </ul>
              <p className={styles.more}>
                <Doc to="/security/access-rules">Authorization and the checks the build runs</Doc>
              </p>
            </div>
            <BuildError />
          </div>
        </section>

        <section className={styles.section} aria-labelledby="cli">
          <div className={`container ${styles.split} ${styles.splitReverse}`}>
            <Terminal />
            <div className={styles.reveal}>
              <Depth metres={80}>The CLI</Depth>
              <h2 id="cli" className={styles.splitTitle}>A CLI that knows your app</h2>
              <p className={styles.splitText}>
                <code>marlin</code> creates the app, generates resources in your layout, and reads what the build
                recorded: every route with who may call it, every module and what it provides. It runs the app in
                dev mode, syncs the schema, writes the TypeScript client and the deployment.
              </p>
              <p className={styles.more}>
                <Doc to="/cli/overview">Every command in the CLI</Doc>
              </p>
            </div>
          </div>
        </section>

        <section className={styles.section} aria-labelledby="dev-ui">
          <div className="container">
            <Depth metres={120}>While it runs</Depth>
            <div className={`${styles.head} ${styles.reveal}`}>
              <h2 id="dev-ui">Your app, explained while it runs</h2>
              <p>
                In development, the Dev UI at <code>/_marlin</code> shows what the build recorded: every route and
                who may call it, the modules and what each provides, the SQL each request ran with loops marked,
                logs, health and typed config.
              </p>
            </div>
            <figure className={`${styles.screenshot} ${styles.reveal}`}>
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

        <section className={styles.section} aria-labelledby="batteries">
          <div className="container">
            <Depth metres={200}>Batteries</Depth>
            <div className={`${styles.head} ${styles.reveal}`}>
              <h2 id="batteries">One command for each capability</h2>
              <p>
                <code>marlin add</code> adds the module, its config keys and the code to start from, and{' '}
                <code>marlin remove</code> takes them out again. These are some of them.
              </p>
            </div>
            <div className={styles.batteries}>
              {batteries.map((b) => (
                <div key={b.group} className={styles.reveal}>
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
          </div>
        </section>

        <section className={styles.section} aria-labelledby="open">
          <div className="container">
            <Depth metres={400}>In the open</Depth>
            <h2 id="open" className={`${styles.openTitle} ${styles.reveal}`}>Open source, decided in the open</h2>
            <dl className={`${styles.facts} ${styles.reveal}`}>
              <div>
                <dt><CountUp value={decisions} /></dt>
                <dd>decisions written down before the code, each one open to question</dd>
              </div>
              <div>
                <dt>0</dt>
                <dd>class-path scans, reflection or proxies in the wiring</dd>
              </div>
              <div>
                <dt>Java 25</dt>
                <dd>final features only, no preview APIs</dd>
              </div>
              <div>
                <dt>Apache 2.0</dt>
                <dd>free to use, change and ship, for any project</dd>
              </div>
            </dl>
            <ul className={styles.openLinks}>
              <li><a href={GITHUB}>The code on GitHub</a></li>
              <li><a href={`${GITHUB}/tree/main/docs/adr`}>The decisions behind each feature</a></li>
              <li><a href={`${GITHUB}/blob/main/CONTRIBUTING.md`}>How to contribute</a></li>
              <li><Doc to="/project/roadmap">The roadmap</Doc></li>
              <li><Doc to="/project/companies">Black Marlin for companies</Doc></li>
            </ul>
          </div>
        </section>

        <section className={styles.final} aria-labelledby="start">
          <svg className={styles.finalFish} viewBox="10 8 194 80" aria-hidden="true" focusable="false">
            <MarlinShape />
          </svg>
          <div className="container">
            <h2 id="start" className={styles.finalTitle}>Start with one command</h2>
            <p className={styles.finalText}>Install the CLI, create an app and run it in a few minutes.</p>
            <div className={styles.finalActions}>
              <Install />
              <Primary to="/introduction/getting-started">Get started</Primary>
            </div>
          </div>
        </section>
      </main>
    </Layout>
  );
}
