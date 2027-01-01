import { request } from './api.js';
import { h, patch, applyWidths, brokenImages, button, callout, state } from './dom.js';
import { icon } from './icons.js';
import * as downloads from './downloads.js';
import * as library from './library.js';
import * as sources from './sources.js';
import * as settings from './settings.js';
import * as log from './log.js';

const POLL_MS = 3000;

// "source" names the document a view needs besides /api/state.
const ROUTES = {
  downloads: { title: 'Downloads', view: downloads, nav: 'download' },
  library: { title: 'Library', view: library, nav: 'library', source: 'library' },
  sources: { title: 'Sources', view: sources, nav: 'sources', source: 'config' },
  settings: { title: 'Settings', view: settings, nav: 'settings', source: 'config' },
  log: { title: 'Log', view: log, source: 'log' },
};

const actions = Object.assign({}, downloads.actions, library.actions, sources.actions, settings.actions, log.actions);

const $ = (id) => document.getElementById(id);

const app = {
  route: 'downloads',
  data: null,
  library: null,
  config: null,
  log: null,
  /** Why the last request for the view's documents failed, if it did. */
  failure: null,
  busy: false,
  /** Settings changed on the phone and not yet saved. */
  draft: {},
  ui: { open: new Map(), selected: new Set(), revealed: new Set(), urls: {}, errors: {} },

  value(name) {
    return name in this.draft ? this.draft[name] : this.config.config[name];
  },

  edit(name, value) {
    if (JSON.stringify(value) === JSON.stringify(this.config.config[name])) delete this.draft[name];
    else this.draft[name] = value;
    this.render();
  },

  dirty() {
    return Object.keys(this.draft).length > 0;
  },

  render,

  toast(message) {
    const box = $('toast');
    box.textContent = message;
    box.hidden = !message;
    clearTimeout(this.toastTimer);
    this.toastTimer = setTimeout(() => (box.hidden = true), 4000);
  },

  async copy(text) {
    // The clipboard API needs https, which the TV does not have.
    let copied = false;
    try {
      await navigator.clipboard.writeText(text);
      copied = true;
    } catch {
      const area = h('textarea', { class: 'sr-only', value: text, readonly: true });
      document.body.append(area);
      area.select();
      copied = document.execCommand('copy');
      area.remove();
    }
    this.toast(copied ? 'Copied' : 'Copying is blocked; select the text instead.');
  },

  confirm({ title, body, confirm, dismiss = 'Cancel' }) {
    const dialog = $('dialog');
    dialog.replaceChildren(
      h(
        'form',
        { method: 'dialog', class: 'dialog__body' },
        h('h2', { id: 'dialog-title' }, title),
        h('p', { class: 'break' }, body),
        h(
          'div',
          { class: 'row row--wrap row--between' },
          h('button', { class: 'btn', value: 'no', autofocus: true }, dismiss),
          h('button', { class: 'btn btn--danger-solid', value: 'yes' }, confirm),
        ),
      ),
    );
    dialog.returnValue = '';
    dialog.showModal();
    return new Promise((done) => dialog.addEventListener('close', () => done(dialog.returnValue === 'yes'), { once: true }));
  },

  /** An action: shows what the TV says, then reads everything again. */
  async post(path, body, message, { discard } = {}) {
    if (this.busy) return false;
    this.busy = true;
    render();
    let ok = false;
    try {
      const reply = await request('POST', path, body);
      ok = reply.ok;
      this.toast(message || reply.message);
      if (ok && discard) this.draft = {};
    } catch (error) {
      this.toast(error.message);
    }
    this.busy = false;
    await this.refresh();
    return ok;
  },

  /** Reads the state and the current view's document. */
  async refresh() {
    await Promise.all([poll(), load()]);
  },
};

async function load() {
  const source = ROUTES[app.route].source;
  if (!source) return;
  try {
    app[source] = await request('GET', '/api/' + source);
    app.failure = null;
  } catch (error) {
    app.failure = error;
  }
  render();
}

let polling = null;
let pollFailure = null;

/** One request at a time; a second caller waits for the one in flight and then asks again. */
async function poll() {
  while (polling) await polling;
  polling = (async () => {
    const before = app.data?.download;
    try {
      const data = await request('GET', '/api/state');
      const came = pollFailure !== null;
      app.data = data;
      pollFailure = null;
      const after = data.download;
      const changed = before?.key !== after?.key || before?.status !== after?.status;
      // The library only changes when a download does; the rest is read again on reconnect.
      if (came || (changed && app.route === 'library')) await load();
    } catch (error) {
      pollFailure = error;
    }
    render();
  })();
  await polling;
  polling = null;
}

function problemView(error) {
  const offline = error.status === 0;
  return state({
    iconName: offline ? 'wifiOff' : 'alert',
    tone: offline ? 'warn' : 'danger',
    role: 'alert',
    title: offline ? 'Server offline' : 'Something went wrong',
    text: offline
      ? "The app on the TV isn't answering. Check that the TV is on, reachable from this device, and that the server is running."
      : error.message,
    children: button('Try again', { action: 'reload', iconName: 'retry', kind: 'btn--primary' }),
  });
}

function skeleton() {
  const bar = (size) => h('div', { class: 'skeleton', 'data-width': size, 'data-bar': true });
  const card = (key) =>
    h('div', { class: 'card', 'aria-hidden': 'true', 'data-key': key }, h('div', { class: 'row' }, h('div', { class: 'skeleton poster poster--md' }), h('div', { class: 'stack grow' }, bar(70), bar(40), bar(100))));
  return h('div', { class: 'stack stack--lg', role: 'status', 'data-key': 'loading' }, h('span', { class: 'sr-only' }, 'Loading…'), card(1), card(2), card(3));
}

function saveBar() {
  if (!app.dirty() || !['sources', 'settings'].includes(app.route)) return null;
  const invalid = 'cacheMaxGb' in app.draft && !settings.validCache(app.draft.cacheMaxGb);
  return h(
    'div',
    { class: 'save-bar', role: 'region', 'aria-label': 'Unsaved changes', 'data-key': 'save' },
    h('span', null, invalid ? 'Fix the cache size to save' : 'Unsaved changes'),
    h(
      'div',
      { class: 'row' },
      button('Discard', { action: 'discard', kind: 'btn--sm btn--ghost' }),
      button(app.busy ? 'Saving…' : 'Save', { action: 'save', kind: 'btn--sm btn--primary', disabled: invalid || app.busy }),
    ),
  );
}

function footer() {
  const version = app.data?.version;
  return [
    h('span', null, `Offseason${version ? ' ' + version : ''}`),
    h(
      'span',
      null,
      'Based on ',
      h('a', { href: 'https://github.com/heroiamarelo1/Local-Cache', target: '_blank', rel: 'noopener noreferrer' }, h('u', null, 'Local Cache by heroiamarelo1')),
    ),
  ];
}

function render() {
  const route = ROUTES[app.route];
  const document_ = route.source ? app[route.source] : app.data;
  const failure = route.source ? app.failure || pollFailure : pollFailure;

  const current = app.route === 'log' ? 'settings' : app.route;
  patch(
    $('nav'),
    Object.entries(ROUTES)
      .filter(([, r]) => r.nav)
      .map(([name, r]) =>
        h('li', null, h('a', { class: 'nav__link', href: '#' + name, 'aria-current': current === name ? 'page' : null }, h('span', { class: 'nav__icon' }, icon(r.nav)), r.title)),
      ),
  );
  $('title').textContent = route.title;
  document.title = `${route.title} · Offseason`;

  const engineError = app.data?.engineError;
  patch($('notices'), [
    failure &&
      document_ &&
      h('div', { class: 'banner', 'data-key': 'banner' }, callout('warn', failure.status === 0 ? 'The TV is not answering. What you see may be out of date.' : failure.message)),
    engineError && h('div', { 'data-key': 'engine' }, callout('danger', `Torrent engine failed to load on this device: ${engineError}`)),
  ]);

  let content;
  if (document_) content = [...route.view.view(app).flat(Infinity), saveBar()];
  else if (failure) content = [problemView(failure)];
  else content = [skeleton()];
  const view = $('view');
  // A different view starts from nothing, so no element is carried across.
  if (view.dataset.route !== app.route) {
    view.replaceChildren();
    view.dataset.route = app.route;
  }
  patch(view, content);
  patch($('footer'), footer());
  applyWidths(view);
}

function route() {
  const name = location.hash.slice(1);
  const fallback = location.pathname.startsWith('/logs') ? 'log' : 'downloads';
  const next = Object.hasOwn(ROUTES, name) ? name : fallback;
  const moved = next !== app.route;
  app.route = next;
  app.failure = null;
  render();
  if (moved) {
    window.scrollTo(0, 0);
    $('title').focus({ preventScroll: true });
  }
  load();
}

Object.assign(actions, {
  reload: (a) => a.refresh(),
  toggle: (a, el) => {
    a.ui.open.set(el.dataset.id, el.dataset.open !== 'true');
    a.render();
  },
  copy: (a, el) => a.copy(el.dataset.text),
  discard: (a) => {
    a.draft = {};
    a.ui.errors = {};
    a.render();
  },
  save: async (a) => {
    if (a.busy) return;
    a.busy = true;
    a.render();
    try {
      const reply = await request('PUT', '/api/config', a.draft);
      a.config = await request('GET', '/api/config');
      a.draft = {};
      a.toast(reply.message);
    } catch (error) {
      // The draft stays, so nothing typed is lost.
      a.toast(error.message);
    }
    a.busy = false;
    a.render();
  },
});

const run = (name, element) => actions[name]?.(app, element);

document.addEventListener('click', (event) => {
  const element = event.target.closest('[data-action]');
  if (element && !element.disabled) run(element.dataset.action, element);
});
document.addEventListener('change', (event) => event.target.dataset.change && run(event.target.dataset.change, event.target));
document.addEventListener('input', (event) => event.target.dataset.input && run(event.target.dataset.input, event.target));
document.addEventListener('submit', (event) => {
  const name = event.target.dataset.submit;
  if (!name) return;
  event.preventDefault();
  run(name, event.target);
});
// "error" does not bubble, so it is caught on the way down.
document.addEventListener(
  'error',
  (event) => {
    if (event.target.tagName !== 'IMG' || !event.target.closest('.poster')) return;
    brokenImages.add(event.target.getAttribute('src'));
    render();
  },
  true,
);
window.addEventListener('hashchange', route);
window.addEventListener('beforeunload', (event) => {
  if (app.dirty()) event.preventDefault();
});

async function tick() {
  if (!document.hidden || !app.data) await poll();
  setTimeout(tick, POLL_MS);
}

document.addEventListener('visibilitychange', () => !document.hidden && app.refresh());

route();
tick();
