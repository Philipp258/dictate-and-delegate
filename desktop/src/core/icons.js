'use strict';
// The app's icons, from the Android app's drawables (app/src/main/res/drawable/i_*.xml): 24 × 24, each
// a list of paths. stroke: drawn as a line of that width with round ends and joins; fill: filled
// (evenOdd: with that rule). The colour is the one of the text around it.

const ICONS = Object.freeze({
  record: [
    { d: 'M4 4.5h16a1.500 1.500 0 0 1 1.500 1.500v10a1.500 1.500 0 0 1 -1.500 1.500H4a1.500 1.500 0 0 1 -1.500 -1.500V6a1.500 1.500 0 0 1 1.500 -1.500zM8 21h8', stroke: 2 },
    { d: 'M9 11a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z', fill: true },
  ],
  aloud: [
    { d: 'M4 5h12a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2H9l-4 3.5V16H4a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2zM21 8.5a5 5 0 0 1 0 4.5', stroke: 2 },
  ],
  bar: [
    { d: 'M5 8.5h14a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z', stroke: 2 },
  ],
  back: [
    { d: 'M15 5l-7 7 7 7', stroke: 2 },
  ],
  camera: [
    { d: 'M4 8h3.500l1.500-2.500h6L16.500 8H20a1.500 1.500 0 0 1 1.500 1.500v8A1.500 1.500 0 0 1 20 19H4a1.500 1.500 0 0 1-1.500-1.500v-8A1.500 1.500 0 0 1 4 8z', stroke: 2 },
    { d: 'M9 13a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z', stroke: 2 },
  ],
  clip: [
    { d: 'M20 11.5 12 19.5a5 5 0 0 1-7-7l8.5-8.5a3.5 3.5 0 0 1 5 5L10 17.5a2 2 0 0 1-3-3l7.5-7.5', stroke: 2 },
  ],
  clock: [
    { d: 'M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0z', stroke: 2 },
    { d: 'M12 7v5l3 2', stroke: 2 },
  ],
  close: [
    { d: 'M6 6l12 12M18 6 6 18', stroke: 2 },
  ],
  copy: [
    { d: 'M10 8h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2z', stroke: 2 },
    { d: 'M16 8V6a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h2', stroke: 2 },
  ],
  edit: [
    { d: 'M4.5,19.5l1,-4.5l10.5,-10.5l3.5,3.5l-10.5,10.5zM13.5,7l3.5,3.5', stroke: 2 },
  ],
  expand: [
    { d: 'M8 4H4v4M16 4h4v4M8 20H4v-4M16 20h4v-4', stroke: 2 },
  ],
  fold: [
    { d: 'M4 8h4V4M20 8h-4V4M4 16h4v4M20 16h-4v4', stroke: 2 },
  ],
  gear: [
    { d: 'M10.11 5.16L10.34 2.34L13.66 2.34L13.89 5.16L15.50 5.82L17.66 4.00L20.00 6.34L18.18 8.50L18.84 10.11L21.66 10.34L21.66 13.66L18.84 13.89L18.18 15.50L20.00 17.66L17.66 20.00L15.50 18.18L13.89 18.84L13.66 21.66L10.34 21.66L10.11 18.84L8.50 18.18L6.34 20.00L4.00 17.66L5.82 15.50L5.16 13.89L2.34 13.66L2.34 10.34L5.16 10.11L5.82 8.50L4.00 6.34L6.34 4.00L8.50 5.82z', stroke: 2 },
    { d: 'M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z', stroke: 2 },
  ],
  globe: [
    { d: 'M3 12a9 9 0 1 0 18 0a9 9 0 1 0 -18 0z', stroke: 2 },
    { d: 'M3 12h18M12 3c3 3.5 3 14.5 0 18M12 3c-3 3.5-3 14.5 0 18', stroke: 2 },
  ],
  home: [
    { d: 'M4 11l8-7 8 7M6 9.500V20h12V9.500M10 20v-6h4v6', stroke: 2 },
  ],
  insert: [
    { d: 'M12 3v12M7 10l5 5 5-5M4 20h16', stroke: 2 },
  ],
  menu: [
    { d: 'M12 5.500v.01M12 12v.01M12 18.500v.01', stroke: 3 },
  ],
  mic: [
    { d: 'M12 3h0a3 3 0 0 1 3 3v5a3 3 0 0 1 -3 3h-0a3 3 0 0 1 -3 -3v-5a3 3 0 0 1 3 -3z', stroke: 2 },
    { d: 'M5 11a7 7 0 0 0 14 0M12 18v3', stroke: 2 },
  ],
  open: [
    { d: 'M14 4h6v6M20 4l-9 9M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5', stroke: 2 },
  ],
  send: [
    { d: 'M21 3 10 14M21 3l-7 18-4-7-7-4z', stroke: 2 },
  ],
  sound: [
    { d: 'M4 9v6h4l5 4V5L8 9zM16 9a4 4 0 0 1 0 6M18.5 6.5a8 8 0 0 1 0 11', stroke: 2 },
  ],
  stop: [
    { d: 'M8 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2z', fill: true },
  ],
  text: [
    { d: 'M6,3.5h12a1.5,1.5 0 0 1 1.5,1.5v14a1.5,1.5 0 0 1 -1.5,1.5h-12a1.5,1.5 0 0 1 -1.5,-1.5v-14a1.5,1.5 0 0 1 1.5,-1.5zM8.5,8.5h7M8.5,12h7M8.5,15.5h4', stroke: 2 },
  ],
});

/** The robots an assistant can look like (robots.js), in the order of their numbers. */
const ROBOTS = Object.freeze([
  [
    { d: 'M12 2a1.3 1.3 0 0 1 .7 2.4V6H17a3 3 0 0 1 3 3v7a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3V9a3 3 0 0 1 3-3h4.3V4.4A1.3 1.3 0 0 1 12 2zM8.5 10.5a1.6 1.6 0 1 0 0 3.2 1.6 1.6 0 0 0 0-3.2zm7 0a1.6 1.6 0 1 0 0 3.2 1.6 1.6 0 0 0 0-3.2zM9 15.8v1.2h6v-1.2z', fill: true, evenOdd: true },
    { d: 'M1.5 11h1.5v4H1.5zM21 11h1.5v4H21z', fill: true },
  ],
  [
    { d: 'M12 4a8 8 0 0 1 8 8v4a4 4 0 0 1-4 4H8a4 4 0 0 1-4-4v-4a8 8 0 0 1 8-8zM6.5 11v3.5h11V11zm2 .9h2v1.700h-2zm5 0h2v1.700h-2z', fill: true, evenOdd: true },
    { d: 'M7 1.5l2 2.5-1 .8-2-2.5zM17 1.5l1 .8-2 2.5-1-.8z', fill: true },
  ],
  [
    { d: 'M6 5h12a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-3l-3 3-3-3H6a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2zm2.8 4a2 2 0 1 0 0 4 2 2 0 0 0 0-4zm6.4 0a2 2 0 1 0 0 4 2 2 0 0 0 0-4zM9.5 14.5v1.2h5v-1.2z', fill: true, evenOdd: true },
    { d: 'M11.3 1.5h1.4V4h-1.4z', fill: true },
  ],
  [
    { d: 'M9 5h6a6 6 0 0 1 6 6v3a6 6 0 0 1-6 6H9a6 6 0 0 1-6-6v-3a6 6 0 0 1 6-6zM8 9.500v4h2.200v-4zM13.800 9.500v4H16v-4zM9 15.700v1.300h6v-1.300z', fill: true, evenOdd: true },
    { d: 'M8 1.500h1.400V4H8zM14.600 1.500H16V4h-1.400z', fill: true },
  ],
  [
    { d: 'M7 4h10l4 5v7l-4 4H7l-4-4V9zM7 9.500v4.500h10V9.500zM9.500 10.600a1.200 1.200 0 1 0 0 2.400 1.200 1.200 0 0 0 0-2.400zM14.500 10.600a1.200 1.200 0 1 0 0 2.400 1.200 1.200 0 0 0 0-2.400z', fill: true, evenOdd: true },
    { d: 'M11.300 1h1.400v2h-1.400z', fill: true },
  ],
  [
    { d: 'M12 3a9 9 0 1 1 0 18 9 9 0 0 1 0-18zM12 7.500a4 4 0 1 0 0 8 4 4 0 0 0 0-8zM12 9.700a1.800 1.800 0 1 0 0 3.600 1.800 1.800 0 0 0 0-3.600zM8.500 17.200v1.200h7v-1.200z', fill: true, evenOdd: true },
    { d: 'M11.300 0.500h1.400V2h-1.400z', fill: true },
  ],
]);

/** Paths as an SVG element's text. size: px, "" leaves it to the page's CSS. */
function svg(paths, size = 24) {
  const attributes = (p) =>
    p.fill
      ? `fill="currentColor"${p.evenOdd ? ' fill-rule="evenodd"' : ''}`
      : `fill="none" stroke="currentColor" stroke-width="${p.stroke}" stroke-linecap="round" stroke-linejoin="round"`;
  const wide = size === '' ? '' : ` width="${size}" height="${size}"`;
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"${wide}>${paths.map((p) => `<path d="${p.d}" ${attributes(p)}/>`).join('')}</svg>`;
}

/** An icon by its name ("" for a name there is none of). */
const icon = (name, size) => (ICONS[name] ? svg(ICONS[name], size) : '');

const robot = (image, size) => svg(ROBOTS[((image % ROBOTS.length) + ROBOTS.length) % ROBOTS.length], size);

module.exports = { ICONS, ROBOTS, svg, icon, robot };
