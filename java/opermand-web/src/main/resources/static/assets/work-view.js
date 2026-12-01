import { apiRequest } from './api.js';
import {
  alertBox,
  createEmptyState,
  createLoadingState,
  el,
  makeCopyButton,
  makePageHeader,
  makeStatusPill,
  metricBox,
  mountInspectorPanel,
  runLocked,
  showToast,
} from './dom.js';
import { formatBytes, formatDateTime, formatNumber, formatOpKind, formatOpState, t } from './i18n.js';

export async function renderWorkView(root, { onRefreshBanner, onPendingCountChange, registerCleanup, isStale = () => false } = {}) {
  const statusSlot = el('div', { 'aria-live': 'polite' });
  const metricsSlot = el('div', { className: 'metrics-row' });
  const pendingSlot = el('div', {}, createLoadingState());
  const requestsSlot = el('div', {}, createLoadingState());
  const detailSlot = el('div');
  const targetsSlot = el('div', {}, createLoadingState());

  const targetSelect = el('select', { 'aria-label': t('colTarget') },
    el('option', { value: '', textContent: t('allTargets') })
  );
  const autoRefreshCheck = el('input', { type: 'checkbox', id: 'work-auto-refresh' });
  const refreshBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('refresh') });
  const lastUpdatedEl = el('span', { className: 'muted small-meta' });
  refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, load));

  let autoTimer = null;
  let loadSeq = 0;
  let closeInspector = null;
  let lastTargetKey = '';

  function cleanupView() {
    if (autoTimer) {
      globalThis.clearInterval(autoTimer);
      autoTimer = null;
    }
    closeInspector?.();
    closeInspector = null;
  }

  function updateAutoRefresh() {
    if (autoTimer) {
      globalThis.clearInterval(autoTimer);
      autoTimer = null;
    }
    if (autoRefreshCheck.checked) {
      autoTimer = globalThis.setInterval(() => {
        if (!document.hidden && root.isConnected && !isStale()) {
          void load();
        }
      }, 10000);
    }
  }
  autoRefreshCheck.addEventListener('change', updateAutoRefresh);
  registerCleanup?.(cleanupView);

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({
        title: t('workTitle'),
        subtitle: t('workSubtitle'),
        actions: el('div', { className: 'actions inline-controls' },
          targetSelect,
          el('label', { className: 'inline-check' }, autoRefreshCheck, ` ${t('autoRefreshLabel')}`),
          refreshBtn,
          lastUpdatedEl
        ),
      }),
      statusSlot,
      metricsSlot
    ),
    detailSlot,
    el('div', { className: 'grid-two' },
      el('section', { className: 'card' },
        el('div', { className: 'section-header' }, el('h2', { textContent: t('pendingTitle') })),
        pendingSlot
      ),
      el('section', { className: 'card' },
        el('div', { className: 'section-header' }, el('h2', { textContent: t('requestsTitle') })),
        requestsSlot
      )
    ),
    el('section', { className: 'card' },
      el('div', { className: 'section-header' }, el('h2', { textContent: t('targetsTitle') })),
      targetsSlot
    )
  );

  function syncTargetOptions(targetItems) {
    const key = targetItems.map(tgt => `${tgt.id}:${tgt.displayName || ''}`).join('|');
    if (key === lastTargetKey) {
      return;
    }
    lastTargetKey = key;
    const previous = targetSelect.value;
    targetSelect.replaceChildren(
      el('option', { value: '', textContent: t('allTargets') }),
      ...targetItems.map(tgt => el('option', { value: tgt.id, textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id }))
    );
    targetSelect.value = previous;
  }

  async function openOutputReader(opId, triggerEl) {
    let format = 'text';
    let offset = 0;
    let text = '';
    let readerSeq = 0;
    const formatSelect = el('select', { 'aria-label': t('outputFormatLabel') },
      el('option', { value: 'text', textContent: t('outputFormatText') }),
      el('option', { value: 'json', textContent: t('outputFormatJson') })
    );
    const metaText = el('span', { className: 'muted small-meta' });
    const outErrSlot = el('div');
    const pre = el('pre', { className: 'code-block' }, t('loadingData'));
    const copyBtn = makeCopyButton(() => text, { ariaLabel: `${t('copyText')}: ${opId}` });
    const moreBtn = el('button', { type: 'button', className: 'btn secondary small', hidden: true });

    async function fetchPage(reset) {
      const seq = ++readerSeq;
      outErrSlot.replaceChildren();
      if (reset) {
        offset = 0;
        text = '';
      }
      try {
        const page = await apiRequest(`/api/outputs/${opId}?offset=${offset}&limit=4096&format=${format}`);
        if (isStale() || seq !== readerSeq) return;
        text = reset ? (page.text || '') : (text + (page.text || ''));
        offset = Number(page.nextCursor ?? text.length);
        pre.textContent = text || t('outputEmpty');
        metaText.textContent = `${formatBytes(page.totalBytes ?? text.length)} · ${format.toUpperCase()}`;
        if (page.eof) {
          moreBtn.hidden = true;
        } else {
          moreBtn.hidden = false;
          moreBtn.textContent = t('loadMoreOutput', {
            loaded: formatBytes(offset),
            total: formatBytes(page.totalBytes ?? offset),
          });
        }
      } catch (err) {
        if (!isStale() && seq === readerSeq) {
          outErrSlot.replaceChildren(alertBox('error', err.message));
          if (reset) pre.textContent = '';
        }
      }
    }

    formatSelect.addEventListener('change', () => {
      format = formatSelect.value;
      formatSelect.disabled = true;
      void fetchPage(true).finally(() => {
        formatSelect.disabled = false;
      });
    });
    moreBtn.addEventListener('click', () => void runLocked(moreBtn, () => fetchPage(false)));

    closeInspector?.();
    closeInspector = mountInspectorPanel(detailSlot, {
      title: t('outputDetailTitle', { id: opId.slice(0, 12) }),
      subtitle: opId,
      actions: [formatSelect, copyBtn],
      body: [
        outErrSlot,
        el('p', {}, metaText),
        pre,
        el('div', { className: 'actions' }, moreBtn),
      ],
      triggerEl,
    });
    await fetchPage(true);
  }

  async function inspectSource(opId, triggerEl) {
    statusSlot.replaceChildren();
    try {
      const src = await apiRequest(`/api/${opId}/source`);
      if (isStale()) return;
      closeInspector?.();
      closeInspector = mountInspectorPanel(detailSlot, {
        title: t('sourceDetailTitle', { id: opId.slice(0, 12) }),
        subtitle: `${src.launcher || 'python'} · ${formatBytes(src.sourceBytes)} · ${src.sourceSha256 || ''}`,
        actions: [src.source ? makeCopyButton(() => src.source, { ariaLabel: `${t('copyText')}: ${opId}` }) : null],
        body: [el('pre', { className: 'code-block', textContent: src.source || t('sourceUnavailable') })],
        triggerEl,
      });
    } catch (err) {
      if (!isStale()) {
        statusSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  async function openDownloadCapability(opId, triggerEl) {
    statusSlot.replaceChildren();
    try {
      const dl = await apiRequest(`/api/${opId}/download`, { method: 'POST' });
      if (isStale()) return;
      closeInspector?.();
      closeInspector = mountInspectorPanel(detailSlot, {
        title: t('downloadCapabilityTitle'),
        subtitle: dl.fileName || opId,
        actions: [makeCopyButton(() => dl.downloadUrl, { ariaLabel: `${t('copyText')}: ${dl.fileName || opId}` })],
        body: [
          el('p', {}, el('a', { className: 'link', href: dl.downloadUrl, textContent: dl.fileName || dl.downloadUrl })),
        ],
        triggerEl,
      });
    } catch (err) {
      if (!isStale()) {
        statusSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  function renderTargetsSummary(targets) {
    if (!targets?.length) {
      targetsSlot.replaceChildren(createEmptyState({ title: t('noneText') }));
      return;
    }
    const rowList = el('div', { className: 'target-chip-grid' });
    for (const target of targets) {
      rowList.append(el('div', { className: 'target-chip' },
        el('div', { className: 'row' },
          el('strong', { textContent: target.displayName ? `${target.displayName} (${target.id})` : target.id }),
          el('span', {
            className: `pill status-pill ${target.enabled ? 'ok' : ''}`,
            textContent: target.enabled ? t('targetEnabledBadge') : t('targetDisabledBadge'),
          })
        ),
        el('small', {
          className: 'muted',
          textContent: `${target.platform || 'linux'}${target.isDefault ? ` · ${t('targetDefaultBadge')}` : ''}`,
        })
      ));
    }
    targetsSlot.replaceChildren(rowList);
  }

  function renderPendingList(items) {
    onPendingCountChange?.(items?.length ?? 0);
    if (!items?.length) {
      pendingSlot.replaceChildren(createEmptyState({
        title: t('noPending'),
        description: t('noPendingHint'),
      }));
      return;
    }
    const list = el('div');
    for (const op of items) {
      const shortId = op.id.slice(0, 12);
      const approveBtn = el('button', {
        type: 'button',
        className: 'btn small',
        textContent: t('approve'),
        'aria-label': `${t('approve')} ${shortId}`,
      });
      const denyBtn = el('button', {
        type: 'button',
        className: 'btn danger small',
        textContent: t('deny'),
        'aria-label': `${t('deny')} ${shortId}`,
      });
      approveBtn.addEventListener('click', () => void runLocked(approveBtn, async () => {
        statusSlot.replaceChildren();
        try {
          await apiRequest(`/api/${op.id}/approve`, { method: 'POST' });
          if (isStale()) return;
          showToast(t('approveSuccess', { id: shortId }), 'success');
          await load();
        } catch (err) {
          if (!isStale()) {
            statusSlot.replaceChildren(alertBox('error', err.message));
          }
        }
      }));
      denyBtn.addEventListener('click', () => void runLocked(denyBtn, async () => {
        statusSlot.replaceChildren();
        try {
          await apiRequest(`/api/${op.id}/deny`, { method: 'POST' });
          if (isStale()) return;
          showToast(t('denySuccess', { id: shortId }), 'warn');
          await load();
        } catch (err) {
          if (!isStale()) {
            statusSlot.replaceChildren(alertBox('error', err.message));
          }
        }
      }));

      const srcBtn = op.kind === 'source' ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('inspectSource'),
        'aria-label': `${t('inspectSource')} ${shortId}`,
      }) : null;
      if (srcBtn) {
        srcBtn.addEventListener('click', () => void runLocked(srcBtn, () => inspectSource(op.id, srcBtn)));
      }

      const payloadText = op.command || op.remotePath || op.fileName || op.id;
      list.append(el('article', { className: 'card nested-card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${formatOpKind(op.kind)} · ${op.targetId}` }),
          makeStatusPill(op.state, formatOpState(op.state))
        ),
        el('p', { className: 'muted small-meta', textContent: `${shortId}... · ${t('createdAtLabel', { time: formatDateTime(op.createdAt) })}` }),
        el('pre', { className: 'code-block', textContent: payloadText }),
        el('div', { className: 'actions' },
          approveBtn,
          denyBtn,
          op.command ? makeCopyButton(() => op.command, { ariaLabel: `${t('copyText')} ${shortId}` }) : null,
          srcBtn
        )
      ));
    }
    pendingSlot.replaceChildren(list);
  }

  function renderRequestList(items) {
    if (!items?.length) {
      requestsSlot.replaceChildren(createEmptyState({ title: t('noRequests') }));
      return;
    }
    const list = el('div');
    const shown = items.slice(0, 20);
    for (const op of shown) {
      const shortId = op.id.slice(0, 12);
      const outputBtn = op.output ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('readOutput'),
        'aria-label': `${t('readOutput')} ${shortId}`,
      }) : null;
      if (outputBtn) {
        outputBtn.addEventListener('click', () => void runLocked(outputBtn, () => openOutputReader(op.id, outputBtn)));
      }
      const dlBtn = op.kind === 'download' && op.state === 'completed' ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('downloadLink'),
        'aria-label': `${t('downloadLink')} ${shortId}`,
      }) : null;
      if (dlBtn) {
        dlBtn.addEventListener('click', () => void runLocked(dlBtn, () => openDownloadCapability(op.id, dlBtn)));
      }

      list.append(el('article', { className: 'card nested-card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${formatOpKind(op.kind)} · ${op.targetId}` }),
          makeStatusPill(op.state, formatOpState(op.state))
        ),
        el('p', {
          className: 'muted small-meta',
          textContent: `${shortId}... · ${formatDateTime(op.createdAt)}${op.failureCode ? ` · ${t('failureCodeLabel', { code: op.failureCode })}` : ''}`,
        }),
        op.command ? el('code', { className: 'cmd-preview', textContent: op.command }) : null,
        el('div', { className: 'actions' },
          outputBtn,
          dlBtn,
          op.command ? makeCopyButton(() => op.command, { ariaLabel: `${t('copyText')} ${shortId}` }) : null
        )
      ));
    }
    if (items.length > shown.length) {
      list.append(el('div', { className: 'row small-meta muted' },
        el('span', { textContent: t('showingCountOfTotal', { shown: shown.length, total: items.length }) }),
        el('a', { className: 'link', href: '/history', 'data-nav-path': '/history', textContent: t('viewAllInHistory') })
      ));
    }
    requestsSlot.replaceChildren(list);
  }

  async function load() {
    const seq = ++loadSeq;
    const selectedTarget = targetSelect.value;
    const qs = selectedTarget ? `?target=${encodeURIComponent(selectedTarget)}` : '';
    try {
      const [metrics, pending, requests, targets] = await Promise.all([
        apiRequest(`/api/automation-metrics${qs}`),
        apiRequest(`/api/pending${qs}`),
        apiRequest(`/api/requests${qs}`),
        apiRequest('/api/targets'),
      ]);
      if (isStale() || seq !== loadSeq) return;
      statusSlot.replaceChildren();
      const targetItems = targets?.targets ?? [];
      syncTargetOptions(targetItems);

      metricsSlot.replaceChildren(
        metricBox(t('metricPending'), formatNumber(metrics.pending), 'warn'),
        metricBox(t('metricQueued'), formatNumber(metrics.queued), 'info'),
        metricBox(t('metricRunning'), formatNumber(metrics.running), 'info'),
        metricBox(t('metricCompleted'), formatNumber(metrics.completed), 'ok'),
        metricBox(t('metricFailed'), formatNumber(metrics.failed), 'danger'),
        metricBox(t('metricDenied'), formatNumber(metrics.denied), 'danger'),
        metricBox(t('metricUnknown'), formatNumber(metrics.unknown), 'danger')
      );

      renderPendingList(pending);
      renderRequestList(requests);
      renderTargetsSummary(targetItems);
      lastUpdatedEl.textContent = t('lastUpdated', { time: formatDateTime(Date.now()) });
      await onRefreshBanner?.();
    } catch (err) {
      if (!isStale() && seq === loadSeq) {
        statusSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  targetSelect.addEventListener('change', () => void load());
  await load();
}
