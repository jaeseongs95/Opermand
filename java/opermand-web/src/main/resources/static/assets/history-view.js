import { OPERATION_KIND, OPERATION_STATE, OUTPUT_FORMAT, apiRequest, createLinkedAbortController, isAbortError } from './api.js';
import { COMMAND_IMPORT_DRAFT_KEY } from './command-line-import.js';
import {
  ALERT_TONE,
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  isSafeHttpOrRelativeUrl,
  makeCopyButton,
  makePageHeader,
  makeStatusPill,
  metricBox,
  mountInspectorPanel,
  runLocked,
} from './dom.js';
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

function previewSummary(op) {
  if (op.command) return op.command;
  if (op.remotePath) return op.remotePath;
  if (op.fileName) return op.fileName;
  return '—';
}

/**
 * @param {any} root
 * @param {{
 *   navigate?: ((path: string) => void) | null,
 *   registerCleanup?: (fn: () => void) => void,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 * }} [options]
 */
export async function renderHistoryView(root, { navigate = null, registerCleanup, isStale = () => false, signal = undefined } = {}) {
  const statusSlot = el('div');
  const metricsSlot = el('div', { className: 'metrics-row' });
  const resultsSlot = el('div', {}, createLoadingState());
  const detailSlot = el('div');

  const queryInput = el('input', {
    type: 'search',
    id: 'history-query-input',
    placeholder: t('historySearchPlaceholder'),
    'aria-label': t('historySearchLabel'),
  });
  const targetSelect = el('select', { id: 'history-target-select', 'aria-label': t('colTarget') },
    el('option', { value: '', textContent: t('allTargets') })
  );
  const stateSelect = el('select', { id: 'history-state-select', 'aria-label': t('colState') },
    el('option', { value: '', textContent: t('allStates') }),
    ...[
      OPERATION_STATE.PENDING,
      OPERATION_STATE.QUEUED,
      OPERATION_STATE.STARTING,
      OPERATION_STATE.RUNNING,
      OPERATION_STATE.TERMINATING,
      OPERATION_STATE.COMPLETED,
      OPERATION_STATE.FAILED,
      OPERATION_STATE.CANCELLED,
      OPERATION_STATE.DENIED,
      OPERATION_STATE.EXPIRED,
      OPERATION_STATE.UNKNOWN,
    ].map(s => el('option', { value: s, textContent: formatOpState(s) }))
  );
  const fromDateInput = el('input', { type: 'date', id: 'history-from-date' });
  const toDateInput = el('input', { type: 'date', id: 'history-to-date' });
  const searchBtn = el('button', { type: 'button', className: 'btn small', textContent: t('search') });
  const clearBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('clearFilters') });

  let historySeq = 0;
  let historyAbort = null;
  let metricsSeq = 0;
  let metricsAbort = null;
  let inspectSeq = 0;
  let inspectAbort = null;
  let closeInspector = null;
  let cursorStack = [];
  let currentCursor = '';

  registerCleanup?.(() => {
    inspectSeq++;
    historyAbort?.controller.abort();
    historyAbort = null;
    metricsAbort?.controller.abort();
    metricsAbort = null;
    inspectAbort?.controller.abort();
    inspectAbort = null;
    closeInspector?.();
    closeInspector = null;
  });

  function resetPagination() {
    cursorStack = [];
    currentCursor = '';
  }

  searchBtn.addEventListener('click', () => {
    resetPagination();
    void runLocked(searchBtn, () => loadAll(''));
  });
  clearBtn.addEventListener('click', () => {
    queryInput.value = '';
    targetSelect.value = '';
    stateSelect.value = '';
    fromDateInput.value = '';
    toDateInput.value = '';
    resetPagination();
    void loadAll('');
  });
  attachImeSafeEnter(queryInput, () => {
    resetPagination();
    void loadAll('');
  });
  targetSelect.addEventListener('change', () => {
    resetPagination();
    void loadAll('');
  });
  stateSelect.addEventListener('change', () => {
    resetPagination();
    void loadHistory('');
  });
  fromDateInput.addEventListener('change', () => {
    resetPagination();
    void loadHistory('');
  });
  toDateInput.addEventListener('change', () => {
    resetPagination();
    void loadHistory('');
  });

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({ title: t('historyTitle'), subtitle: t('historySubtitle') }),
      statusSlot,
      metricsSlot,
      el('div', { className: 'filter-bar' },
        el('label', { className: 'inline-field', for: 'history-query-input' }, t('historySearchLabel'), queryInput),
        el('label', { className: 'inline-field', for: 'history-target-select' }, t('colTarget'), targetSelect),
        el('label', { className: 'inline-field', for: 'history-state-select' }, t('colState'), stateSelect),
        el('label', { className: 'inline-field', for: 'history-from-date' }, t('historyStartDate'), fromDateInput),
        el('label', { className: 'inline-field', for: 'history-to-date' }, t('historyEndDate'), toDateInput),
        el('div', { className: 'actions inline-controls' }, searchBtn, clearBtn)
      )
    ),
    detailSlot,
    el('section', { className: 'card' }, resultsSlot)
  );

  async function inspectOperation(op, triggerEl) {
    const seq = ++inspectSeq;
    inspectAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    inspectAbort = linked;
    let dismissedByUser = false;
    let replacingPanel = false;
    closeInspector?.();
    closeInspector = mountInspectorPanel(detailSlot, {
      title: t('historyDetailTitle', { id: op.id.slice(0, 12) }),
      subtitle: op.id,
      body: [createLoadingState()],
      triggerEl,
      onClose: () => {
        if (!replacingPanel) {
          dismissedByUser = true;
          linked.controller.abort();
          closeInspector = null;
        }
      },
    });
    try {
      const full = await apiRequest(`/api/${encodeURIComponent(op.id)}`, { signal: linked.signal });
      if (isStale() || dismissedByUser || seq !== inspectSeq) return;
      const outputSlot = el('div');
      const downloadSlot = el('div');
      let dlSeq = 0;
      const importBtn = full.kind === OPERATION_KIND.COMMAND && full.command ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('importToPolicy'),
        onClick: () => {
          try {
            globalThis.sessionStorage?.setItem?.(COMMAND_IMPORT_DRAFT_KEY, JSON.stringify({
              targetId: full.targetId,
              command: full.command,
            }));
          } catch (err) {
            console.debug?.('Failed to persist command import draft to sessionStorage', err);
          }
          navigate?.('/servers');
        },
      }) : null;

      async function loadDownloadLink() {
        const curDlSeq = ++dlSeq;
        try {
          const dl = await apiRequest(`/api/${encodeURIComponent(full.id)}/download`, { method: 'POST', signal: linked.signal });
          if (isStale() || dismissedByUser || seq !== inspectSeq || curDlSeq !== dlSeq) return;
          const label = full.fileName || dl.downloadUrl;
          if (!isSafeHttpOrRelativeUrl(dl.downloadUrl)) {
            downloadSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('requestFailed')));
            return;
          }
          downloadSlot.replaceChildren(
            el('div', { className: 'actions inline-controls' },
              el('strong', { textContent: t('downloadCapabilityTitle') }),
              el('a', { className: 'link', href: dl.downloadUrl, textContent: label }),
              makeCopyButton(() => dl.downloadUrl, { ariaLabel: `${t('copyText')}: ${label}` })
            )
          );
        } catch (err) {
          if (!isAbortError(err) && !isStale() && !dismissedByUser && seq === inspectSeq && curDlSeq === dlSeq) {
            downloadSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
          }
        }
      }

      let format = OUTPUT_FORMAT.TEXT;
      let offset = 0;
      let text = '';
      let outSeq = 0;
      let outAbort = null;

      async function loadOutput(reset) {
        const curOutSeq = ++outSeq;
        outAbort?.controller.abort();
        const outLinked = createLinkedAbortController(linked.signal);
        outAbort = outLinked;
        if (reset) {
          offset = 0;
          text = '';
        }
        try {
          const page = await apiRequest(`/api/outputs/${encodeURIComponent(full.id)}?offset=${offset}&limit=4096&format=${encodeURIComponent(format)}`, { signal: outLinked.signal });
          if (isStale() || dismissedByUser || seq !== inspectSeq || curOutSeq !== outSeq) return;
          text = reset ? (page.text || '') : (text + (page.text || ''));
          offset = Number(page.nextOffset ?? offset);
          const fmtSelect = el('select', { 'aria-label': t('outputFormatLabel') },
            el('option', { value: OUTPUT_FORMAT.TEXT, textContent: t('outputFormatText') }),
            el('option', { value: OUTPUT_FORMAT.JSON, textContent: t('outputFormatJson') })
          );
          fmtSelect.value = format;
          fmtSelect.addEventListener('change', () => {
            format = fmtSelect.value;
            fmtSelect.disabled = true;
            void loadOutput(true).finally(() => {
              fmtSelect.disabled = false;
            });
          });
          const nextBtn = !page.eof ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('loadMoreOutput', { loaded: formatBytes(offset), total: formatBytes(page.totalBytes ?? offset) }),
            onClick: () => void runLocked(nextBtn, () => loadOutput(false)),
          }) : null;
          outputSlot.replaceChildren(
            el('div', { className: 'actions inline-controls' },
              fmtSelect,
              makeCopyButton(() => text, { ariaLabel: `${t('copyText')}: ${full.id}` }),
              nextBtn
            ),
            el('pre', { className: 'code-block', textContent: text || t('outputEmpty') })
          );
        } catch (err) {
          if (!isAbortError(err) && !isStale() && !dismissedByUser && seq === inspectSeq && curOutSeq === outSeq) {
            outputSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
          }
        } finally {
          outLinked.dispose();
        }
      }

      const downloadBtn = full.kind === OPERATION_KIND.DOWNLOAD && full.state === OPERATION_STATE.COMPLETED ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('downloadLink'),
        onClick: () => void runLocked(downloadBtn, () => loadDownloadLink()),
      }) : null;

      const readOutBtn = full.output ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('readOutput'),
        onClick: () => void runLocked(readOutBtn, () => loadOutput(true)),
      }) : null;

      replacingPanel = true;
      closeInspector?.();
      replacingPanel = false;
      closeInspector = mountInspectorPanel(detailSlot, {
        title: t('historyDetailTitle', { id: full.id.slice(0, 12) }),
        subtitle: `${full.targetId} · ${formatOpKind(full.kind)} · ${formatOpState(full.state)}`,
        actions: [
          downloadBtn,
          readOutBtn,
          importBtn,
          full.command ? makeCopyButton(() => full.command, { ariaLabel: `${t('copyText')}: ${full.id}` }) : null,
        ],
        body: [
          el('p', {
            className: 'muted small-meta',
            textContent: `${full.id} · ${t('createdAtLabel', { time: formatDateTime(full.createdAt) })}${full.finishedAt ? ` · ${t('finishedAtLabel', { time: formatDateTime(full.finishedAt) })}` : ''}`,
          }),
          full.command ? el('pre', { className: 'code-block', textContent: full.command }) : null,
          full.remotePath ? el('p', {}, el('code', { textContent: full.remotePath })) : null,
          downloadSlot,
          outputSlot,
        ],
        triggerEl,
        onClose: () => {
          dismissedByUser = true;
          linked.controller.abort();
          closeInspector = null;
        },
      });
    } catch (err) {
      if (!isAbortError(err) && !isStale() && !dismissedByUser && seq === inspectSeq) {
        closeInspector?.();
        closeInspector = null;
        detailSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
      }
    }
  }

  async function loadMetrics() {
    const seq = ++metricsSeq;
    metricsAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    metricsAbort = linked;
    try {
      const qs = targetSelect.value ? `?target=${encodeURIComponent(targetSelect.value)}` : '';
      const metrics = await apiRequest(`/api/automation-metrics${qs}`, { signal: linked.signal });
      if (isStale() || seq !== metricsSeq) return;
      metricsSlot.replaceChildren(
        metricBox(t('metricPending'), formatNumber(metrics.pending), 'warn'),
        metricBox(t('metricQueued'), formatNumber(metrics.queued), 'info'),
        metricBox(t('metricRunning'), formatNumber(metrics.running), 'info'),
        metricBox(t('metricCompleted'), formatNumber(metrics.completed), 'ok'),
        metricBox(t('metricFailed'), formatNumber(metrics.failed), 'danger'),
        metricBox(t('metricDenied'), formatNumber(metrics.denied), 'danger'),
        metricBox(t('metricUnknown'), formatNumber(metrics.unknown), 'danger')
      );
    } catch (err) {
      if (!isAbortError(err) && !isStale() && seq === metricsSeq) {
        metricsSlot.replaceChildren(alertBox(ALERT_TONE.INFO, t('metricsLoadFailed')));
      }
    } finally {
      linked.dispose();
    }
  }

  /**
   * @param {string} [cursor]
   * @param {{ onSuccess?: (() => void) | null, preserveResults?: boolean }} [options]
   */
  async function loadHistory(cursor = '', { onSuccess = null, preserveResults = false } = {}) {
    const seq = ++historySeq;
    historyAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    historyAbort = linked;
    statusSlot.replaceChildren();

    if (fromDateInput.value && toDateInput.value && fromDateInput.value > toDateInput.value) {
      linked.dispose();
      statusSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('invalidDateRange')));
      return;
    }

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

    if (!preserveResults) {
      resultsSlot.replaceChildren(createLoadingState());
    }

    try {
      const page = await apiRequest(`/api/history${qs ? `?${qs}` : ''}`, { signal: linked.signal });
      if (isStale() || seq !== historySeq) return;
      onSuccess?.();
      const prevBtn = cursorStack.length > 0 ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('prevPage'),
        onClick: () => {
          const nextStack = cursorStack.slice(0, -1);
          const prevCursor = cursorStack.at(-1) ?? '';
          void runLocked(prevBtn, () => loadHistory(prevCursor, {
            preserveResults: true,
            onSuccess: () => {
              cursorStack = nextStack;
              currentCursor = prevCursor;
            },
          }));
        },
      }) : null;
      const nextBtn = page?.nextCursor ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('loadNextPage'),
        onClick: () => {
          const nextCursor = page.nextCursor;
          const nextStack = [...cursorStack, currentCursor];
          void runLocked(nextBtn, () => loadHistory(nextCursor, {
            preserveResults: true,
            onSuccess: () => {
              cursorStack = nextStack;
              currentCursor = nextCursor;
            },
          }));
        },
      }) : null;
      const paginationBar = (prevBtn || nextBtn)
        ? el('div', { className: 'row actions pagination-bar' },
          el('span', { className: 'muted small-meta', textContent: t('pageIndicator', { page: cursorStack.length + 1 }) }),
          el('div', { className: 'actions inline-controls' }, prevBtn, nextBtn)
        )
        : null;

      if (!page?.entries?.length) {
        const empty = createEmptyState({
          title: t('noMatchingHistory'),
          description: t('noMatchingHistoryHint'),
        });
        resultsSlot.replaceChildren(...(paginationBar ? [empty, paginationBar] : [empty]));
        return;
      }
      const table = el('table', { className: 'responsive-table', 'aria-label': t('historyTitle') },
        el('thead', {}, el('tr', {},
          el('th', { scope: 'col', textContent: t('colId') }),
          el('th', { scope: 'col', textContent: t('colTarget') }),
          el('th', { scope: 'col', textContent: t('colKind') }),
          el('th', { scope: 'col', textContent: t('colState') }),
          el('th', { scope: 'col', textContent: t('colPreview') }),
          el('th', { scope: 'col', textContent: t('colCreated') }),
          el('th', { scope: 'col', textContent: t('colAction') })
        )),
        el('tbody', {}, ...page.entries.map(({ operation: op }) => {
          const shortId = op.id.slice(0, 12);
          const inspectBtn = el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('inspectDetail'),
            'aria-label': `${t('inspectDetail')} ${shortId}`,
            onClick: () => void runLocked(inspectBtn, () => inspectOperation(op, inspectBtn)),
          });
          return el('tr', {},
            el('td', { 'data-label': t('colId') }, el('code', { title: op.id, textContent: `${shortId}...` })),
            el('td', { 'data-label': t('colTarget'), className: 'cell-target', textContent: op.targetId }),
            el('td', { 'data-label': t('colKind'), textContent: formatOpKind(op.kind) }),
            el('td', { 'data-label': t('colState') }, makeStatusPill(op.state, formatOpState(op.state))),
            el('td', { 'data-label': t('colPreview'), className: 'cell-preview' }, el('code', { className: 'cmd-table-preview', title: previewSummary(op), textContent: previewSummary(op) })),
            el('td', { 'data-label': t('colCreated'), textContent: formatDateTime(op.createdAt) }),
            el('td', { 'data-label': t('colAction'), className: 'cell-action' }, inspectBtn)
          );
        }))
      );
      const wrap = el('div', { className: 'table-wrap' }, table);
      resultsSlot.replaceChildren(...(paginationBar ? [wrap, paginationBar] : [wrap]));
    } catch (err) {
      if (!isAbortError(err) && !isStale() && seq === historySeq) {
        if (preserveResults) {
          statusSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
        } else {
          resultsSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
        }
      }
    } finally {
      linked.dispose();
    }
  }

  async function loadAll(cursor = '') {
    await Promise.all([loadMetrics(), loadHistory(cursor)]);
  }

  try {
    const targetsData = await apiRequest('/api/targets', { signal });
    if (isStale()) return;
    const items = targetsData?.targets ?? [];
    targetSelect.replaceChildren(
      el('option', { value: '', textContent: t('allTargets') }),
      ...items.map(tgt => el('option', {
        value: tgt.id,
        textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id,
      }))
    );
  } catch (err) {
    if (isAbortError(err) || isStale()) return;
    console.debug?.('Targets list unavailable for history filter', err);
    statusSlot.replaceChildren(alertBox(ALERT_TONE.WARN, err?.message || t('requestFailed')));
  }
  if (!isStale()) {
    await loadAll();
  }
}
