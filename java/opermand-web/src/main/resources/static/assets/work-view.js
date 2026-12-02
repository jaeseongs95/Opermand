import { apiRequest, probeSession } from './api.js';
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
  const detailSlot = el('div');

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
    el('section', { className: 'card' },
      el('div', { className: 'section-header' },
        el('h2', { textContent: t('pendingTitle') }),
        el('a', { className: 'link small-link', href: '/history', 'data-nav-path': '/history', textContent: t('viewAllInHistory') })
      ),
      pendingSlot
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
            if (err.code === 'OWNER_REAUTH_REQUIRED') {
              await showStepUpPrompt(op.id, shortId, 'approve');
            } else {
              statusSlot.replaceChildren(alertBox('error', err.message));
            }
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
            if (err.code === 'OWNER_REAUTH_REQUIRED') {
              await showStepUpPrompt(op.id, shortId, 'deny');
            } else {
              statusSlot.replaceChildren(alertBox('error', err.message));
            }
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

  async function showStepUpPrompt(opId, shortId, action = 'approve') {
    const decisionAction = action === 'deny' ? 'deny' : 'approve';
    const session = await probeSession().catch(() => null);
    if (isStale()) return;
    if (session?.mode === 'oidc') {
      statusSlot.replaceChildren(
        el('div', { className: 'alert error', role: 'alert' },
          el('p', { textContent: t('stepUpOidcHint') }),
          el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: t('stepUpOidcAction') })
        )
      );
      return;
    }
    const tokenInput = el('input', {
      type: 'password',
      placeholder: t('stepUpTokenPlaceholder'),
      'aria-label': t('stepUpTokenPlaceholder'),
    });
    const verifyBtn = el('button', {
      type: 'button',
      className: 'btn small',
      textContent: t('stepUpVerifyBtn'),
      onClick: () => void runLocked(verifyBtn, async () => {
        try {
          await apiRequest('/api/session/reauth', { method: 'POST', body: { token: tokenInput.value } });
          await apiRequest(`/api/${opId}/${decisionAction}`, { method: 'POST' });
          if (isStale()) return;
          showToast(
            t(decisionAction === 'deny' ? 'denySuccess' : 'approveSuccess', { id: shortId }),
            decisionAction === 'deny' ? 'warn' : 'success'
          );
          statusSlot.replaceChildren(alertBox('success', t('stepUpVerified')));
          await load();
        } catch (reauthErr) {
          if (!isStale()) {
            statusSlot.replaceChildren(alertBox('error', reauthErr.message));
          }
        }
      }),
    });
    statusSlot.replaceChildren(
      el('div', { className: 'alert error', role: 'alert' },
        el('p', { textContent: t('stepUpRequiredHint') }),
        el('div', { className: 'actions inline-controls' }, tokenInput, verifyBtn)
      )
    );
  }

  async function load() {
    const seq = ++loadSeq;
    const selectedTarget = targetSelect.value;
    const qs = selectedTarget ? `?target=${encodeURIComponent(selectedTarget)}` : '';
    try {
      const [metrics, pending, targets] = await Promise.all([
        apiRequest(`/api/automation-metrics${qs}`),
        apiRequest(`/api/pending${qs}`),
        apiRequest('/api/targets'),
      ]);
      if (isStale() || seq !== loadSeq) return;
      statusSlot.replaceChildren();
      syncTargetOptions(targets?.targets ?? []);

      const metricCards = [
        metricBox(t('metricPending'), formatNumber(metrics.pending), 'warn'),
        metricBox(t('metricQueued'), formatNumber(metrics.queued), 'info'),
        metricBox(t('metricRunning'), formatNumber(metrics.running), 'info'),
        metricBox(t('metricCompleted'), formatNumber(metrics.completed), 'ok'),
        metricBox(t('metricFailed'), formatNumber(metrics.failed), 'danger'),
        metricBox(t('metricDenied'), formatNumber(metrics.denied), 'danger'),
      ];
      if (Number(metrics.unknown) > 0) {
        metricCards.push(metricBox(t('metricUnknown'), formatNumber(metrics.unknown), 'danger'));
      }
      metricsSlot.replaceChildren(...metricCards);

      renderPendingList(pending);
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
