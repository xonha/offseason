import { h, badge, button, bytes, plural, poster, progress, state } from './dom.js';
import { icon } from './icons.js';

const STATUS = {
  complete: ['Complete', 'ok'],
  downloading: ['Downloading', 'accent'],
  paused: ['Paused', ''],
  queued: ['Queued', ''],
  error: ['Failed', 'danger'],
  incomplete: ['Partial', 'warn'],
};

export const filesOf = (library) => [
  ...library.series.flatMap((s) => s.seasons.flatMap((season) => season.files)),
  ...library.movies,
];

function meter(storage) {
  const percent = storage.limitBytes > 0 ? Math.min(100, Math.round((storage.usedBytes * 100) / storage.limitBytes)) : 0;
  const name = storage.mode === 'internal' ? 'Internal storage' : storage.mode === 'usb' ? storage.label || 'USB drive' : 'No storage selected';
  return h(
    'section',
    { class: 'card', 'aria-labelledby': 'storage-name', 'data-key': 'meter' },
    h(
      'div',
      { class: 'row' },
      h('span', { class: 'source-icon' }, icon('drive')),
      h('div', { class: 'grow' }, h('h2', { class: 'card__title break', id: 'storage-name' }, name), h('p', { class: 'card__desc' }, plural(storage.files, 'file'))),
    ),
    h(
      'p',
      { class: 'plain storage-figure tabular' },
      bytes(storage.usedBytes),
      ' ',
      h('span', { class: 'muted small' }, storage.limitBytes > 0 ? `of ${bytes(storage.limitBytes)} cache limit` : 'used'),
    ),
    h(
      'div',
      { class: 'meter', role: 'meter', 'aria-label': 'Cache used', 'aria-valuemin': 0, 'aria-valuemax': 100, 'aria-valuenow': percent },
      h('div', { class: 'meter__fill', 'data-width': percent }),
    ),
    storage.problem && h('p', { class: 'hint error-text break' }, storage.problem),
  );
}

function fileRow(file, label, ui) {
  const [status, tone] = STATUS[file.status] || [file.status, ''];
  const unfinished = file.status !== 'complete';
  return h(
    'li',
    { 'data-key': file.key },
    h(
      'label',
      { class: 'file' },
      h('input', { type: 'checkbox', class: 'check', checked: ui.selected.has(file.key), 'data-change': 'select', 'data-file': file.key, 'aria-label': `Select ${label}` }),
      h(
        'span',
        { class: 'file__body' },
        h('span', { class: 'file__title', title: file.name }, label),
        h(
          'span',
          { class: 'file__meta' },
          badge(status, tone),
          file.pinned && badge('Kept'),
          h('span', { class: 'tabular' }, unfinished && file.totalBytes > 0 ? `${bytes(file.bytes)} of ${bytes(file.totalBytes)}` : bytes(file.bytes)),
          unfinished && h('span', { class: 'tabular' }, `${file.progress}%`),
        ),
        unfinished && progress(label, file.progress),
      ),
    ),
  );
}

function selectAll(id, label, keys, ui) {
  const count = keys.filter((k) => ui.selected.has(k)).length;
  return h(
    'label',
    { class: 'select-all', 'data-key': 'all' },
    h('input', {
      type: 'checkbox',
      class: 'check',
      checked: count === keys.length,
      indeterminate: count > 0 && count < keys.length,
      'data-change': 'select-group',
      'data-group': id,
    }),
    label,
  );
}

const episodeLabel = (file) => `E${file.episode} · ${file.title || `Episode ${file.episode}`}`;

function series(show, ui) {
  const id = 'series:' + show.imdb;
  const open = ui.open.get(id) ?? false;
  const files = show.seasons.flatMap((s) => s.files);
  const picked = files.filter((f) => ui.selected.has(f.key)).length;
  return h(
    'article',
    { class: 'series', 'data-key': show.imdb, 'aria-label': show.title },
    h(
      'div',
      { class: 'season__main' },
      poster(show.poster, show.title, 'md'),
      h(
        'div',
        { class: 'season__body' },
        h('h3', { class: 'season__title break' }, show.title),
        h('p', { class: 'season__meta plain' }, `${plural(show.seasons.length, 'season')} · ${plural(files.length, 'episode')} · ${bytes(show.bytes)}`),
        picked > 0 && h('div', null, badge(`${picked} selected`, 'accent')),
      ),
    ),
    h(
      'button',
      { type: 'button', class: 'season__toggle', 'aria-expanded': String(open), 'data-action': 'toggle', 'data-id': id, 'data-open': String(open) },
      open ? 'Hide episodes' : 'Show episodes',
      icon('chevronDown'),
    ),
    open &&
      show.seasons.map((s) =>
        h(
          'div',
          { class: 'series__season', 'data-key': s.season },
          selectAll(`${show.imdb}:${s.season}`, `Season ${s.season}`, s.files.map((f) => f.key), ui),
          h('ul', { class: 'file-list' }, s.files.map((f) => fileRow(f, episodeLabel(f), ui))),
        ),
      ),
  );
}

function selectionBar(library, ui) {
  const picked = filesOf(library).filter((f) => ui.selected.has(f.key));
  if (!picked.length) return null;
  const resumable = picked.filter((f) => f.status !== 'complete' && f.status !== 'downloading').length;
  return h(
    'div',
    { class: 'selection-bar', role: 'region', 'aria-label': 'Selected files', 'data-key': 'selection' },
    h('span', { class: 'tabular' }, `${picked.length} selected`),
    h(
      'div',
      { class: 'row row--wrap' },
      button('Clear', { action: 'select-none', kind: 'btn--sm btn--ghost' }),
      button('Resume', { action: 'files-resume', iconName: 'play', kind: 'btn--sm', disabled: !resumable }),
      button('Delete', { action: 'files-delete', iconName: 'trash', kind: 'btn--sm btn--danger' }),
    ),
  );
}

export function view({ library, ui }) {
  const count = filesOf(library).length;
  return [
    meter(library.storage),
    !count &&
      state({ iconName: 'file', title: 'Nothing saved yet', text: 'Downloaded episodes and movies appear here. Start one from Stremio.' }),
    library.series.length > 0 &&
      h(
        'section',
        { class: 'section', 'aria-labelledby': 'series-title', 'data-key': 'series' },
        h('h2', { class: 'section__title', id: 'series-title' }, 'Series'),
        library.series.map((s) => series(s, ui)),
      ),
    library.movies.length > 0 &&
      h(
        'section',
        { class: 'section', 'aria-labelledby': 'movies-title', 'data-key': 'movies' },
        h('h2', { class: 'section__title', id: 'movies-title' }, 'Movies'),
        h('ul', { class: 'file-list' }, library.movies.map((f) => fileRow(f, f.name, ui))),
      ),
    selectionBar(library, ui),
    count > 0 &&
      h(
        'section',
        { class: 'card card--danger', 'aria-labelledby': 'delete-cache-title', 'data-key': 'delete-cache' },
        h('h2', { class: 'card__title', id: 'delete-cache-title' }, 'Delete cache'),
        h('p', { class: 'card__desc' }, 'Removes every file in the current storage, season episodes included. Followed series and settings stay.'),
        h('div', null, button('Delete cache', { action: 'cache-delete', iconName: 'trash', kind: 'btn--danger' })),
      ),
  ];
}

export const actions = {
  'select-none': (app) => {
    app.ui.selected.clear();
    app.render();
  },
  select: (app, el) => {
    app.ui.selected[el.checked ? 'add' : 'delete'](el.dataset.file);
    app.render();
  },
  'select-group': (app, el) => {
    const [imdb, number] = el.dataset.group.split(':');
    const season = app.library.series.find((s) => s.imdb === imdb)?.seasons.find((s) => String(s.season) === number);
    for (const file of season?.files ?? []) app.ui.selected[el.checked ? 'add' : 'delete'](file.key);
    app.render();
  },
  'files-resume': async (app) => {
    const keys = filesOf(app.library)
      .filter((f) => app.ui.selected.has(f.key) && f.status !== 'complete' && f.status !== 'downloading')
      .map((f) => f.key);
    if (keys.length && (await app.post('/api/files/resume', { keys }))) app.ui.selected.clear();
    app.render();
  },
  'files-delete': async (app) => {
    const picked = filesOf(app.library).filter((f) => app.ui.selected.has(f.key));
    const sure = await app.confirm({
      title: `Delete ${plural(picked.length, 'file')}?`,
      body: `${bytes(picked.reduce((sum, f) => sum + f.bytes, 0))} will be removed from storage. Season downloads will not fetch these episodes again unless you retry them or ask for them again.`,
      confirm: 'Delete',
    });
    if (!sure) return;
    if (await app.post('/api/files/delete', { keys: picked.map((f) => f.key) })) app.ui.selected.clear();
    app.render();
  },
  'cache-delete': async (app) => {
    const { storage } = app.library;
    const sure = await app.confirm({
      title: 'Delete the whole cache?',
      body: `All ${plural(storage.files, 'file')} (${bytes(storage.usedBytes)}) will be removed, including season episodes. Season downloads pause. This cannot be undone.`,
      confirm: 'Delete everything',
    });
    if (sure && (await app.post('/api/cache/delete', {}))) app.ui.selected.clear();
    app.render();
  },
};
