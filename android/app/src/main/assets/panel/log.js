import { h, button } from './dom.js';
import { icon } from './icons.js';

export function view({ log }) {
  return [
    h('a', { class: 'back-link', href: '#settings' }, icon('chevronLeft'), 'Settings'),
    !log.enabled && h('p', { class: 'hint' }, 'The detailed log is off. Turn it on in Settings, repeat the problem, then refresh.'),
    h(
      'div',
      { class: 'row row--wrap' },
      button('Copy', { action: 'copy-log', iconName: 'copy', kind: 'btn--sm btn--primary' }),
      button('Refresh', { action: 'log-refresh', iconName: 'refresh', kind: 'btn--sm' }),
      h('a', { class: 'btn btn--sm', href: '/logs.txt', target: '_blank', rel: 'noopener' }, icon('external'), 'Open as text'),
      button('Clear', { action: 'log-clear', iconName: 'trash', kind: 'btn--sm btn--danger' }),
    ),
    h('label', { class: 'sr-only', for: 'log-text' }, 'Log output'),
    h('textarea', { id: 'log-text', class: 'log', readonly: true, spellcheck: 'false', placeholder: 'The log is empty.', value: log.text }),
  ];
}

export const actions = {
  'copy-log': (app) => app.copy(app.log.text),
  'log-refresh': async (app) => {
    await app.refresh();
    app.toast('Refreshed');
  },
  'log-clear': async (app) => {
    const sure = await app.confirm({ title: 'Clear the log?', body: 'The lines collected so far will be lost.', confirm: 'Clear' });
    if (sure) await app.post('/api/log/clear', {});
  },
};
