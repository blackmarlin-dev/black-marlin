import React, {useEffect, useRef, useState} from 'react';
import Layout from '@theme/Layout';
import Head from '@docusaurus/Head';
import useDocusaurusContext from '@docusaurus/useDocusaurusContext';
import {usePrismTheme} from '@docusaurus/theme-common';
import {Highlight} from 'prism-react-renderer';
import Marlin, {MarlinShape} from '../components/landing/Marlin';
import Ocean from '../components/landing/Ocean';
import DepthGauge from '../components/landing/DepthGauge';
import {Browser, Checks, Chips, Cmd, Code, Next, Pair, Routes, Schedules, Screens, TourMap} from '../components/landing/Tour';
import styles from './index.module.css';

// Everything shown on this page is real and in Black Marlin 0.1.0, unless it's marked "next
// release": the commands, the code (checked against the docs and the 0.1.0 source), the build
// and test messages (captured from real runs) and the screenshots. The wiring is shortened from
// the generated file, and says so.

// The tour's stops, in order: each one's anchor, the command that adds it and what that gives.
const stops = [
  {id: 'code', cmd: 'marlin new shop', what: 'an API with docs, tests and a Dev UI'},
  {id: 'sign-in', cmd: 'marlin add security accounts', what: 'sign-up, sign-in, sessions'},
  {id: 'real-time', cmd: 'marlin add websockets storage chat', what: 'chat and sockets'},
  {id: 'background', cmd: 'marlin add queue scheduler locks', what: 'background work'},
  {id: 'data', cmd: 'marlin add postgres', what: 'repositories written at build time'},
  {id: 'admin', cmd: 'marlin g admin Ticket Refund', what: 'staff screens', next: true},
  {id: 'frontend', cmd: 'marlin ts-client --react', what: 'a typed React client'},
  {id: 'build', cmd: 'marlin build', what: 'mistakes stop here'},
  {id: 'dev-ui', cmd: 'marlin dev', what: 'your app, explained while it runs'},
  {id: 'batteries', cmd: 'marlin add docker kubernetes', what: 'and the rest, up to shipping'},
];

const accountRoutes = [
  ['POST', '/auth/register', 'An account from email and password'],
  ['POST', '/auth/sign-in', 'Access and refresh tokens'],
  ['POST', '/auth/refresh', 'A new pair for a refresh token'],
  ['POST', '/auth/session', 'A browser session with a CSRF token'],
  ['GET', '/auth/me', 'The signed-in account'],
  ['POST', '/auth/me/password', 'A new password, and every device signed out'],
];

const accessSource = `// then each route says who may call it
@Delete("/{id}")
@Roles({"ADMIN", "SUPPORT"})
public void delete(@Param UUID id) { ... }`;

const socketSource = `@Authenticated
@Socket("/reading-room")
public class ReadingRoomSocket {

    @OnOpen
    public void entered(SocketSession session,
                        @Query("topic") String topic) {
        session.join("topic:" + topic);
    }

    @OnMessage("share")
    public void share(SocketSession session, ShareRequest link) {
        sockets.to(session.rooms()).send("shared", link);
    }
}`;

const schedules = [
  ['@Every(value = "1w", on = {"MON", "THU"}, at = "09:00")', 'Mondays and Thursdays at 09:00', 'in cron: 0 0 9 * * MON,THU'],
  ['@Every(value = "1mo", on = "last", at = "23:00")', 'The last day of every month, at 23:00'],
  ['@Every(value = "1mo", on = "first MON", at = "10:00")', 'The first Monday of every month, at 10:00'],
  ['@Every(value = "3 months", on = "last FRI", at = "18:00")', 'Every quarter, on its last Friday, at 18:00'],
];

const queueSource = `queues.of("imports", ImportJob.class)
    .add(new ImportJob(ownerId, rows));

@Worker("imports")
public void run(ImportJob job) {
    // runs at least once, retried when it fails
}`;

const dataSource = `@Table("customers")
public record Customer(@Id UUID id, String name,
        @Encrypt(searchable = true) String taxId) {}

@Repository
public interface Customers
        extends CrudRepository<Customer, UUID> {
    List<Customer> findByName(String name);
}

customers.select()
    .where(Customer_.name.contains("harbour"))
    .list();`;

const clientSetup = `import { createCache, createClient } from "./api";
import { createHooks } from "./api/react";

const cache = createCache();
export const api = createClient({ baseUrl: "/api", cache });
export const { useQuery, useMutation } = createHooks(cache);`;

const javaRoutes = `@Controller("/orders")
public class OrdersController {

    @Get("/{id}")
    public Order findOne(@Param UUID id) { ... }

    @Put("/{id}")
    public Order update(@Param UUID id,
                        @Body Rename body) { ... }
}`;

const reactCalls = `function OrderPage({ id }: Props) {
  const order = useQuery(api.orders.findOne, { id });

  const rename = useMutation(api.orders.update);
  const save = (name: string) =>
    rename.mutate({ id, body: { name } });

  return <h1>{order.data?.name}</h1>;
}`;

const routeLinks = {
  findOne: {java: [3, 4], tsx: [1]},
  update: {java: [6, 7, 8], tsx: [3, 4, 5]},
};

const checks = [
  {
    title: 'An endpoint nobody secured',
    where: 'when you compile',
    message: `OrdersController.java:31: error: GET /orders (OrdersController.findAll) doesn't say who may call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method or to OrdersController, or @Authenticated to the root module to make signed-in callers the app's default.`,
  },
  {
    title: 'A dependency nothing provides',
    where: 'when you compile',
    message: `error: Greeter needs Tone, but HelloModule doesn't provide it and none of its imports export it. Add Tone to providers, or import a module that exports it.`,
  },
  {
    title: 'A column the table doesn’t have',
    where: 'when you compile',
    message: `Order.java:18: error: Order.customerEmail maps to column customer_email, which orders doesn't have. Did you mean customer_mail? Name the column with @Column("..."), or add it in a new migration and run \`marlin db sync\`.`,
  },
  {
    title: 'A query that runs once per row',
    where: 'in your tests',
    message: `GET /books/authors ran 12 SQL statements, over its @QueryBudget(4). This one ran 5 times: select id, name from authors where id = any(?) order by id.`,
  },
];

const devUiViews = [
  {
    name: 'Routes',
    src: 'img/dev-ui-routes.webp',
    width: 1200,
    height: 603,
    caption: 'Every route, its handler and who may call it, as the build recorded them.',
    alt: 'The Dev UI\'s Routes view for a shop app: each route with its handler and who may call it, from public and signed in to role ADMIN, or roles ADMIN or SUPPORT.',
  },
  {
    name: 'Database',
    src: 'img/docs/dev-ui-sql.webp',
    width: 2536,
    height: 840,
    caption: 'The tables, their rows and a read-only SQL editor, next to the entity each table maps to.',
    alt: 'The Dev UI\'s database view: the bookmarks table of a Postgres database open read-only, with its id, url, title and note columns, three rows, and a link to the Bookmark entity.',
  },
  {
    name: 'Modules',
    src: 'img/docs/dev-ui-modules.webp',
    width: 1736,
    height: 600,
    caption: 'The modules the processor found: what each imports, provides, serves and exports.',
    alt: 'The Dev UI\'s Modules view: AppModule imports HelloModule, and HelloModule serves HelloController.',
  },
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

const batteries = [
  {group: 'Data', items: [
    ['marlin add postgres', 'Repositories generated as plain JDBC', '/data/repositories'],
    ['marlin add mongo', 'Documents and generated codecs', '/data/mongodb'],
    ['marlin add redis', 'One shared store for every instance', '/data/redis'],
  ]},
  {group: 'Security', items: [
    ['marlin add oauth2', 'Sign-in with Google, Microsoft, GitHub, GitLab', '/security/sign-in'],
    ['marlin add mfa', 'Authenticator apps, email and SMS codes, step-up', '/security/second-factors'],
    ['marlin add audit', 'Who did what, kept where you can query it', '/security/audit-events'],
  ]},
  {group: 'Messaging', items: [
    ['marlin add kafka', 'Events as records, consumers checked at build', '/microservices/kafka'],
    ['marlin add grpc', 'Services from .proto files, checked at build', '/microservices/grpc'],
    ['marlin add webhooks', 'Signed and retried out, verified in', '/techniques/webhooks'],
  ]},
  {group: 'Product', items: [
    ['marlin add mail', 'Templated email, sent after the commit', '/techniques/mail'],
    ['marlin add storage', 'Uploads on disk or S3, with signed links', '/techniques/files'],
    ['marlin add flags', 'Feature flags per role, changed at runtime', '/techniques/feature-flags'],
  ]},
  {group: 'Shipping', items: [
    ['marlin add docker', 'A Dockerfile with a trained AOT cache', '/deployment/docker'],
    ['marlin add deployment', 'A pipeline with an environment per branch', '/deployment/pipelines'],
    ['marlin add native', 'A native executable with GraalVM', '/deployment/native-and-aot'],
  ]},
  {group: 'Coding agents', items: [
    ['marlin mcp', 'Routes, modules and config as MCP tools', '/ai/coding-agents'],
    ['claude plugin install marlin@blackmarlin', 'A Claude Code skill for Black Marlin apps', '/ai/coding-agents#quick-start'],
    ['marlin add ai', 'Models, tool calling and MCP servers in your app', '/ai/agentic'],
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

function Depth({metres, children, id, stop}) {
  return (
    <p className={styles.depth} data-metres={metres}>
      <span className={styles.depthValue}>{metres} m</span>
      <span className={styles.depthRule} aria-hidden="true" />
      <span id={id}>{children}</span>
      {stop && <span className={styles.depthStop}>{stop} of {stops.length}</span>}
    </p>
  );
}

// One stop of the tour: its depth, its place in the tour and its content.
function Stop({id, metres, label, children}) {
  const stop = stops.findIndex((s) => s.id === id) + 1;
  return (
    <section id={id} className={`${styles.section} ${styles.stop}`} aria-labelledby={`${id}-title`}>
      <div className="container">
        <Depth metres={metres} stop={stop || undefined}>{label}</Depth>
        {children}
      </div>
    </section>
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
          <h1 className={styles.heroTitle}>Your whole backend, one command at a time</h1>
          <p className={styles.heroLead}>
            NestJS-style modules for Java 25, wired at compile time as plain Java. The <code>marlin</code> CLI
            adds the parts every backend needs, from sign-in and chat to background jobs, a typed client for
            your frontend and the deployment.
          </p>
          <div className={styles.heroActions}>
            <Primary to="/introduction/getting-started">Get started</Primary>
            <a className={styles.secondary} href="#tour">Take the tour</a>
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
        <section id="tour" className={`${styles.section} ${styles.stop}`} aria-labelledby="tour-title">
          <div className={`container ${styles.split} ${styles.splitTour}`}>
            <div className={styles.reveal}>
              <Depth metres={10}>The tour</Depth>
              <h2 id="tour-title" className={styles.splitTitle}>Ten stops, one command each</h2>
              <p className={styles.splitText}>
                Each command writes real code into your project: modules you can read, change and test. Pick a
                stop, or read on from the top.
              </p>
            </div>
            <div className={styles.mapPanel}>
              <TourMap stops={stops} />
            </div>
          </div>
        </section>

        <Stop id="code" metres={30} label="The code">
          <div className={`${styles.head} ${styles.reveal}`}>
            <h2 id="code-title">If you know NestJS, you already know it</h2>
            <p>
              Modules, controllers, providers and guards, in Java. An annotation processor turns each module
              into plain Java when you compile: who gets which dependency, and which route calls which method.
              Nothing is scanned or proxied at runtime, so you can read the wiring and step into it with a
              debugger.
            </p>
          </div>
          <WiringExplorer />
          <p className={styles.more}>
            <Doc to="/fundamentals/compile-time-wiring">How compile-time wiring works</Doc>
          </p>
        </Stop>

        <Stop id="sign-in" metres={60} label="Sign-in">
          <div className={styles.split}>
            <div className={styles.reveal}>
              <h2 id="sign-in-title" className={styles.splitTitle}>Accounts in one command</h2>
              <p className={styles.splitText}>
                Registration, passwords, tokens and browser sessions, written into your project as a controller
                you own. Then every route says who may call it, or it doesn&apos;t compile.
              </p>
              <Cmd>marlin add security accounts</Cmd>
              <Chips
                label="Also in sign-in"
                items={['Argon2id passwords', 'Authenticator apps, email and SMS codes', 'Google, Microsoft, GitHub, GitLab', 'Any OIDC provider', 'API keys', 'Firebase Auth']}
              />
              <p className={styles.more}><Doc to="/security/accounts">Accounts, sessions and tokens</Doc></p>
            </div>
            <div className={`${styles.stack} ${styles.reveal}`}>
              <Routes title="Routes it adds" routes={accountRoutes} />
              <Code source={accessSource} />
            </div>
          </div>
        </Stop>

        <Stop id="real-time" metres={90} label="Real time">
          <div className={`${styles.split} ${styles.splitReverse}`}>
            <div className={styles.reveal}>
              <Code title="ReadingRoomSocket.java" source={socketSource} />
            </div>
            <div className={styles.reveal}>
              <h2 id="real-time-title" className={styles.splitTitle}>A chat backend, and sockets of your own</h2>
              <p className={styles.splitText}>
                Direct and group conversations over one WebSocket, with receipts, and a sync that catches up a
                phone that was offline. Or write your own socket with rooms and presence; server-sent events need
                no setup at all.
              </p>
              <Cmd>marlin add websockets storage chat</Cmd>
              <Chips
                label="In chat"
                items={['Direct and group chats', 'Read receipts', 'Replies and reactions', 'Attachments', 'Typing and presence', 'Blocking and reports', 'Search']}
              />
              <p className={styles.more}><Doc to="/techniques/chat">The chat battery</Doc></p>
            </div>
          </div>
        </Stop>

        <Stop id="background" metres={120} label="Background work">
          <div className={`${styles.head} ${styles.reveal}`}>
            <h2 id="background-title">Schedules in plain words, not cron puzzles</h2>
            <p>
              Say when a job runs the way you would say it aloud, and hand slow work to a queue that retries it.
              With locks, each run happens on one instance, however many you deploy.
            </p>
          </div>
          <div className={styles.duo}>
            <div className={styles.reveal}>
              <Schedules items={schedules} />
            </div>
            <div className={styles.reveal}>
              <Code title="imports/Imports.java" source={queueSource} />
              <Cmd>marlin add queue scheduler locks</Cmd>
              <Chips label="In background work" items={['Postgres or Redis queues', 'Retries and delays', 'Priorities', 'Locks and leader election']} />
            </div>
          </div>
          <p className={styles.more}><Doc to="/techniques/scheduler">Schedules, queues and locks</Doc></p>
        </Stop>

        <Stop id="data" metres={160} label="Data">
          <div className={styles.split}>
            <div className={styles.reveal}>
              <h2 id="data-title" className={styles.splitTitle}>A record and an interface. The SQL is written for you.</h2>
              <p className={styles.splitText}>
                Repositories are generated as plain JDBC when you compile, checked against your migrations, and
                shown beside each request in the Dev UI. When you need SQL, it stays SQL, and the build checks it
                against the database.
              </p>
              <Cmd>marlin add postgres</Cmd>
              <Chips
                label="In data"
                items={['Encrypted columns', 'Typed query builder', 'Relations without N+1', 'Tenants', 'Soft deletes', 'Flyway migrations', 'MongoDB']}
              />
              <p className={styles.more}><Doc to="/data/repositories">Entities and repositories</Doc></p>
            </div>
            <div className={styles.reveal}>
              <Code title="customers/Customers.java" source={dataSource} />
            </div>
          </div>
        </Stop>

        <Stop id="admin" metres={200} label="Admin">
          <div className={`${styles.split} ${styles.splitWide}`}>
            <div className={styles.reveal}>
              <h2 id="admin-title" className={styles.splitTitle}>
                Staff screens from your entities <Next>next release</Next>
              </h2>
              <p className={styles.splitText}>
                One command writes a screen for each table: search, filters and every row, read through your
                repositories so tenants and masking apply. Screens whose rows come from your own code can act on
                them, like moderating reported chat messages.
              </p>
              <Cmd>marlin g admin Ticket Refund</Cmd>
              <p className={styles.note}>On main today; it ships in the release after 0.1.0.</p>
            </div>
            <div className={styles.reveal}>
              <Browser
                src="img/docs/admin-tickets.webp"
                width={1280}
                height={760}
                address="localhost:6275/admin/tickets"
                alt="The admin screen's Tickets list for Harbour Supply: search, status and urgent filters, and rows with masked emails, statuses, totals and creation times."
              />
            </div>
          </div>
        </Stop>

        <Stop id="frontend" metres={240} label="Your frontend">
          <div className={`${styles.head} ${styles.reveal}`}>
            <h2 id="frontend-title">Write the route in Java. Call it, typed, from React.</h2>
            <p>
              <code>marlin ts-client</code> writes a typed client from your routes, with React hooks over a query
              cache. Change the Java, and the frontend&apos;s build shows every call that broke.
            </p>
          </div>
          <div className={`${styles.setup} ${styles.reveal}`}>
            <Cmd>marlin ts-client --out ../web/src/api --react</Cmd>
            <Code title="web/src/client.ts" note="once" source={clientSetup} language="tsx" />
          </div>
          <div className={styles.reveal}>
            <Pair java={javaRoutes} tsx={reactCalls} links={routeLinks} />
          </div>
          <p className={styles.more}><Doc to="/apis/typescript-client">The TypeScript client</Doc></p>
        </Stop>

        <Stop id="build" metres={280} label="The build">
          <div className={`${styles.head} ${styles.reveal}`}>
            <h2 id="build-title">Mistakes fail the build, not production</h2>
            <p>
              The build checks what other frameworks find at runtime, and every message names the fix. These are
              the messages as the build and the tests print them.
            </p>
          </div>
          <Checks items={checks} />
          <p className={styles.more}><Doc to="/security/access-rules">Access rules and the checks the build runs</Doc></p>
        </Stop>

        <Stop id="dev-ui" metres={320} label="While it runs">
          <div className={`${styles.head} ${styles.reveal}`}>
            <h2 id="dev-ui-title">Your app, explained while it runs</h2>
            <p>
              In development, the Dev UI at <code>/_marlin</code> shows what the build recorded, and what each
              request did: the SQL it ran with loops marked, logs, health and typed config.
            </p>
          </div>
          <div className={styles.reveal}>
            <Screens views={devUiViews} />
          </div>
          <p className={styles.more}><Doc to="/fundamentals/dev-mode">What the Dev UI shows</Doc></p>
        </Stop>

        <Stop id="batteries" metres={360} label="And the rest">
          <div className={`${styles.head} ${styles.reveal}`}>
            <h2 id="batteries-title">Batteries for the whole backend</h2>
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
                  {b.items.map(([command, text, to]) => (
                    <li key={command}>
                      <Doc to={to} className={styles.battery}>
                        <code>{command}</code>
                        <span>{text}</span>
                      </Doc>
                    </li>
                  ))}
                </ul>
              </div>
            ))}
          </div>
        </Stop>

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
