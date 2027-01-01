import { h, badge, button, bytes, callout } from './dom.js';
import { icon } from './icons.js';

const QUALITY = [
  ['1080p', '1080p', 'Leaves out 4K releases.'],
  ['4k_sound', '4K, high quality sound', 'Allows 4K and prefers lossless audio. Needs a fast drive and connection.'],
];

const SPEEDS = [
  ['fastest', 'Fastest', 'Takes a debrid-cached stream as soon as one answers, if a debrid service is on. Otherwise waits like Fast.'],
  ['fast', 'Fast', 'Waits up to 8 seconds for the add-ons.'],
  ['complete', 'Complete', 'Gives each add-on up to 30 seconds and lists more results. Slowest.'],
];

export const MIN_GB = 1;
export const MAX_GB = 4096;

export const validCache = (value) => /^\d+$/.test(String(value)) && +value >= MIN_GB && +value <= MAX_GB;

function toggle(app, name, title, hint) {
  return h(
    'label',
    { class: 'switch-row', 'data-key': name },
    h('span', { class: 'switch-row__text' }, h('span', { class: 'label' }, title), h('span', { class: 'hint' }, hint)),
    h('input', { type: 'checkbox', role: 'switch', class: 'switch', checked: app.value(name), 'data-change': 'flag', 'data-name': name }),
  );
}

function playback(app) {
  const quality = app.value('streamQuality');
  const speed = app.value('resultMode');
  return h(
    'section',
    { class: 'card', 'aria-labelledby': 'playback-title', 'data-key': 'playback' },
    h('h2', { class: 'card__title', id: 'playback-title' }, 'Playback'),
    h(
      'fieldset',
      { class: 'plain stack' },
      h('legend', { class: 'label' }, 'Stream quality'),
      QUALITY.map(([value, title, description]) =>
        h(
          'label',
          { class: 'option', 'data-key': value },
          h('input', { type: 'radio', name: 'quality', checked: quality === value, 'data-change': 'choice', 'data-name': 'streamQuality', 'data-value': value }),
          h('span', { class: 'option__body' }, h('span', { class: 'option__title' }, title), h('span', { class: 'hint' }, description)),
        ),
      ),
    ),
    h(
      'fieldset',
      { class: 'plain stack' },
      h('legend', { class: 'label' }, 'Result speed'),
      h(
        'div',
        { class: 'segmented' },
        SPEEDS.map(([value, title]) =>
          h(
            'label',
            { 'data-key': value },
            h('input', { type: 'radio', name: 'speed', checked: speed === value, 'data-change': 'choice', 'data-name': 'resultMode', 'data-value': value }),
            h('span', null, title),
          ),
        ),
      ),
      h('p', { class: 'hint' }, SPEEDS.find(([value]) => value === speed)?.[2]),
    ),
    h('hr', { class: 'divider' }),
    toggle(app, 'autoNextEpisode', 'Auto-download next episode', 'Queues the episode after one you started watching.'),
    toggle(app, 'startWithTv', 'Start with the TV', 'The server starts when the TV turns on, unless you stopped it in the app.'),
  );
}

function storage(app) {
  const { config } = app;
  const internal = config.storage.mode === 'internal';
  const value = app.value('cacheMaxGb');
  const invalid = !validCache(value);
  return h(
    'section',
    { class: 'card', 'aria-labelledby': 'storage-title', 'data-key': 'storage' },
    h('h2', { class: 'card__title', id: 'storage-title' }, 'Storage'),
    h('p', { class: 'card__desc' }, 'Changing storage applies at once; it does not wait for Save.'),
    config.storage.problem && callout('danger', config.storage.problem),
    config.drives.length === 0 && h('p', { class: 'hint' }, 'No USB drive found. Plug one into the TV, then reload this page.'),
    h(
      'ul',
      { class: 'file-list' },
      config.drives.map((d) =>
        h(
          'li',
          { class: 'card card--tight', 'data-key': d.path },
          h(
            'div',
            { class: 'row row--between row--wrap' },
            h(
              'div',
              { class: 'grow' },
              h('div', { class: 'option__title' }, d.label, d.selected && badge('In use', 'ok', icon('check'))),
              h('p', { class: 'hint' }, [d.fsType, `${bytes(d.freeBytes)} free`].filter(Boolean).join(' · ')),
              h('p', { class: 'hint mono small break' }, d.path),
            ),
            !d.selected && button('Use this drive', { action: 'drive', kind: 'btn--sm', 'data-path': d.path, disabled: app.busy }),
          ),
        ),
      ),
    ),
    h(
      'div',
      { class: 'card card--tight', 'data-key': 'internal' },
      h(
        'div',
        { class: 'row row--between row--wrap' },
        h(
          'div',
          { class: 'grow' },
          h('div', { class: 'option__title' }, 'Internal storage', internal ? badge('In use', 'ok', icon('check')) : badge('Not recommended', 'warn')),
          h('p', { class: 'hint' }, `TV reports about ${bytes(config.internalFreeBytes)} free. Needs at least 2 GB.`),
        ),
        internal
          ? button('Turn off', { action: 'internal-off', kind: 'btn--sm', disabled: app.busy })
          : button('Use internal', { action: 'internal-on', kind: 'btn--sm', disabled: app.busy }),
      ),
    ),
    callout('warn', config.internalWarning),
    h(
      'div',
      { class: 'field' },
      h('label', { class: 'label', for: 'cache-max' }, 'Maximum cache size'),
      h(
        'div',
        { class: 'input-suffix' },
        h('input', {
          id: 'cache-max',
          class: 'input tabular',
          type: 'number',
          inputmode: 'numeric',
          min: MIN_GB,
          max: MAX_GB,
          step: 1,
          value: String(value),
          'data-input': 'cache-max',
          'aria-invalid': invalid ? 'true' : null,
          'aria-describedby': 'cache-max-hint',
        }),
        h('span', { class: 'input-suffix__unit' }, 'GB'),
      ),
      invalid && h('p', { class: 'hint error-text', role: 'alert' }, `Enter a whole number from ${MIN_GB} to ${MAX_GB}.`),
      h(
        'p',
        { class: 'hint', id: 'cache-max-hint' },
        'To make room, older files that are not part of a season are removed. Season episodes are never removed automatically. On a smaller drive the limit is the drive size minus 5 GB.',
      ),
    ),
  );
}

export function view(app) {
  const { config } = app;
  return [
    h(
      'section',
      { class: 'card install-card', 'aria-labelledby': 'install-title', 'data-key': 'install' },
      h('h2', { class: 'card__title', id: 'install-title' }, 'Install in Stremio'),
      h('p', { class: 'card__desc' }, 'In Stremio on this TV, open Add-ons, choose Add Add-on, and enter this address.'),
      h(
        'div',
        { class: 'copy-field' },
        h('code', null, config.installUrl),
        button('Copy', { action: 'copy', iconName: 'copy', kind: 'btn--sm btn--primary', 'data-text': config.installUrl }),
      ),
    ),
    playback(app),
    storage(app),
    h(
      'section',
      { class: 'card', 'aria-labelledby': 'diagnostics-title', 'data-key': 'diagnostics' },
      h('h2', { class: 'card__title', id: 'diagnostics-title' }, 'Diagnostics'),
      toggle(app, 'debugLog', 'Detailed log', 'Turn on only when something is wrong. It slows torrent downloads.'),
      h('div', null, h('a', { class: 'btn', href: '#log' }, icon('file'), 'Open log')),
    ),
  ];
}

const inUse = (config) =>
  config.storage.mode === 'internal' ? 'internal' : config.storage.mode === 'usb' ? 'usb' : null;

export const actions = {
  choice: (app, el) => app.edit(el.dataset.name, el.dataset.value),
  flag: (app, el) => app.edit(el.dataset.name, el.checked),
  'cache-max': (app, el) => {
    const text = el.value.trim();
    app.edit('cacheMaxGb', validCache(text) ? Number(text) : text);
  },
  drive: async (app, el) => {
    const drive = app.config.drives.find((d) => d.path === el.dataset.path);
    if (!drive) return;
    const sure = await app.confirm({
      title: `Use ${drive.label}?`,
      body:
        (inUse(app.config) === 'internal'
          ? 'Every video saved in internal storage will be deleted. '
          : 'Files on the drive in use now are not deleted, but season downloads saved there wait until it is selected again. ') +
        'If the new drive holds an Offseason settings file, its settings replace these.' +
        (app.dirty() ? ' Your unsaved changes are discarded.' : ''),
      confirm: 'Switch drive',
    });
    if (sure) await app.post('/api/storage/usb', { path: drive.path }, null, { discard: true });
  },
  'internal-on': async (app) => {
    const sure = await app.confirm({
      title: 'Use internal storage?',
      body: 'The current download is cancelled and its partial file deleted. The maximum cache size is set to 80% of the free space. Files on a USB drive are not touched.' + (app.dirty() ? ' Your unsaved changes are discarded.' : ''),
      confirm: 'Use internal',
    });
    if (sure) await app.post('/api/storage/internal', { enabled: true }, null, { discard: true });
  },
  'internal-off': async (app) => {
    const sure = await app.confirm({
      title: 'Turn off internal storage?',
      body: 'Every video saved in internal storage will be deleted, and no storage will be selected until you choose a drive.',
      confirm: 'Delete and turn off',
    });
    if (sure) await app.post('/api/storage/internal', { enabled: false });
  },
};
