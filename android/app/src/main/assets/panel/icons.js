// Line icons, inline so nothing is loaded from anywhere else.
const SVG = 'http://www.w3.org/2000/svg';

const path = (d) => ['path', { d }];
const rect = (x, y, width, height, rx) => ['rect', { x, y, width, height, rx }];
const circle = (cx, cy, r) => ['circle', { cx, cy, r }];

const ICONS = {
  download: [path('M12 4v11'), path('m7 10 5 5 5-5'), path('M5 20h14')],
  library: [rect(3, 4, 18, 16, 3), path('M3 9h18'), path('M8 4v5M16 4v5')],
  sources: [
    path('M10 14a4 4 0 0 0 5.66 0l3-3a4 4 0 0 0-5.66-5.66l-1 1'),
    path('M14 10a4 4 0 0 0-5.66 0l-3 3a4 4 0 0 0 5.66 5.66l1-1'),
  ],
  settings: [path('M4 7h10M18 7h2M4 17h4M12 17h8'), circle(16, 7, 2), circle(10, 17, 2)],
  pause: [path('M9 6v12M15 6v12')],
  play: [path('M8 5.5v13a1 1 0 0 0 1.5.86l10.5-6.5a1 1 0 0 0 0-1.72L9.5 4.64A1 1 0 0 0 8 5.5Z')],
  retry: [path('M4 12a8 8 0 0 1 14-5.3L20 9'), path('M20 4v5h-5'), path('M20 12a8 8 0 0 1-14 5.3L4 15'), path('M4 20v-5h5')],
  x: [path('M6 6l12 12M18 6 6 18')],
  check: [path('m5 12.5 4.5 4.5L19 7.5')],
  chevronDown: [path('m6 9 6 6 6-6')],
  chevronLeft: [path('m15 6-6 6 6 6')],
  clock: [circle(12, 12, 8.5), path('M12 7.5V12l3 2')],
  alert: [path('M12 4 2.8 19.5h18.4Z'), path('M12 10v4M12 17h.01')],
  trash: [path('M4 7h16M10 11v6M14 11v6'), path('M6 7l1 12a2 2 0 0 0 2 2h6a2 2 0 0 0 2-2l1-12'), path('M9 7V4h6v3')],
  plus: [path('M12 5v14M5 12h14')],
  eye: [path('M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12Z'), circle(12, 12, 3)],
  eyeOff: [
    path('M3 3l18 18'),
    path('M10.6 5.6A10 10 0 0 1 12 5.5c6 0 9.5 6.5 9.5 6.5a17 17 0 0 1-3 3.7M6.3 6.9C3.9 8.6 2.5 12 2.5 12S6 18.5 12 18.5c1.6 0 3-.4 4.2-1'),
    path('M9.9 9.9a3 3 0 0 0 4.2 4.2'),
  ],
  copy: [rect(8, 8, 12, 12, 2.5), path('M16 8V6a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h2')],
  drive: [rect(3, 13, 18, 7, 2), path('M5 13 7.5 5h9L19 13'), path('M7 16.5h.01M10 16.5h.01')],
  wifiOff: [
    path('M3 3l18 18'),
    path('M8.5 16.5a5 5 0 0 1 7 0M5 13a10 10 0 0 1 4-2.4M14.5 10.7A10 10 0 0 1 19 13M2 9.5a15 15 0 0 1 4.2-2.7M11 5.6a15 15 0 0 1 11 3.9'),
    path('M12 20h.01'),
  ],
  refresh: [path('M20 12a8 8 0 1 1-2.3-5.6L20 8.5'), path('M20 4v4.5h-4.5')],
  external: [path('M14 4h6v6M20 4l-9 9'), path('M18 14v4a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4')],
  file: [path('M6 3h8l5 5v11a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z'), path('M14 3v5h5M8 13h8M8 17h5')],
  server: [rect(3, 4, 18, 7, 2), rect(3, 13, 18, 7, 2), path('M7 7.5h.01M7 16.5h.01')],
};

export function icon(name) {
  const svg = document.createElementNS(SVG, 'svg');
  const attributes = {
    viewBox: '0 0 24 24',
    fill: 'none',
    stroke: 'currentColor',
    'stroke-width': '1.8',
    'stroke-linecap': 'round',
    'stroke-linejoin': 'round',
    'aria-hidden': 'true',
    focusable: 'false',
    'data-key': 'icon-' + name,
  };
  for (const [key, value] of Object.entries(attributes)) svg.setAttribute(key, value);
  for (const [tag, props] of ICONS[name]) {
    const child = document.createElementNS(SVG, tag);
    for (const [key, value] of Object.entries(props)) child.setAttribute(key, value);
    svg.append(child);
  }
  return svg;
}
