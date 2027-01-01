// Building and updating the page. Text from outside only ever goes in as text nodes or
// attribute values; nothing is parsed as HTML.
import { icon } from './icons.js';

/** Properties that live on the element rather than in its attributes. */
const PROPERTIES = new Set(['value', 'checked', 'indeterminate']);

export function h(tag, props, ...children) {
  const element = document.createElement(tag);
  for (const [name, value] of Object.entries(props || {})) {
    if (value === undefined || value === null) continue;
    if (PROPERTIES.has(name)) {
      element[name] = value;
      (element.props ??= {})[name] = value;
    } else if (value !== false) {
      element.setAttribute(name, value === true ? '' : String(value));
    }
  }
  for (const child of children.flat(Infinity)) {
    if (child === undefined || child === null || child === false || child === '') continue;
    element.append(child instanceof Node ? child : String(child));
  }
  return element;
}

const keyOf = (node) => (node.nodeType === 1 ? node.getAttribute('data-key') : null);

const sameKind = (a, b) => a.nodeType === b.nodeType && a.nodeName === b.nodeName && keyOf(a) === keyOf(b);

function update(old, next) {
  if (old.nodeType === 3) {
    if (old.nodeValue !== next.nodeValue) old.nodeValue = next.nodeValue;
    return;
  }
  for (const { name } of [...old.attributes]) {
    // "style" is set below from data-width, not from markup.
    if (name !== 'style' && !next.hasAttribute(name)) old.removeAttribute(name);
  }
  for (const { name, value } of [...next.attributes]) {
    if (old.getAttribute(name) !== value) old.setAttribute(name, value);
  }
  patch(old, [...next.childNodes]);
  for (const [name, value] of Object.entries(next.props || {})) {
    if (old[name] !== value) old[name] = value;
  }
}

/** Makes [parent] hold [nodes], keeping the elements that are still there (and their focus). */
export function patch(parent, nodes) {
  nodes = nodes.flat(Infinity).filter(Boolean);
  nodes.forEach((next, index) => {
    let old = parent.childNodes[index];
    if (old && !sameKind(old, next)) {
      const key = keyOf(next);
      const moved = key && [...parent.childNodes].slice(index + 1).find((node) => sameKind(node, next));
      if (moved) parent.insertBefore(moved, old);
      old = moved || null;
    }
    if (old) update(old, next);
    else parent.insertBefore(next, parent.childNodes[index] || null);
  });
  while (parent.childNodes.length > nodes.length) parent.lastChild.remove();
}

/** Widths go through the CSSOM: the content policy forbids style attributes in markup. */
export function applyWidths(root) {
  for (const element of root.querySelectorAll('[data-width]')) {
    element.style.width = element.getAttribute('data-width') + '%';
  }
}

// ---------------------------------------------------------------------------
// Shared pieces
// ---------------------------------------------------------------------------

export function bytes(count) {
  if (!count || count < 0) return '0 MB';
  const gb = count / 1024 ** 3;
  if (gb >= 100) return `${Math.round(gb)} GB`;
  if (gb >= 1) return `${gb.toFixed(1)} GB`;
  return `${Math.max(1, Math.round(count / 1024 ** 2))} MB`;
}

export const plural = (count, word) => `${count} ${word}${count === 1 ? '' : 's'}`;

export const button = (label, { action, iconName, kind, ...props } = {}) =>
  h(
    'button',
    { type: 'button', class: 'btn' + (kind ? ' ' + kind : ''), 'data-action': action, ...props },
    iconName && icon(iconName),
    label,
  );

export const badge = (label, kind, lead) => h('span', { class: 'badge' + (kind ? ' badge--' + kind : '') }, lead, label);

export const callout = (kind, ...content) =>
  h('div', { class: 'callout callout--' + kind }, icon('alert'), h('span', { class: 'grow break' }, content));

export const progress = (label, percent, { large, ok, playable } = {}) =>
  h(
    'div',
    {
      class: 'progress' + (large ? ' progress--lg' : '') + (ok ? ' progress--ok' : ''),
      role: 'progressbar',
      'aria-label': label,
      'aria-valuemin': 0,
      'aria-valuemax': 100,
      'aria-valuenow': percent,
    },
    h('div', { class: 'progress__bar', 'data-width': percent ?? 0 }),
    playable !== undefined && playable !== null && h('div', { class: 'progress__playable', 'data-width': playable }),
  );

/** Posters that did not load, so the title card takes their place. */
export const brokenImages = new Set();

export function poster(url, title, size) {
  const shown = url && !brokenImages.has(url);
  return h(
    'div',
    { class: `poster poster--${size}` + (shown ? '' : ' poster--fallback'), 'data-key': 'poster' },
    shown
      ? h('img', { src: url, alt: '', loading: 'lazy', referrerpolicy: 'no-referrer' })
      : h('span', { 'aria-hidden': 'true' }, title),
  );
}

export const state = ({ iconName, tone, title, text, role, children }) =>
  h(
    'section',
    { class: 'state', role },
    h('div', { class: 'state__icon' + (tone ? ' state__icon--' + tone : '') }, icon(iconName)),
    h('h2', null, title),
    h('p', null, text),
    children,
  );
