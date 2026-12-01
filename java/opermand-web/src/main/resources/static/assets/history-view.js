import { apiRequest } from './api.js';
import { COMMAND_IMPORT_DRAFT_KEY } from './command-line-import.js';
import { alertBox, el, isComposingEvent, makeCopyButton, metricBox, runLocked } from './dom.js';
import { formatBytes, formatDateTime, formatNumber, formatOpKind, formatOpState, t } from './i18n.js';

function startOfLocalDayMs(dateStr) {
  if (!dateStr) return null;
  const [y, m, d] = dateStr.split('-').map(Number);
  if (!y || !m || !d) return null;
  return new Date(y, m - 1, d, 0, 0, 0, 0).getTime();
}

function endOfLocalDayMs(dateStr) {
  if (!dateStr) return null;
  const [y, m, d] = dateStr.split('-').map(Number);
  if (!y || !m || !d) return null;
  return new Date(y, m - 1, d, 23, 59, 59, 999).getTime();
}

export async function renderHistoryView(root, { navigate } = {}) {
  const metricsSlot = el('div', { className: 'metrics-row' });
  const resultsSlot = el('div');
  const detailSlot = el('div');

  const queryInput = el('input', {
    type: 'search',
    placeholder: t('historySearchPlaceholder'),
    'aria-label': t('historySearchPlaceholder'),
  });
  const targetSelect = el('select', { 'aria-label': t('colTarget') },
    el('option', { value: '', textContent: t('allTargets') })
  );
  const stateSelect = el('select', { 'aria-label': t('colState') },
    el('option', { value: '', textContent: t('allStates') }),
    ...['pending', 'queued', 'running', 'completed', 'failed', 'denied', 'expired', 'unknown']
      .map(s => el('option', { value: s, textContent: formatOpState(s) }))
  );
  const fromDateInput = el('input', { type: 'date', 'aria-label': t('historyStartDate') });
  const toDateInput = el('input', { type: 'date', 'aria-label': t('historyEndDate') });
  const searchBtn = el('button', { type: 'button', className: 'btn small', textContent: t('search') });
  const clearBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('clearFilters') });

  searchBtn.addEventListener('click', () => void loadHistory(''));
  clearBtn.addEventListener('click', () => {
    queryInput.value = '';
    targetSelect.value = '';
    stateSelect.value = '';
    fromDateInput.value = '';
    toDateInput.value = '';
    void loadAll('');
  });
  queryInput.addEventListener('keydown', ev => {
    if (ev.key === 'Enter' && !isComposingEvent(ev)) {
      ev.preventDefault();
      void loadAll('');
    }
  });
  targetSelect.addEventListener('change', () => void loadAll(''));
  stateSelect.addEventListener('change', () => void loadHistory(''));

  root.replaceChildren(
    el('section', { className: 'card' },
      el('h1', { textContent: t('historyTitle') }),
      metricsSlot,
      el('div', { className: 'filter-bar' },
        queryInput,
        targetSelect,
        stateSelect,
        el('label', { className: 'inline-field' }, t('historyStartDate'), fromDateInput),
        el('label', { className: 'inline-field' }, t('historyEndDate'), toDateInput),
        searchBtn,
        clearBtn
      )
    ),
    detailSlot,
    el('section', { className: 'card' }, resultsSlot)
  );

  async function inspectOperation(op) {
    detailSlot.replaceChildren(el('section', { className: 'card' }, el('p', { className: 'muted', textContent: t('loadingApp') })));
    try {
      const full = await apiRequest(`/api/${op.id}`);
      const outputSlot = el('div');
      const importBtn = full.kind === 'command' && full.command ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('importToPolicy'),
        onClick: () => {
          try {
            globalThis.sessionStorage?.setItem?.(COMMAND_IMPORT_DRAFT_KEY, JSON.stringify({
              targetId: full.targetId,
              command: full.command,
            }));
          } catch {
            // Ignore storage failure
          }
          navigate?.('/servers');
        },
      }) : null;

      let format = 'text';
      let offset = 0;
      let text = '';
      async function loadOutput(reset) {
        if (reset) {
          offset = 0;
          text = '';
        }
        const page = await apiRequest(`/api/outputs/${full.id}?offset=${offset}&limit=4096&format=${format}`);
        text = reset ? (page.text || '') : (text + (page.text || ''));
        offset = Number(page.nextCursor ?? text.length);
        const fmtSelect = el('select', { 'aria-label': t('outputFormatLabel') },
          el('option', { value: 'text', textContent: t('outputFormatText') }),
          el('option', { value: 'json', textContent: t('outputFormatJson') })
        );
        fmtSelect.value = format;
        fmtSelect.addEventListener('change', () => {
          format = fmtSelect.value;
          void loadOutput(true);
        });
        const nextBtn = !page.eof ? el('button', {
          type: 'button',
          className: 'btn secondary small',
          textContent: t('loadMoreOutput', { loaded: formatBytes(offset), total: formatBytes(page.totalBytes ?? offset) }),
          onClick: () => void runLocked(nextBtn, () => loadOutput(false)),
        }) : null;
        outputSlot.replaceChildren(
          el('div', { className: 'actions inline-controls' }, fmtSelect, makeCopyButton(() => text), nextBtn),
          el('pre', { className: 'code-block', textContent: text || t('outputEmpty') })
        );
      }

      const readOutBtn = full.output ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('readOutput'),
        onClick: () => void runLocked(readOutBtn, () => loadOutput(true)),
      }) : null;

      detailSlot.replaceChildren(el('section', { className: 'card' },
        el('div', { className: 'row' },
          el('h2', { textContent: t('historyDetailTitle', { id: full.id }) }),
          el('div', { className: 'actions inline-controls' }, readOutBtn, importBtn)
        ),
        el('p', {
          className: 'muted',
          textContent: `${full.targetId} · ${formatOpKind(full.kind)} · ${formatOpState(full.state)} · ${t('createdAtLabel', { time: formatDateTime(full.createdAt) })}${full.finishedAt ? ` · ${t('finishedAtLabel', { time: formatDateTime(full.finishedAt) })}` : ''}`,
        }),
        full.command ? el('pre', { className: 'code-block', textContent: full.command }) : null,
        full.remotePath ? el('p', {}, el('code', { textContent: full.remotePath })) : null,
        outputSlot
      ));
    } catch (err) {
      detailSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  async function loadMetrics() {
    try {
      const qs = targetSelect.value ? `?target=${encodeURIComponent(targetSelect.value)}` : '';
      const metrics = await apiRequest(`/api/automation-metrics${qs}`);
      metricsSlot.replaceChildren(
        metricBox(t('metricPending'), formatNumber(metrics.pending)),
        metricBox(t('metricQueued'), formatNumber(metrics.queued)),
        metricBox(t('metricRunning'), formatNumber(metrics.running)),
        metricBox(t('metricCompleted'), formatNumber(metrics.completed)),
        metricBox(t('metricFailed'), formatNumber(metrics.failed)),
        metricBox(t('metricDenied'), formatNumber(metrics.denied)),
        metricBox(t('metricUnknown'), formatNumber(metrics.unknown))
      );
    } catch {
      metricsSlot.replaceChildren();
    }
  }

  async function loadHistory(cursor = '') {
    const params = new URLSearchParams();
    if (queryInput.value.trim()) params.set('q', queryInput.value.trim());
    if (targetSelect.value) params.set('target', targetSelect.value);
    if (stateSelect.value) params.set('state', stateSelect.value);
    const fromMs = startOfLocalDayMs(fromDateInput.value);
    const toMs = endOfLocalDayMs(toDateInput.value);
    if (fromMs !== null) params.set('from', String(fromMs));
    if (toMs !== null) params.set('to', String(toMs));
    if (cursor) params.set('cursor', cursor);
    const qs = params.toString();

    try {
      const page = await apiRequest(`/api/history${qs ? `?${qs}` : ''}`);
      if (!page?.entries?.length) {
        resultsSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noMatchingHistory') }));
        return;
      }
      const table = el('table', {},
        el('thead', {}, el('tr', {},
          el('th', { textContent: t('colId') }),
          el('th', { textContent: t('colTarget') }),
          el('th', { textContent: t('colKind') }),
          el('th', { textContent: t('colState') }),
          el('th', { textContent: t('colCreated') }),
          el('th', { textContent: t('colAction') })
        )),
        el('tbody', {}, ...page.entries.map(({ operation: op }) => {
          const inspectBtn = el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('inspectDetail'),
            onClick: () => void inspectOperation(op),
          });
          return el('tr', {},
            el('td', {}, el('code', { textContent: op.id.slice(0, 12) + '...' })),
            el('td', { textContent: op.targetId }),
            el('td', { textContent: formatOpKind(op.kind) }),
            el('td', { textContent: formatOpState(op.state) }),
            el('td', { textContent: formatDateTime(op.createdAt) }),
            el('td', {}, inspectBtn)
          );
        }))
      );
      const wrap = el('div', { className: 'table-wrap' }, table);
      if (page.nextCursor) {
        wrap.append(el('div', { className: 'actions' },
          el('button', {
            type: 'button',
            className: 'btn secondary',
            textContent: t('loadNextPage'),
            onClick: () => void loadHistory(page.nextCursor),
          })
        ));
      }
      resultsSlot.replaceChildren(wrap);
    } catch (err) {
      resultsSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  async function loadAll(cursor = '') {
    await Promise.all([loadMetrics(), loadHistory(cursor)]);
  }

  try {
    const targetsData = await apiRequest('/api/targets');
    const items = targetsData?.targets ?? [];
    targetSelect.replaceChildren(
      el('option', { value: '', textContent: t('allTargets') }),
      ...items.map(tgt => el('option', { value: tgt.id, textContent: tgt.id }))
    );
  } catch {
    // Targets list optional if unavailable
  }
  await loadAll();
}
