import { h, badge, button, bytes, callout, plural, poster, progress, state } from './dom.js';
import { icon } from './icons.js';

const SEASON_BADGES = {
  preparing: ['Preparing', 'accent'],
  queued: ['Queued', ''],
  downloading: ['Downloading', 'accent'],
  waiting: ['Waiting', 'warn'],
  paused: ['Paused', ''],
  finished: ['Finished', 'ok'],
};

const heroTitle = (d) => (d.episode !== null ? `S${d.season} E${d.episode}` + (d.episodeTitle ? ` · ${d.episodeTitle}` : '') : '');

function playing(playback) {
  if (playback.mode === 'idle' || !playback.title) return null;
  const where = playback.mode === 'local' ? 'from storage' : 'streamed, ahead of the download';
  return h(
    'div',
    { class: 'hero__playing' },
    icon('play'),
    h('span', { class: 'grow break' }, h('strong', null, 'Last played: '), playback.title, ' ', h('span', { class: 'muted' }, where)),
  );
}

function stat(label, value) {
  return h('div', null, h('dt', null, label), h('dd', null, value));
}

function hero(data) {
  const d = data.download;
  if (!d) {
    return h(
      'section',
      { class: 'hero hero--idle', 'aria-label': 'Status', 'data-key': 'hero' },
      h(
        'div',
        { class: 'hero__inner' },
        h('div', { class: 'idle-icon' }, icon('check')),
        h(
          'div',
          { class: 'hero__body' },
          h('h2', { class: 'hero__title' }, 'Idle, ready for Stremio'),
          h('p', { class: 'hero__sub' }, 'Nothing is downloading.'),
        ),
      ),
      playing(data.playback),
    );
  }
  const left = d.totalBytes > 0 ? bytes(d.totalBytes - d.downloadedBytes) : 'Unknown';
  return h(
    'section',
    { class: 'hero', 'aria-labelledby': 'now-title', 'data-key': 'hero' },
    h(
      'div',
      { class: 'hero__inner' },
      poster(d.poster, d.title, 'lg'),
      h(
        'div',
        { class: 'hero__body' },
        h('p', { class: 'hero__eyebrow' }, h('span', { class: 'dot dot--pulse', 'aria-hidden': 'true' }), 'Now downloading'),
        h(
          'div',
          null,
          h('h2', { class: 'hero__title break', id: 'now-title' }, d.title),
          heroTitle(d) && h('p', { class: 'hero__sub' }, heroTitle(d)),
          d.title !== d.release && h('p', { class: 'faint small break' }, d.release),
        ),
        h(
          'div',
          { class: 'stack' },
          h(
            'div',
            { class: 'row row--between' },
            h('span', { class: 'hero__pct tabular' }, d.percent === null ? '…' : `${d.percent}%`),
            h('span', { class: 'muted tabular small' }, d.totalBytes > 0 ? `${bytes(d.downloadedBytes)} of ${bytes(d.totalBytes)}` : bytes(d.downloadedBytes)),
          ),
          progress('Current download', d.percent, { large: true, playable: d.playablePercent }),
        ),
        h(
          'dl',
          { class: 'stats' },
          stat('Speed', d.bytesPerSec > 0 ? `${(d.bytesPerSec / 1024 ** 2).toFixed(1)} MB/s` : 'Waiting'),
          stat(d.torrent ? 'Peers' : 'Source', d.torrent ? d.peers ?? '…' : 'Direct'),
          stat('Playable now', d.playablePercent === null ? '…' : `${d.playablePercent}%`),
          stat('Left', left),
        ),
        h('div', null, button('Cancel download', { action: 'download-cancel', iconName: 'x', kind: 'btn--sm btn--danger' })),
      ),
    ),
    playing(data.playback),
  );
}

function episodeBadge(e) {
  switch (e.state) {
    case 'done':
      return badge('Saved', 'ok', icon('check'));
    case 'downloading':
      return badge(`${e.progress ?? 0}%`, 'accent');
    case 'failed':
      return badge('Failed', 'danger', icon('alert'));
    case 'deleted':
      return badge('Deleted', '', icon('trash'));
    default:
      return badge('Queued', '', icon('clock'));
  }
}

function episode(season, e) {
  const name = e.title || `Episode ${e.number}`;
  return h(
    'li',
    { class: 'episode' + (e.state === 'deleted' ? ' episode--deleted' : ''), 'data-key': e.number },
    h('span', { class: 'episode__num', 'aria-label': `Episode ${e.number}` }, e.number),
    h(
      'div',
      { class: 'episode__body' },
      h('span', { class: 'episode__name', title: name }, name),
      e.state === 'downloading' && progress(`Episode ${e.number} of ${season.title}`, e.progress ?? 0),
      e.reason && h('span', { class: 'episode__reason break' }, e.reason),
      e.state === 'done' && e.bytes !== null && h('span', { class: 'faint small' }, bytes(e.bytes)),
    ),
    episodeBadge(e),
  );
}

function seasonCard(season, ui) {
  const name = `${season.title} · Season ${season.season}`;
  const [label, tone] = SEASON_BADGES[season.state] || [season.state, ''];
  // The season being downloaded starts open; a tap overrides that.
  const open = ui.open.get('job:' + season.id) ?? season.state === 'downloading';
  const finished = season.state === 'finished';
  const act = (text, action, iconName, kind = '') =>
    button(text, { action, iconName, kind: 'btn--sm ' + kind, 'data-job': season.id, 'data-key': action });
  return h(
    'article',
    { class: 'season', 'aria-label': name, 'data-key': season.id },
    h(
      'div',
      { class: 'season__main' },
      poster(season.poster, season.title, 'md'),
      h(
        'div',
        { class: 'season__body' },
        h('h3', { class: 'season__title break' }, name),
        h(
          'div',
          { class: 'season__meta' },
          badge(label, tone),
          h('span', { class: 'tabular' }, `${season.done} of ${plural(season.total, 'episode')}`),
          season.failed > 0 && badge(`${season.failed} failed`, 'danger'),
          season.partial && badge('Single episodes'),
        ),
        progress(`${name}, episodes saved`, season.total ? Math.round((season.done * 100) / season.total) : 0, { ok: finished }),
        season.reason && h('p', { class: 'season__reason break' }, season.state === 'paused' ? `Paused: ${season.reason}` : season.reason),
        h(
          'div',
          { class: 'season__actions' },
          !finished && (season.paused ? act('Resume', 'season-resume', 'play') : act('Pause', 'season-pause', 'pause')),
          season.canRetry && act('Retry', 'season-retry', 'retry'),
          finished ? act('Remove from list', 'season-cancel', 'x', 'btn--ghost') : act('Cancel', 'season-cancel', 'x', 'btn--danger'),
        ),
      ),
    ),
    h(
      'button',
      { type: 'button', class: 'season__toggle', 'aria-expanded': String(open), 'data-action': 'toggle', 'data-id': 'job:' + season.id, 'data-open': String(open) },
      open ? 'Hide episodes' : 'Show episodes',
      icon('chevronDown'),
    ),
    open && h('ol', { class: 'episodes' }, season.episodes.map((e) => episode(season, e))),
  );
}

const day = (ms) => new Date(ms).toLocaleDateString('en', { weekday: 'short', day: 'numeric', month: 'short' });

function follow(f) {
  const next = f.next ? `S${f.next.season} E${f.next.episode}, ${day(f.next.at)}` : 'Not announced';
  return h(
    'li',
    { class: 'follow', 'data-key': f.imdb },
    poster(f.poster, f.title, 'md'),
    h('h3', { class: 'follow__title break' }, f.title),
    h('p', { class: 'follow__meta' }, f.latest ? `Latest: S${f.latest.season} E${f.latest.episode}` : 'Nothing queued yet', h('br'), `Next: ${next}`),
    h('p', { class: f.error ? 'follow__meta error-text break' : 'follow__meta faint' }, f.error || (f.checkedAt ? `Checked ${new Date(f.checkedAt).toLocaleString('en', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })}` : 'Checking…')),
    button('Unfollow', { action: 'unfollow', kind: 'btn--sm', 'data-imdb': f.imdb, 'aria-label': `Unfollow ${f.title}` }),
  );
}

function emptySeasons() {
  const step = (n, ...text) => h('li', null, h('span', { class: 'steps__n' }, n), h('span', null, text));
  return state({
    iconName: 'download',
    title: 'No seasons yet',
    text: 'Pick a season in Stremio and it downloads here in the background, one episode at a time.',
    children: h(
      'ol',
      { class: 'steps' },
      step(1, 'Open any episode of a series in Stremio.'),
      step(2, 'In the stream list, pick the ', h('span', { class: 'stream-row' }, icon('download'), 'Season N'), ' row.'),
      step(3, 'Episodes are saved to your drive, ready to play from Stremio.'),
    ),
  });
}

export function view({ data, ui }) {
  const { storage, seasons, follows } = data;
  return [
    storage.mode === 'none' &&
      callout('warn', 'No storage is selected, so nothing can be saved. ', h('a', { href: '#settings' }, h('u', null, 'Choose a drive in Settings.'))),
    storage.problem && callout('danger', `Storage problem: ${storage.problem}`),
    hero(data),
    seasons.length
      ? h(
          'section',
          { class: 'section', 'aria-labelledby': 'seasons-title', 'data-key': 'seasons' },
          h(
            'div',
            null,
            h('h2', { class: 'section__title', id: 'seasons-title' }, 'Seasons'),
            h('p', { class: 'section__hint' }, 'One episode at a time. Season episodes are never removed by the automatic cleanup.'),
          ),
          seasons.map((s) => seasonCard(s, ui)),
        )
      : emptySeasons(),
    h(
      'section',
      { class: 'section', 'aria-labelledby': 'following-title', 'data-key': 'following' },
      h(
        'div',
        null,
        h('h2', { class: 'section__title', id: 'following-title' }, 'Following'),
        h('p', { class: 'section__hint' }, 'New episodes are queued once they are released.'),
      ),
      follows.length
        ? h('ul', { class: 'follow-list' }, follows.map(follow))
        : h('p', { class: 'card card--tight muted' }, 'No followed series. In Stremio, pick the "Follow this series" row in an episode\'s stream list.'),
    ),
  ];
}

export const actions = {
  'season-pause': (app, el) => app.post('/api/seasons/pause', { job: el.dataset.job }),
  'season-resume': (app, el) => app.post('/api/seasons/resume', { job: el.dataset.job }),
  'season-retry': (app, el) => app.post('/api/seasons/retry', { job: el.dataset.job }),
  'season-cancel': async (app, el) => {
    const season = app.data.seasons.find((s) => s.id === el.dataset.job);
    if (!season) return;
    const kept = season.done ? `${plural(season.done, 'saved episode')} stay${season.done === 1 ? 's' : ''}. ` : '';
    const finished = season.state === 'finished';
    const sure = await app.confirm({
      title: finished ? `Remove ${season.title} season ${season.season} from the list?` : `Cancel ${season.title} season ${season.season}?`,
      body: finished ? `${kept}Only the entry in this list goes away.` : `${kept}Unfinished downloads are deleted, and following the series will not queue these episodes again.`,
      confirm: finished ? 'Remove' : 'Cancel season',
      dismiss: 'Keep it',
    });
    if (sure) await app.post('/api/seasons/cancel', { job: season.id });
  },
  unfollow: (app, el) =>
    app.post('/api/follows/remove', { imdb: el.dataset.imdb }, 'No longer following. What is queued or saved stays.'),
  'download-cancel': async (app) => {
    const d = app.data.download;
    if (!d) return;
    const sure = await app.confirm({
      title: 'Cancel this download?',
      body: `The ${bytes(d.downloadedBytes)} downloaded so far of ${d.title} ${heroTitle(d)} will be deleted.` + (d.episode !== null ? ' If it belongs to a queued season, that season is paused.' : ''),
      confirm: 'Cancel download',
      dismiss: 'Keep downloading',
    });
    if (sure) await app.post('/api/download/cancel', {});
  },
};
