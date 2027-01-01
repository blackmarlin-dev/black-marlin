import React, {useEffect, useRef} from 'react';
import styles from './Ocean.module.css';

// What floats in the water below the surface: marine snow sinking slowly and a few bubbles rising.
// Each speck has a depth: nearer ones are larger, move faster and shift more as you scroll, and
// the pointer pushes them aside, after which the water slows them back to their drift.
// Scrolling stirs the water in proportion to how fast you scroll, and a click releases a handful
// of bubbles from where you clicked. Drawn on one fixed canvas, only between the surface (the bottom of the hero) and the footer,
// and not at all for readers who prefer less motion.

const PUSH_RADIUS = 110;
const PUSH_FORCE = 900;
const DRAG = 3; // per second: how quickly the water takes back a push

function speck(width, height, y) {
  const z = 0.35 + Math.random() * 0.65;
  const bubble = Math.random() < 0.14;
  return {
    x: Math.random() * width,
    y: y ?? Math.random() * height,
    z,
    bubble,
    r: (bubble ? 1.6 + Math.random() * 2.2 : 0.7 + Math.random() * 1.3) * z,
    drift: (bubble ? -(18 + Math.random() * 22) : 6 + Math.random() * 10) * z,
    sway: 4 + Math.random() * 10,
    phase: Math.random() * Math.PI * 2,
    vx: 0,
    vy: 0,
    life: Infinity, // seconds left, for the bubbles a click releases
  };
}

// A bubble released by a click: it leaves fast, wobbles up and is gone in a couple of seconds.
function released(x, y) {
  const angle = (-90 + (Math.random() - 0.5) * 120) * (Math.PI / 180);
  const speed = 60 + Math.random() * 120;
  return {
    ...speck(0, 0, y),
    x,
    z: 1,
    bubble: true,
    r: 1.5 + Math.random() * 3,
    drift: -(30 + Math.random() * 30),
    vx: Math.cos(angle) * speed,
    vy: Math.sin(angle) * speed,
    life: 1.6 + Math.random() * 1.2,
  };
}

export default function Ocean({surface}) {
  const canvas = useRef(null);

  useEffect(() => {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      return undefined;
    }
    const node = canvas.current;
    const ctx = node.getContext('2d');
    let width = 0;
    let height = 0;
    let specks = [];
    let top = 0; // the surface, in page coordinates
    let bottom = 0; // the top of the footer, in page coordinates
    let snow = '';
    let bubbles = '';
    let scroll = window.scrollY;
    const pointer = {x: -1e4, y: -1e4};

    const measure = () => {
      const ratio = Math.min(window.devicePixelRatio || 1, 2);
      width = window.innerWidth;
      height = window.innerHeight;
      node.width = Math.round(width * ratio);
      node.height = Math.round(height * ratio);
      ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
      const wanted = Math.min(90, Math.round((width * height) / 16000));
      specks = Array.from({length: wanted}, (_, i) => specks[i] ?? speck(width, height));
      top = surface.current.getBoundingClientRect().bottom + window.scrollY;
      const footer = document.querySelector('footer');
      bottom = footer ? footer.getBoundingClientRect().top + window.scrollY : Infinity;
    };
    const paint = () => {
      const style = getComputedStyle(node);
      snow = style.getPropertyValue('--lp-snow').trim();
      bubbles = style.getPropertyValue('--lp-bubble').trim();
    };
    measure();
    paint();

    const resize = new ResizeObserver(measure);
    resize.observe(document.body);
    const theme = new MutationObserver(paint);
    theme.observe(document.documentElement, {attributes: true, attributeFilter: ['data-theme']});

    const onScroll = () => {
      const delta = window.scrollY - scroll;
      scroll = window.scrollY;
      const stir = Math.min(Math.abs(delta), 120) * 0.6;
      specks.forEach((s) => {
        s.y -= delta * s.z * 0.45;
        s.vx += (Math.random() - 0.5) * stir * s.z;
      });
    };
    const onDown = (event) => {
      if (event.clientY > top - scroll && event.clientY < bottom - scroll) {
        for (let i = 0; i < 12; i += 1) {
          specks.push(released(event.clientX, event.clientY));
        }
      }
    };
    const onMove = (event) => {
      if (event.pointerType === 'mouse') {
        pointer.x = event.clientX;
        pointer.y = event.clientY;
      }
    };
    const onLeave = () => {
      pointer.x = -1e4;
      pointer.y = -1e4;
    };
    window.addEventListener('scroll', onScroll, {passive: true});
    window.addEventListener('pointermove', onMove, {passive: true});
    window.addEventListener('pointerdown', onDown, {passive: true});
    document.documentElement.addEventListener('pointerleave', onLeave);

    let frame = 0;
    let last = performance.now();
    const step = (now) => {
      const dt = Math.min((now - last) / 1000, 1 / 20);
      last = now;
      ctx.clearRect(0, 0, width, height);
      const from = Math.max(0, top - scroll);
      const to = Math.min(height, bottom - scroll);
      const drag = Math.exp(-DRAG * dt);
      specks.forEach((s) => {
        const dx = s.x - pointer.x;
        const dy = s.y - pointer.y;
        const distance = Math.hypot(dx, dy);
        if (distance < PUSH_RADIUS && distance > 0.5) {
          const push = (1 - distance / PUSH_RADIUS) ** 2 * PUSH_FORCE * s.z;
          s.vx += (dx / distance) * push * dt;
          s.vy += (dy / distance) * push * dt;
        }
        s.vx *= drag;
        s.vy *= drag;
        s.life -= dt;
        s.phase += dt * 0.8;
        s.x += (s.vx + Math.cos(s.phase) * s.sway * 0.3) * dt;
        s.y += (s.vy + s.drift) * dt;
        if (s.y < -12) {
          Object.assign(s, speck(width, height, height + 10));
        } else if (s.y > height + 12) {
          Object.assign(s, speck(width, height, -10));
        }
        if (s.x < -12) {
          s.x += width + 24;
        } else if (s.x > width + 12) {
          s.x -= width + 24;
        }
      });
      specks = specks.filter((s) => s.life > 0);
      if (to > from) {
        ctx.save();
        ctx.beginPath();
        ctx.rect(0, from, width, to - from);
        ctx.clip();
        specks.forEach((s) => {
          // Specks fade in over the first 80px below the surface.
          const fade = Math.min(1, Math.max(0, (s.y - (top - scroll)) / 80));
          if (fade === 0) {
            return;
          }
          ctx.globalAlpha = fade * (0.35 + s.z * 0.55) * Math.min(1, s.life);
          ctx.beginPath();
          ctx.arc(s.x, s.y, s.r, 0, Math.PI * 2);
          if (s.bubble) {
            ctx.strokeStyle = bubbles;
            ctx.lineWidth = 1;
            ctx.stroke();
          } else {
            ctx.fillStyle = snow;
            ctx.fill();
          }
        });
        ctx.restore();
      }
      frame = requestAnimationFrame(step);
    };
    frame = requestAnimationFrame(step);

    return () => {
      cancelAnimationFrame(frame);
      resize.disconnect();
      theme.disconnect();
      window.removeEventListener('scroll', onScroll);
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerdown', onDown);
      document.documentElement.removeEventListener('pointerleave', onLeave);
    };
  }, [surface]);

  return <canvas ref={canvas} className={styles.ocean} aria-hidden="true" />;
}
