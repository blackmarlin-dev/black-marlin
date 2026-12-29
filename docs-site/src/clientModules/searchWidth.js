// The navbar search grows with what's typed: from its resting width
// (--marlin-search-width in custom.css) up to 32rem, and never past the links
// on either side. Only on wide screens, where custom.css centres it.
import ExecutionEnvironment from '@docusaurus/ExecutionEnvironment';

const WIDE = '(min-width: 1200px)';
const MAX_REM = 32;
const GAP = 24; // px kept clear of the links on either side
const INPUT = '.navbar__search-input';

let canvas;

function rem() {
  return parseFloat(getComputedStyle(document.documentElement).fontSize);
}

function textWidth(input, style) {
  canvas ??= document.createElement('canvas');
  const context = canvas.getContext('2d');
  context.font = `${style.fontWeight} ${style.fontSize} ${style.fontFamily}`;
  return context.measureText(input.value).width;
}

// Twice the distance from the navbar's middle to the nearer link. The groups
// themselves stretch to fill the bar, so measure the links in them.
function room(input) {
  const inner = input.closest('.navbar__inner');
  const lastLeft = inner?.querySelector(
    '.navbar__items:not(.navbar__items--right)')?.lastElementChild;
  const rights = [...(inner?.querySelector('.navbar__items--right')?.children ?? [])]
    .filter((item) => !item.contains(input));
  if (!lastLeft || rights.length === 0) return Infinity;
  const box = inner.getBoundingClientRect();
  const middle = box.left + box.width / 2;
  const toLeft = middle - lastLeft.getBoundingClientRect().right;
  const toRight = Math.min(...rights.map((item) => item.getBoundingClientRect().left)) - middle;
  return 2 * (Math.min(toLeft, toRight) - GAP);
}

function fit(input) {
  if (!window.matchMedia(WIDE).matches) {
    input.style.removeProperty('width');
    return;
  }
  const style = getComputedStyle(input);
  const resting = parseFloat(style.getPropertyValue('--marlin-search-width')) * rem();
  const edges = ['paddingLeft', 'paddingRight', 'borderLeftWidth', 'borderRightWidth']
    .reduce((sum, side) => sum + parseFloat(style[side]), 0);
  const wanted = Math.ceil(textWidth(input, style) + edges + 4);
  const width = Math.max(resting, Math.min(wanted, MAX_REM * rem(), room(input)));
  input.style.width = `${width}px`;
}

function fitAll() {
  document.querySelectorAll(INPUT).forEach(fit);
}

if (ExecutionEnvironment.canUseDOM) {
  document.addEventListener('input', (event) => {
    if (event.target.matches?.(INPUT)) fit(event.target);
  });
  // Clearing the box (the clear button, Escape, picking a result) changes the
  // value through React, which fires no input event: measure again after it.
  // Capture, because React removes the clear button before a bubbling
  // listener would see where the click came from.
  for (const type of ['click', 'keyup']) {
    document.addEventListener(type, (event) => {
      if (event.target.closest?.('.navbar__search')) {
        requestAnimationFrame(fitAll);
      }
    }, {capture: true});
  }
  window.addEventListener('resize', fitAll);
  document.fonts?.ready.then(fitAll);
}

export function onRouteDidUpdate() {
  requestAnimationFrame(fitAll);
}
