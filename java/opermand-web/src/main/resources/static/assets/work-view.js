import { apiRequest } from './api.js';
import { alertBox, el, makeCopyButton, metricBox, runLocked } from './dom.js';
import { formatBytes, formatDateTime, formatNumber, formatOpKind, formatOpState, t } from './i18n.js';

export async function renderWorkView(root, { onRefreshBanner, registerCleanup } = {}) {
  const statusSlot = el('div');
  const metricsSlot = el('div', { className: 'metrics-row' });
  const pendingSlot = el('div');
  const requestsSlot = el('div');
  const detailSlot = el('div');
  const targetsSlot = el('div');

  const targetSelect = el('select', { 'aria-label': t('colTarget') },
    el('option', { value: '', textContent: t('allTargets') })
  );
  const autoRefreshCheck = el('input', { type: 'checkbox', id: 'work-auto-refresh' });
  const refreshBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('refresh') });
  refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, load));

  let autoTimer = null;
  function updateAutoRefresh() {
    if (autoTimer) {
      globalThis.clearInterval(autoTimer);
      autoTimer = null;
    }
    if (autoRefreshCheck.checked) {
      autoTimer = globalThis.setInterval(() => {
        if (!document.hidden && root.isConnected) {
          void load();
        }
      }, 10000);
    }
  }
  autoRefreshCheck.addEventListener('change', updateAutoRefresh);
  registerCleanup?.(() => {
    if (autoTimer) {
      globalThis.clearInterval(autoTimer);
      autoTimer = null;
    }
  });

  root.replaceChildren(
    el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h1', { textContent: t('workTitle') }),
        el('div', { className: 'actions inline-controls' },
          targetSelect,
          el('label', { className: 'inline-check' }, autoRefreshCheck, ` ${t('autoRefreshLabel')}`),
          refreshBtn
        )
      ),
      statusSlot,
      metricsSlot
    ),
    detailSlot,
    el('div', { className: 'grid-two' },
      el('section', { className: 'card' }, el('h2', { textContent: t('pendingTitle') }), pendingSlot),
      el('section', { className: 'card' }, el('h2', { textContent: t('requestsTitle') }), requestsSlot)
    ),
    el('section', { className: 'card' }, el('h2', { textContent: t('targetsTitle') }), targetsSlot)
  );

  async function openOutputReader(opId) {
    let format = 'text';
    let offset = 0;
    let text = '';
    const formatSelect = el('select', { 'aria-label': t('outputFormatLabel') },
      el('option', { value: 'text', textContent: t('outputFormatText') }),
      el('option', { value: 'json', textContent: t('outputFormatJson') })
    );
    const metaText = el('span', { className: 'muted' });
    const pre = el('pre', { className: 'code-block' });
    const copyBtn = makeCopyButton(() => text);
    const moreBtn = el('button', { type: 'button', className: 'btn secondary small', hidden: 'hidden' });

    async function fetchPage(reset) {
      if (reset) {
        offset = 0;
        text = '';
      }
      const page = await apiRequest(`/api/outputs/${opId}?offset=${offset}&limit=4096&format=${format}`);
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
    }

    formatSelect.addEventListener('change', () => {
      format = formatSelect.value;
      void fetchPage(true);
    });
    moreBtn.addEventListener('click', () => void runLocked(moreBtn, () => fetchPage(false)));

    detailSlot.replaceChildren(el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h3', { textContent: t('outputDetailTitle', { id: opId }) }),
        el('div', { className: 'actions inline-controls' }, formatSelect, copyBtn)
      ),
      el('p', { className: 'muted' }, metaText),
      pre,
      el('div', { className: 'actions' }, moreBtn)
    ));
    await fetchPage(true);
  }

  function renderTargetsSummary(targets) {
    if (!targets?.length) {
      targetsSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noneText') }));
      return;
    }
    const rowList = el('div', { className: 'target-chip-grid' });
    for (const target of targets) {
      rowList.append(el('div', { className: 'target-chip' },
        el('div', { className: 'row' },
          el('strong', { textContent: target.displayName ? `${target.displayName} (${target.id})` : target.id }),
          el('span', {
            className: `pill ${target.enabled ? 'ok' : ''}`,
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
    if (!items?.length) {
      pendingSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noPending') }));
      return;
    }
    const list = el('div');
    for (const op of items) {
      const approveBtn = el('button', { type: 'button', className: 'btn small', textContent: t('approve') });
      const denyBtn = el('button', { type: 'button', className: 'btn danger small', textContent: t('deny') });
      approveBtn.addEventListener('click', () => void runLocked(approveBtn, async () => {
        try {
          await apiRequest(`/api/${op.id}/approve`, { method: 'POST' });
          await load();
        } catch (err) {
          statusSlot.replaceChildren(alertBox('error', err.message));
        }
      }));
      denyBtn.addEventListener('click', () => void runLocked(denyBtn, async () => {
        try {
          await apiRequest(`/api/${op.id}/deny`, { method: 'POST' });
          await load();
        } catch (err) {
          statusSlot.replaceChildren(alertBox('error', err.message));
        }
      }));

      const payloadText = op.command || op.remotePath || op.fileName || op.id;
      list.append(el('article', { className: 'card nested-card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${formatOpKind(op.kind)} · ${op.targetId}` }),
          el('span', { className: 'pill warn', textContent: formatOpState(op.state) })
        ),
        el('p', { className: 'muted', textContent: `${t('createdAtLabel', { time: formatDateTime(op.createdAt) })}` }),
        el('pre', { className: 'code-block', textContent: payloadText }),
        el('div', { className: 'actions' },
          approveBtn,
          denyBtn,
          op.command ? makeCopyButton(() => op.command) : null,
          op.kind === 'source' ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('inspectSource'),
            onClick: async () => {
              const src = await apiRequest(`/api/${op.id}/source`);
              detailSlot.replaceChildren(el('section', { className: 'card' },
                el('div', { className: 'row' },
                  el('h3', { textContent: t('sourceDetailTitle', { id: op.id }) }),
                  src.source ? makeCopyButton(() => src.source) : null
                ),
                el('p', { className: 'muted', textContent: `${src.launcher || ''} · ${formatBytes(src.sourceBytes)} · ${src.sourceSha256 || ''}` }),
                el('pre', { className: 'code-block', textContent: src.source || t('sourceUnavailable') })
              ));
            },
          }) : null
        )
      ));
    }
    pendingSlot.replaceChildren(list);
  }

  function renderRequestList(items) {
    if (!items?.length) {
      requestsSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noRequests') }));
      return;
    }
    const list = el('div');
    for (const op of items.slice(0, 20)) {
      const outputBtn = op.output ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('readOutput'),
      }) : null;
      if (outputBtn) {
        outputBtn.addEventListener('click', () => void runLocked(outputBtn, () => openOutputReader(op.id)));
      }
      const dlBtn = op.kind === 'download' && op.state === 'completed' ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('downloadLink'),
        onClick: async () => {
          const dl = await apiRequest(`/api/${op.id}/download`, { method: 'POST' });
          detailSlot.replaceChildren(el('section', { className: 'card' },
            el('h3', { textContent: t('downloadCapabilityTitle') }),
            el('p', {}, el('a', { className: 'link', href: dl.downloadUrl, textContent: dl.fileName || dl.downloadUrl })),
            el('div', { className: 'actions' }, makeCopyButton(() => dl.downloadUrl))
          ));
        },
      }) : null;

      list.append(el('article', { className: 'card nested-card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${formatOpKind(op.kind)} · ${op.targetId}` }),
          el('span', { className: `pill ${op.state === 'completed' ? 'ok' : (op.state === 'failed' || op.state === 'denied' ? 'warn' : '')}`, textContent: formatOpState(op.state) })
        ),
        el('p', {
          className: 'muted',
          textContent: `${op.id.slice(0, 12)}... · ${formatDateTime(op.createdAt)}${op.failureCode ? ` · ${t('failureCodeLabel', { code: op.failureCode })}` : ''}`,
        }),
        op.command ? el('code', { className: 'cmd-preview', textContent: op.command }) : null,
        el('div', { className: 'actions' },
          outputBtn,
          dlBtn,
          op.command ? makeCopyButton(() => op.command) : null
        )
      ));
    }
    requestsSlot.replaceChildren(list);
  }

  async function load() {
    const selectedTarget = targetSelect.value;
    const qs = selectedTarget ? `?target=${encodeURIComponent(selectedTarget)}` : '';
    try {
      const [metrics, pending, requests, targets] = await Promise.all([
        apiRequest(`/api/automation-metrics${qs}`),
        apiRequest(`/api/pending${qs}`),
        apiRequest(`/api/requests${qs}`),
        apiRequest('/api/targets'),
      ]);
      const targetItems = targets?.targets ?? [];
      const previous = targetSelect.value;
      targetSelect.replaceChildren(
        el('option', { value: '', textContent: t('allTargets') }),
        ...targetItems.map(tgt => el('option', { value: tgt.id, textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id }))
      );
      targetSelect.value = previous;

      metricsSlot.replaceChildren(
        metricBox(t('metricPending'), formatNumber(metrics.pending)),
        metricBox(t('metricQueued'), formatNumber(metrics.queued)),
        metricBox(t('metricRunning'), formatNumber(metrics.running)),
        metricBox(t('metricCompleted'), formatNumber(metrics.completed)),
        metricBox(t('metricFailed'), formatNumber(metrics.failed)),
        metricBox(t('metricUnknown'), formatNumber(metrics.unknown))
      );

      renderPendingList(pending);
      renderRequestList(requests);
      renderTargetsSummary(targetItems);
      await onRefreshBanner?.();
    } catch (err) {
      statusSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  targetSelect.addEventListener('change', () => void load());
  await load();
}
