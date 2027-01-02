import React, {useEffect, useRef, useState} from 'react';
import useBaseUrl from '@docusaurus/useBaseUrl';
import {usePrismTheme} from '@docusaurus/theme-common';
import {Highlight} from 'prism-react-renderer';
import styles from './Tour.module.css';

// The pieces of the landing page's tour: each stop shows one capability, the command that adds
// it and real code. Every effect here answers an event (coming into view, hover, focus, click)
// and plays again the next time; readers who prefer less motion get the finished state.

function prefersLessMotion() {
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches;
}

// Calls `enter` when `share` of the element is on screen and `leave` once it's gone, each time.
export function useInView(ref, enter, leave, share = 0.35) {
  useEffect(() => {
    if (prefersLessMotion() || !('IntersectionObserver' in window)) {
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
      }
    }, {threshold: [0, share]});
    observer.observe(node);
    return () => observer.disconnect();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);
}

// Plays a CSS sequence (data-state="play") each time the element comes into view.
function usePlay(ref, share) {
  useInView(
    ref,
    (node) => { node.dataset.state = 'play'; },
    (node) => { node.dataset.state = 'rest'; },
    share,
  );
}

// Steps through `keys` every `ms` while the element is on screen, until the reader picks one;
// leaving the screen starts the stepping again for next time.
function useCycle(ref, keys, ms) {
  const [active, setActive] = useState(keys[0]);
  const [picked, setPicked] = useState(false);
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    if (!('IntersectionObserver' in window)) {
      return undefined;
    }
    const observer = new IntersectionObserver(([entry]) => {
      setVisible(entry.isIntersecting);
      if (!entry.isIntersecting) {
        setPicked(false);
      }
    }, {threshold: 0.35});
    observer.observe(ref.current);
    return () => observer.disconnect();
  }, [ref]);
  useEffect(() => {
    if (picked || !visible || prefersLessMotion()) {
      return undefined;
    }
    const timer = setInterval(() => {
      setActive((key) => keys[(keys.indexOf(key) + 1) % keys.length]);
    }, ms);
    return () => clearInterval(timer);
  }, [picked, visible, keys, ms]);
  const pick = (key) => {
    setPicked(true);
    setActive(key);
  };
  return [active, pick];
}

export function Cmd({children}) {
  return (
    <p className={styles.cmd}>
      <span className={styles.prompt} aria-hidden="true">$</span>
      <code>{children}</code>
    </p>
  );
}

export function Chips({items, label}) {
  return (
    <ul className={styles.chips} aria-label={label}>
      {items.map((item) => <li key={item}>{item}</li>)}
    </ul>
  );
}

export function Next({children}) {
  return <span className={styles.next}>{children}</span>;
}

// Code in a titled panel. `lit` lights lines (by index) and dims the rest; `onLine` makes lines
// that belong to a key pick it on hover.
export function Code({title, note, source, language = 'java', lit, lineKeys, onLine, className = ''}) {
  const theme = usePrismTheme();
  const lines = lit ? new Set(lit) : null;
  return (
    <figure className={`${styles.code} ${className}`}>
      {title && (
        <figcaption className={styles.codeTitle}>
          <span>{title}</span>
          {note && <span className={styles.codeNote}>{note}</span>}
        </figcaption>
      )}
      <Highlight theme={theme} code={source} language={language}>
        {({tokens, getLineProps, getTokenProps}) => (
          <pre className={styles.codeBody} style={{background: 'transparent'}}>
            {tokens.map((line, i) => {
              const {className: lineClass, ...rest} = getLineProps({line});
              const key = lineKeys?.[i];
              const state = !lines ? '' : lines.has(i) ? styles.lit : styles.dim;
              return (
                <div
                  key={i}
                  {...rest}
                  className={`${lineClass} ${styles.line} ${state} ${key ? styles.linked : ''}`}
                  onMouseEnter={key && onLine ? () => onLine(key) : undefined}>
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

// The tour's map: one command per stop, typed out each time the map comes into view. Each row
// links to its stop.
export function TourMap({stops}) {
  const list = useRef(null);
  usePlay(list, 0.3);
  return (
    <nav aria-label="Tour stops">
      <ol ref={list} className={styles.map} data-state="rest">
        {stops.map((stop, i) => {
          return (
            <li key={stop.id} style={{'--n': stop.cmd.length, '--d': `${i * 140}ms`}}>
              <a href={`#${stop.id}`} className={styles.mapRow}>
                <code className={styles.mapCmd}>
                  <span className={styles.prompt} aria-hidden="true">$ </span>
                  <span className={styles.typed}>{stop.cmd}</span>
                </code>
                <span className={styles.mapWhat}>
                  {stop.what}
                  {stop.next && <Next>next release</Next>}
                </span>
                <span className={styles.mapArrow} aria-hidden="true">↓</span>
              </a>
            </li>
          );
        })}
      </ol>
    </nav>
  );
}

// The routes a battery serves, lit one after another each time the table comes into view.
export function Routes({title, routes}) {
  const table = useRef(null);
  usePlay(table);
  return (
    <figure className={styles.code}>
      <figcaption className={styles.codeTitle}><span>{title}</span></figcaption>
      {/* Explicit roles keep the table a table when phones restyle its rows as blocks. */}
      <table ref={table} className={styles.routes} data-state="rest" role="table">
        <thead className={styles.srOnly}>
          <tr role="row">
            <th role="columnheader">Method</th>
            <th role="columnheader">Path</th>
            <th role="columnheader">What it does</th>
          </tr>
        </thead>
        <tbody>
          {routes.map(([method, path, text], i) => (
            <tr key={method + path} style={{'--i': i}} role="row">
              <td className={styles.method} role="cell">{method}</td>
              <td className={styles.path} role="cell">{path}</td>
              <td className={styles.routeText} role="cell">{text}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </figure>
  );
}

// Schedules in plain words: each @Every line and what it means. It steps through them while on
// screen; hovering, focusing or pressing one picks it.
export function Schedules({items}) {
  const theme = usePrismTheme();
  const box = useRef(null);
  const keys = useRef(items.map((_, i) => i)).current;
  const [active, pick] = useCycle(box, keys, 3200);
  const item = items[active];
  return (
    <figure ref={box} className={styles.code}>
      <figcaption className={styles.codeTitle}>
        <span>reports/Reports.java</span>
        <span className={styles.codeNote}>press a line</span>
      </figcaption>
      <ul className={styles.schedules}>
        {items.map(([source], i) => (
          <li key={source}>
            <button
              type="button"
              className={styles.schedule}
              aria-pressed={i === active}
              onClick={() => pick(i)}
              onMouseEnter={() => pick(i)}
              onFocus={() => pick(i)}>
              <Highlight theme={theme} code={source} language="java">
                {({tokens, getTokenProps}) => (
                  <code>{tokens[0].map((token, j) => <span key={j} {...getTokenProps({token})} />)}</code>
                )}
              </Highlight>
            </button>
          </li>
        ))}
      </ul>
      <p className={styles.meaning} aria-live="polite">
        <span key={active} className={styles.meaningText}>{item[1]}</span>
        {item[2] && <span className={styles.meaningCron}>{item[2]}</span>}
      </p>
    </figure>
  );
}

// The Java route and the React code that calls it, side by side. The two lines that name the
// same route light together; it steps through the routes while on screen, and hovering a line
// or pressing a route picks it.
export function Pair({java, tsx, links}) {
  const box = useRef(null);
  const keys = useRef(Object.keys(links)).current;
  const [active, pick] = useCycle(box, keys, 3600);
  const javaKeys = {};
  const tsxKeys = {};
  keys.forEach((key) => {
    links[key].java.forEach((line) => { javaKeys[line] = key; });
    links[key].tsx.forEach((line) => { tsxKeys[line] = key; });
  });
  return (
    <div ref={box} className={styles.pairBox}>
      <div className={styles.pairBar} role="group" aria-label="Routes">
        {keys.map((key) => (
          <button key={key} type="button" className={styles.pill} aria-pressed={key === active} onClick={() => pick(key)}>
            api.orders.{key}
          </button>
        ))}
      </div>
      <div className={styles.pair}>
        <Code title="OrdersController.java" note="the route" source={java} lit={links[active].java} lineKeys={javaKeys} onLine={pick} />
        <svg className={styles.bridge} viewBox="0 0 48 16" aria-hidden="true" focusable="false">
          <path d="M3 8 H42 M35 2 L43 8 L35 14" />
          <circle key={active} className={styles.pulse} cx="3" cy="8" r="3" />
        </svg>
        <Code title="OrderPage.tsx" note="the call" source={tsx} language="tsx" lit={links[active].tsx} lineKeys={tsxKeys} onLine={pick} />
      </div>
    </div>
  );
}

// What the build refuses, with the messages it prints. They strike one after another each time
// the list comes into view.
export function Checks({items}) {
  const list = useRef(null);
  usePlay(list, 0.25);
  return (
    <ol ref={list} className={styles.checks} data-state="rest">
      {items.map(({title, where, message}, i) => (
        <li key={title} style={{'--i': i}}>
          <p className={styles.checkTitle}>
            <span>{title}</span>
            <span className={styles.checkWhere}>{where}</span>
          </p>
          <pre className={styles.checkMessage}><code>{message.split(/(error:)/).map((part, j) => (
            part === 'error:' ? <span key={j} className={styles.error}>{part}</span> : part
          ))}</code></pre>
        </li>
      ))}
    </ol>
  );
}

// The Dev UI's views as tabs, switched by click or the arrow keys.
export function Screens({views}) {
  const [active, setActive] = useState(0);
  const tabs = useRef([]);
  const baseUrl = useBaseUrl('/');
  const move = (event) => {
    const step = {ArrowRight: 1, ArrowLeft: -1}[event.key];
    const to = event.key === 'Home' ? 0 : event.key === 'End' ? views.length - 1
      : step ? (active + step + views.length) % views.length : null;
    if (to !== null) {
      event.preventDefault();
      setActive(to);
      tabs.current[to].focus();
    }
  };
  const view = views[active];
  return (
    <div className={styles.screens}>
      <div className={styles.tabs} role="tablist" aria-label="Dev UI views">
        {views.map((v, i) => (
          <button
            key={v.name}
            ref={(node) => { tabs.current[i] = node; }}
            type="button"
            role="tab"
            id={`screen-tab-${i}`}
            aria-selected={i === active}
            aria-controls="screen-panel"
            tabIndex={i === active ? 0 : -1}
            className={styles.tab}
            onClick={() => setActive(i)}
            onKeyDown={move}>
            {v.name}
          </button>
        ))}
      </div>
      <div id="screen-panel" role="tabpanel" aria-labelledby={`screen-tab-${active}`} className={styles.screenPanel}>
        <p className={styles.screenCaption}>{view.caption}</p>
        <figure key={view.name} className={styles.shot}>
          <img
            src={baseUrl + view.src}
            width={view.width}
            height={view.height}
            loading="lazy"
            decoding="async"
            alt={view.alt}
          />
        </figure>
      </div>
    </div>
  );
}

// A screenshot in a browser frame, for the admin screen.
export function Browser({src, width, height, alt, address}) {
  const baseUrl = useBaseUrl('/');
  return (
    <figure className={styles.browser}>
      <div className={styles.browserBar} aria-hidden="true">
        <span className={styles.dots}><span /><span /><span /></span>
        <span className={styles.address}>{address}</span>
      </div>
      <img src={baseUrl + src} width={width} height={height} loading="lazy" decoding="async" alt={alt} />
    </figure>
  );
}
