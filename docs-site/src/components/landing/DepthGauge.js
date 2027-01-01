import React, {useEffect, useRef} from 'react';
import styles from './DepthGauge.module.css';

// A diver's depth gauge at the edge of wide screens. It reads the depth labels on the page
// (elements with data-metres): the surface is 0 m at the top, each label counts as reached when
// it's halfway up the screen, and the depth in between is interpolated. The sections' own labels
// carry the same information, so the gauge is hidden from screen readers.

const MAX = 400;

export default function DepthGauge() {
  const gauge = useRef(null);
  const value = useRef(null);
  const mark = useRef(null);

  useEffect(() => {
    let stops = [];
    let frame = 0;
    let shown = '';

    const measure = () => {
      const middle = window.innerHeight / 2;
      stops = [{y: 0, metres: 0}];
      document.querySelectorAll('[data-metres]').forEach((label) => {
        const y = label.getBoundingClientRect().top + window.scrollY - middle;
        stops.push({y: Math.max(y, stops[stops.length - 1].y + 1), metres: Number(label.dataset.metres)});
      });
    };
    const update = () => {
      frame = 0;
      const y = window.scrollY;
      let metres = stops[stops.length - 1].metres;
      for (let i = 1; i < stops.length; i += 1) {
        if (y < stops[i].y) {
          const from = stops[i - 1];
          const share = (y - from.y) / (stops[i].y - from.y);
          metres = from.metres + share * (stops[i].metres - from.metres);
          break;
        }
      }
      const text = `${Math.round(metres)} m`;
      if (text !== shown) {
        shown = text;
        value.current.textContent = text;
      }
      mark.current.style.transform = `translateY(${((metres / MAX) * 100).toFixed(2)}cqh)`;
      gauge.current.dataset.away = y > 80 ? 'true' : 'false';
    };
    const schedule = () => {
      if (!frame) {
        frame = requestAnimationFrame(update);
      }
    };

    measure();
    update();
    const resize = new ResizeObserver(() => {
      measure();
      schedule();
    });
    resize.observe(document.body);
    window.addEventListener('scroll', schedule, {passive: true});
    return () => {
      cancelAnimationFrame(frame);
      resize.disconnect();
      window.removeEventListener('scroll', schedule);
    };
  }, []);

  return (
    <div ref={gauge} className={styles.gauge} aria-hidden="true" data-away="false">
      <span ref={value} className={styles.value}>0 m</span>
      <span className={styles.track}>
        <span className={styles.scale} />
        <span ref={mark} className={styles.mark} />
      </span>
      <span className={styles.label}>{MAX} m</span>
    </div>
  );
}
