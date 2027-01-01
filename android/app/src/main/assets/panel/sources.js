// Manifest addresses, debrid services and torrents. Edits go to a draft shared with Settings.
import { h, button, callout } from './dom.js';
import { icon } from './icons.js';

const GROUPS = [
  ['torrentioManifestUrls', 'Torrentio', 'sources', 'One address per debrid service you configure on Torrentio.'],
  ['cometManifestUrls', 'Comet', 'sources', 'A hosted Comet add-on.'],
  ['localCometManifestUrls', 'Local Comet', 'server', 'A Comet you run on your own network.'],
];

/** Keeps the host readable and hides the path, which may hold private keys. */
function mask(url) {
  try {
    const parsed = new URL(url);
    return `${parsed.host}/${'•'.repeat(10)}${parsed.pathname.endsWith('/manifest.json') ? '/manifest.json' : ''}`;
  } catch {
    return '•'.repeat(16);
  }
}

function urlRow(key, url, index, ui) {
  const id = `${key}:${url}`;
  const shown = ui.revealed.has(id);
  return h(
    'li',
    { class: 'url-row', 'data-key': url },
    h('span', { class: 'url-row__text' + (shown ? ' url-row__text--revealed' : '') }, shown ? url : mask(url)),
    h(
      'button',
      { type: 'button', class: 'btn btn--icon btn--sm btn--ghost', 'data-action': 'url-reveal', 'data-id': id, 'aria-label': `${shown ? 'Hide' : 'Show'} address ${index + 1}`, 'aria-pressed': String(shown) },
      icon(shown ? 'eyeOff' : 'eye'),
    ),
    h(
      'button',
      { type: 'button', class: 'btn btn--icon btn--sm btn--ghost', 'data-action': 'url-remove', 'data-group': key, 'data-url': url, 'aria-label': `Remove address ${index + 1}` },
      icon('trash'),
    ),
  );
}

function group([key, name, iconName, description], app) {
  const urls = app.value(key);
  const error = app.ui.errors[key];
  return h(
    'section',
    { class: 'card', 'aria-labelledby': `${key}-title`, 'data-key': key },
    h(
      'div',
      { class: 'source-head' },
      h('span', { class: 'source-icon' }, icon(iconName)),
      h('div', { class: 'grow' }, h('h2', { class: 'card__title', id: `${key}-title` }, name), h('p', { class: 'card__desc' }, description)),
      h('span', { class: 'badge tabular' }, urls.length),
    ),
    urls.length ? h('ul', { class: 'url-list' }, urls.map((url, i) => urlRow(key, url, i, app.ui))) : h('p', { class: 'hint' }, 'No addresses yet.'),
    h(
      'form',
      { class: 'field', 'data-submit': 'url-add', 'data-group': key, novalidate: true },
      h('label', { class: 'sr-only', for: `${key}-new` }, `Add a ${name} manifest address`),
      h(
        'div',
        { class: 'input-group' },
        h('input', {
          id: `${key}-new`,
          class: 'input mono small',
          type: 'url',
          autocomplete: 'off',
          spellcheck: 'false',
          placeholder: 'https://…/manifest.json',
          value: app.ui.urls[key] || '',
          'data-input': 'url-text',
          'data-group': key,
          'aria-invalid': error ? 'true' : null,
        }),
        h('button', { type: 'submit', class: 'btn btn--primary btn--icon', 'aria-label': `Add to ${name}` }, icon('plus')),
      ),
      error && h('p', { class: 'hint error-text', role: 'alert' }, error),
    ),
  );
}

export function view(app) {
  const chosen = app.value('debridServices');
  return [
    h('p', { class: 'section__hint' }, 'Add-on manifest addresses can hold private keys. They stay hidden until you tap the eye.'),
    GROUPS.map((g) => group(g, app)),
    h(
      'section',
      { class: 'card', 'aria-labelledby': 'debrid-title', 'data-key': 'debrid' },
      h('h2', { class: 'card__title', id: 'debrid-title' }, 'Debrid services'),
      h('p', { class: 'card__desc' }, 'Turn on the ones you have an account with.'),
      h(
        'div',
        { class: 'chips', role: 'group', 'aria-labelledby': 'debrid-title' },
        app.config.debridOptions.map((name) => {
          const on = chosen.includes(name);
          return h(
            'button',
            { type: 'button', class: 'chip', 'aria-pressed': String(on), 'data-action': 'debrid', 'data-name': name, 'data-key': name },
            on && icon('check'),
            name,
          );
        }),
      ),
    ),
    h(
      'section',
      { class: 'card', 'aria-label': 'Torrents', 'data-key': 'torrents' },
      h(
        'label',
        { class: 'switch-row' },
        h(
          'span',
          { class: 'switch-row__text' },
          h('span', { class: 'card__title' }, 'Torrents'),
          h('span', { class: 'card__desc' }, 'Off by default. Download from peers when debrid has nothing; debrid is tried first.'),
        ),
        h('input', { type: 'checkbox', role: 'switch', class: 'switch', checked: app.value('allowTorrents'), 'data-change': 'flag', 'data-name': 'allowTorrents' }),
      ),
      app.value('allowTorrents') &&
        callout('warn', 'Your IP address is visible to others sharing the file. Upload is capped at 1 MB/s and stops when the file is complete.'),
    ),
  ];
}

export const actions = {
  'url-reveal': (app, el) => {
    const { revealed } = app.ui;
    if (!revealed.delete(el.dataset.id)) revealed.add(el.dataset.id);
    app.render();
  },
  'url-remove': (app, el) => {
    const { group: key, url } = el.dataset;
    app.edit(key, app.value(key).filter((u) => u !== url));
  },
  'url-text': (app, el) => {
    app.ui.urls[el.dataset.group] = el.value;
    if (app.ui.errors[el.dataset.group]) {
      delete app.ui.errors[el.dataset.group];
      app.render();
    }
  },
  'url-add': (app, form) => {
    const key = form.dataset.group;
    const value = (app.ui.urls[key] || '').trim();
    // The same rule the app applies: http or https, and a manifest.json.
    if (!/^https?:\/\/\S+$/i.test(value) || !value.toLowerCase().includes('manifest.json')) {
      app.ui.errors[key] = 'Paste a full http or https address to a manifest.json.';
    } else if (app.value(key).includes(value)) {
      app.ui.errors[key] = 'This address is already added.';
    } else {
      delete app.ui.errors[key];
      app.ui.urls[key] = '';
      app.edit(key, [...app.value(key), value]);
      return;
    }
    app.render();
  },
  debrid: (app, el) => {
    const chosen = app.value('debridServices');
    const name = el.dataset.name;
    app.edit('debridServices', chosen.includes(name) ? chosen.filter((n) => n !== name) : [...chosen, name]);
  },
};
