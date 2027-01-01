import React, {useEffect, useRef} from 'react';
import styles from './Marlin.module.css';

// The logo's marlin, split so the tail can beat on its own. The body is the logo's outline with
// the tail fork cut off at x=38; the tail overlaps it by two units so no seam shows.
const BODY = 'M198 48 L150 46 C140 41 128 38 120 37 L113 13 C100 22 82 30 64 35 C52 38 44 42 38 45 '
  + 'L36 50 L38 55 C46 58 54 60 62 61 L66 70 L72 62 C90 63 108 62 122 60 L112 78 L130 58 '
  + 'C138 57 145 55 150 53 Z';
const TAIL = 'M40 45 L16 17 C20 30 24 40 26 50 C24 60 20 70 16 83 L40 55 Z';

export function MarlinShape({className}) {
  return (
    <g className={className}>
      <path className={styles.tail} d={TAIL} />
      <path d={BODY} />
      <circle className={styles.eye} cx="143" cy="48" r="2.6" />
    </g>
  );
}

const LEAP_MS = 1500;
const EASE = 'cubic-bezier(0.2, 0, 0, 1)'; // --marlin-ease

const smoothstep = (u) => u * u * (3 - 2 * u);

// The leap as keyframes, sampled from the physics: a crouch, a flight that is a true parabola
// with the nose following the direction of travel, and a damped bob as it settles in the water.
// Returns the frames and the point in the leap where the fish hits the water.
function leapFrames() {
  const crouch = 0.12;
  const flight = 0.6;
  // y(u) = a·u² + b·u + c from y=8 (crouched) to y=14 (below the surface), peaking at -56.
  const c = 8;
  const b = -(256 + Math.sqrt(256 * 256 + 4 * 256 * 6)) / 2;
  const a = 6 - b;
  const nose = (u) => 0.7 * Math.atan2(2 * a * u + b, 150) * (180 / Math.PI);
  const frames = [];
  let splash = null;
  let endTurn = nose(1);
  for (let i = 0; i <= 60; i += 1) {
    const t = i / 60;
    let x = 0;
    let y = 0;
    let r = 0;
    if (t <= crouch) {
      const s = Math.sin((t / crouch) * (Math.PI / 2));
      y = 8 * s;
      r = 5 * s;
    } else if (t <= crouch + flight) {
      const u = (t - crouch) / flight;
      x = 24 * u;
      y = a * u * u + b * u + c;
      r = 5 + (nose(u) - 5) * smoothstep(Math.min(u / 0.12, 1));
      if (splash === null && u > 0.5 && y > 2) {
        splash = {at: t, x};
      }
      endTurn = r;
    } else {
      const u = (t - crouch - flight) / (1 - crouch - flight);
      const decay = (1 - u) * Math.exp(-3 * u);
      x = 24 * (1 - smoothstep(u));
      y = 14 * decay * Math.cos(2.5 * Math.PI * u);
      r = endTurn * decay * Math.cos(2 * Math.PI * u);
    }
    frames.push({offset: t, transform: `translate(${x.toFixed(2)}px, ${y.toFixed(2)}px) rotate(${r.toFixed(2)}deg)`});
  }
  return {frames, splash};
}

const LEAP = leapFrames();
const SVG_NS = 'http://www.w3.org/2000/svg';

// Drops thrown up where the fish comes down, each on its own parabola, and two rings spreading
// on the surface. Drawn into `layer`, and removed when they land.
function splash(layer, x) {
  const sx = 150 + x;
  const sy = 135;
  for (let i = 0; i < 16; i += 1) {
    const angle = (-90 + (Math.random() - 0.5) * 110) * (Math.PI / 180);
    const speed = 90 + Math.random() * 110;
    const vx = Math.cos(angle) * speed;
    const vy = Math.sin(angle) * speed;
    const life = 0.55 + Math.random() * 0.35;
    const drop = document.createElementNS(SVG_NS, 'circle');
    drop.setAttribute('cx', sx + (Math.random() - 0.5) * 30);
    drop.setAttribute('cy', sy);
    drop.setAttribute('r', (1.1 + Math.random() * 1.6).toFixed(2));
    drop.setAttribute('class', styles.drop);
    layer.appendChild(drop);
    const frames = [];
    for (let s = 0; s <= 12; s += 1) {
      const t = (s / 12) * life;
      const dx = vx * t;
      const dy = vy * t + 0.5 * 520 * t * t;
      frames.push({transform: `translate(${dx.toFixed(1)}px, ${dy.toFixed(1)}px)`, opacity: s < 9 ? 1 : 1 - (s - 8) / 4});
    }
    drop.animate(frames, {duration: life * 1000, easing: 'linear', fill: 'forwards'}).finished
      .then(() => drop.remove(), () => drop.remove());
  }
  [0, 180].forEach((delay) => {
    const ring = document.createElementNS(SVG_NS, 'ellipse');
    ring.setAttribute('cx', sx);
    ring.setAttribute('cy', sy + 4);
    ring.setAttribute('rx', 22);
    ring.setAttribute('ry', 3.5);
    ring.setAttribute('class', styles.ring);
    layer.appendChild(ring);
    ring.animate(
      [{transform: 'scale(0.4)', opacity: 0.9}, {transform: 'scale(2.4)', opacity: 0}],
      {duration: 1100, delay, easing: EASE, fill: 'both'},
    ).finished.then(() => ring.remove(), () => ring.remove());
  });
}

const reducedMotion = () => window.matchMedia('(prefers-reduced-motion: reduce)').matches;

// The hero's marlin. It leaps in when the page opens and rides the swell. After that it answers
// the reader: it turns on a spring to face the pointer or the focused link, beats its tail faster
// when hovered, leaps when clicked or when the install command is copied, and leaps again each
// time you come back to the top.
export default function Marlin() {
  const svg = useRef(null);
  const follow = useRef(null);
  const jump = useRef(null);
  const drops = useRef(null);

  useEffect(() => {
    if (reducedMotion()) {
      return undefined;
    }
    const hero = svg.current.closest('header');
    const timers = [];
    let leaping = false;

    const leap = () => {
      if (leaping || !jump.current) {
        return;
      }
      leaping = true;
      const animation = jump.current.animate(LEAP.frames, {duration: LEAP_MS, easing: 'linear'});
      // The splash follows the leap's own clock, so the two stay together if the page stalls.
      const watch = () => {
        if (animation.currentTime >= LEAP.splash.at * LEAP_MS) {
          splash(drops.current, LEAP.splash.x);
        } else if (animation.playState !== 'finished' && animation.playState !== 'idle') {
          requestAnimationFrame(watch);
        }
      };
      requestAnimationFrame(watch);
      animation.finished.then(() => { leaping = false; }, () => { leaping = false; });
    };

    // A spring per axis (mass 1, stiffness 100, damping 10), run only while it's moving.
    const spring = {x: [0, 0, 0], y: [0, 0, 0], r: [0, 0, 0]}; // value, velocity, target
    let frame = 0;
    let last = 0;
    const step = (now) => {
      const dt = Math.min((now - last) / 1000, 1 / 30);
      last = now;
      let moving = false;
      Object.values(spring).forEach((s) => {
        const force = 100 * (s[2] - s[0]) - 10 * s[1];
        s[1] += force * dt;
        s[0] += s[1] * dt;
        if (Math.abs(s[1]) > 0.01 || Math.abs(s[2] - s[0]) > 0.01) {
          moving = true;
        }
      });
      follow.current.style.transform =
        `translate(${spring.x[0].toFixed(2)}px, ${spring.y[0].toFixed(2)}px) rotate(${spring.r[0].toFixed(2)}deg)`;
      frame = moving ? requestAnimationFrame(step) : 0;
    };
    const aim = (x, y, r) => {
      spring.x[2] = x;
      spring.y[2] = y;
      spring.r[2] = r;
      if (!frame) {
        last = performance.now();
        frame = requestAnimationFrame(step);
      }
    };
    const clamp = (v, limit) => Math.max(-limit, Math.min(limit, v));
    // Turns toward a point on the screen.
    const face = (x, y) => {
      const box = svg.current.getBoundingClientRect();
      const scale = box.width / 260;
      const dx = x - (box.left + box.width / 2);
      const dy = y - (box.top + box.height / 2);
      aim(clamp(dx / scale / 25, 12), clamp(dy / scale / 30, 8), clamp((dy / box.height) * 14, 10));
    };
    const move = (event) => {
      if (event.pointerType === 'mouse') {
        face(event.clientX, event.clientY);
      }
    };
    const leave = () => aim(0, 0, 0);
    // Keyboard focus on a link or button in the hero turns it the same way the pointer does.
    const focus = (event) => {
      if (event.target.matches(':focus-visible')) {
        const box = event.target.getBoundingClientRect();
        face(box.left + box.width / 2, box.top + box.height / 2);
      }
    };
    hero.addEventListener('pointermove', move);
    hero.addEventListener('pointerleave', leave);
    hero.addEventListener('focusin', focus);
    hero.addEventListener('focusout', leave);

    // Hovered, its tail beats faster.
    const tail = svg.current.querySelector(`.${styles.tail}`);
    const beat = (rate) => () => tail.getAnimations().forEach((a) => { a.playbackRate = rate; });
    const excite = beat(2.6);
    const calm = beat(1);
    svg.current.addEventListener('pointerenter', excite);
    svg.current.addEventListener('pointerleave', calm);

    // One leap a moment after it arrives, so readers see it can, then one each time the hero
    // comes back into view.
    timers.push(setTimeout(leap, 2600));
    let away = false;
    const observer = new IntersectionObserver(([entry]) => {
      if (!entry.isIntersecting) {
        away = true;
      } else if (away && entry.intersectionRatio > 0.6) {
        away = false;
        timers.push(setTimeout(leap, 250));
      }
    }, {threshold: [0, 0.6]});
    observer.observe(hero);

    // It leaps when clicked, and when anything on the page asks it to (copying the install command).
    svg.current.addEventListener('click', leap);
    window.addEventListener('marlin:leap', leap);
    const node = svg.current;
    return () => {
      timers.forEach(clearTimeout);
      cancelAnimationFrame(frame);
      observer.disconnect();
      hero.removeEventListener('pointermove', move);
      hero.removeEventListener('pointerleave', leave);
      hero.removeEventListener('focusin', focus);
      hero.removeEventListener('focusout', leave);
      node.removeEventListener('pointerenter', excite);
      node.removeEventListener('pointerleave', calm);
      node.removeEventListener('click', leap);
      window.removeEventListener('marlin:leap', leap);
    };
  }, []);

  return (
    <svg ref={svg} className={styles.marlin} viewBox="0 0 260 170" aria-hidden="true" focusable="false">
      <g ref={follow} className={styles.follow}>
        <g ref={jump} className={styles.jump}>
          <g className={styles.fish}>
            <g transform="translate(30 40) rotate(-20 106 48)">
              <MarlinShape />
            </g>
          </g>
        </g>
      </g>
      <g ref={drops} />
      <path className={styles.wave} d="M10 152 Q130 120 250 152" />
      <path className={`${styles.wave} ${styles.waveSmall}`} d="M60 162 Q130 146 200 162" />
    </svg>
  );
}
