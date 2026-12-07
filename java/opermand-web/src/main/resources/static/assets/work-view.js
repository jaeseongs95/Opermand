import { apiRequest, probeSession, setCsrfToken } from './api.js';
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
  mountStepUpPrompt,
  runLocked,
  showToast,
} from './dom.js';
import { formatBytes, formatDateTime, formatNumber, formatOpKind, formatOpState, t } from './i18n.js';

export async function renderWorkView(
  root,
  {
    session = null,
    onSessionUpdated = null,
    onRefreshBanner,
    onPendingCountChange,
    registerCleanup,
    isStale = () => false,
  } = {}
) {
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
  refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, () => {
    hasActivePrompt = false;
    return load();
  }));

  let autoTimer = null;
  let loadSeq = 0;
  let closeInspector = null;
  let lastTargetKey = '';
  let hasActivePrompt = false;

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
        if (!document.hidden && root.isConnected && !isStale() && !hasActivePrompt) {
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
        showToast(err.message, 'error', 4500);
      }
    }
  }

  async function runDecisionLocked(activeBtn, siblingBtn, actionFn) {
    if (!activeBtn || activeBtn.disabled || siblingBtn?.disabled) {
      return;
    }
    if (siblingBtn) {
      siblingBtn.disabled = true;
    }
    try {
      await runLocked(activeBtn, actionFn);
    } finally {
      if (siblingBtn && siblingBtn.isConnected) {
        siblingBtn.disabled = false;
      }
    }
  }

  function renderInlineActionAlert(targetSlot, message, actionEl) {
    targetSlot.replaceChildren(
      el('div', { className: 'alert error', role: 'alert' },
        el('p', { textContent: message }),
        el('div', { className: 'actions inline-controls' }, actionEl)
      )
    );
    targetSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
    showToast(message, 'error', 4500);
  }

  function makeReloadButton() {
    return el('button', {
      type: 'button',
      className: 'btn small',
      textContent: t('reloadPageAction'),
      onClick: () => globalThis.location?.reload?.(),
    });
  }

  async function handleDecisionError(err, opId, shortId, decisionAction, cardFeedbackSlot) {
    const targetSlot = cardFeedbackSlot || statusSlot;
    if (err.code === 'OWNER_REAUTH_REQUIRED') {
      await showStepUpPrompt(opId, shortId, decisionAction, targetSlot);
      return;
    }
    if (err.code === 'SESSION_RELOAD_REQUIRED') {
      hasActivePrompt = true;
      renderInlineActionAlert(targetSlot, t('sessionReloadHint'), makeReloadButton());
      return;
    }
    if (err.code === 'UNAUTHENTICATED' || err.status === 401) {
      hasActivePrompt = true;
      const refreshed = err.payload && typeof err.payload.authenticated === 'boolean'
        ? err.payload
        : await probeSession().catch(() => ({ mode: session?.mode || 'token', authenticated: false }));
      if (isStale()) return;
      onSessionUpdated?.(refreshed);
      if (refreshed?.authenticated) {
        renderInlineActionAlert(targetSlot, t('sessionReloadHint'), makeReloadButton());
        return;
      }
      const authMode = refreshed?.mode || session?.mode || 'token';
      const loginHref = authMode === 'oidc' ? '/oauth2/authorization/oidc' : '/login';
      renderInlineActionAlert(
        targetSlot,
        t('sessionExpiredHint'),
        el('a', { className: 'btn small', href: loginHref, textContent: t('signInAgain') })
      );
      return;
    }
    if (err.code === 'CSRF_REJECTED') {
      hasActivePrompt = true;
      renderInlineActionAlert(targetSlot, t('csrfRefusedHint'), makeReloadButton());
      return;
    }
    const msg = err?.message || String(err);
    targetSlot.replaceChildren(alertBox('error', msg));
    targetSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
    showToast(msg, 'error', 4500);
  }

  function renderPendingList(items) {
    onPendingCountChange?.(items?.length ?? 0);
    if (!items?.length) {
      hasActivePrompt = false;
      pendingSlot.replaceChildren(createEmptyState({
        title: t('noPending'),
        description: t('noPendingHint'),
      }));
      return;
    }
    const list = el('div');
    for (const op of items) {
      const shortId = op.id.slice(0, 12);
      const cardFeedbackSlot = el('div', { className: 'card-feedback', 'aria-live': 'polite' });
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
      approveBtn.addEventListener('click', () => void runDecisionLocked(approveBtn, denyBtn, async () => {
        statusSlot.replaceChildren();
        cardFeedbackSlot.replaceChildren();
        try {
          await apiRequest(`/api/${op.id}/approve`, { method: 'POST' });
          if (isStale()) return;
          hasActivePrompt = false;
          showToast(t('approveSuccess', { id: shortId }), 'success');
          await load();
        } catch (err) {
          if (!isStale()) {
            await handleDecisionError(err, op.id, shortId, 'approve', cardFeedbackSlot);
          }
        }
      }));
      denyBtn.addEventListener('click', () => void runDecisionLocked(denyBtn, approveBtn, async () => {
        statusSlot.replaceChildren();
        cardFeedbackSlot.replaceChildren();
        try {
          await apiRequest(`/api/${op.id}/deny`, { method: 'POST' });
          if (isStale()) return;
          hasActivePrompt = false;
          showToast(t('denySuccess', { id: shortId }), 'warn');
          await load();
        } catch (err) {
          if (!isStale()) {
            await handleDecisionError(err, op.id, shortId, 'deny', cardFeedbackSlot);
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
        cardFeedbackSlot,
        el('div', { className: 'actions pending-card-actions' },
          approveBtn,
          denyBtn,
          op.command ? makeCopyButton(() => op.command, { ariaLabel: `${t('copyText')} ${shortId}` }) : null,
          srcBtn
        )
      ));
    }
    pendingSlot.replaceChildren(list);
  }

  async function showStepUpPrompt(opId, shortId, action = 'approve', feedbackSlot = statusSlot) {
    hasActivePrompt = true;
    const decisionAction = action === 'deny' ? 'deny' : 'approve';
    const liveSession = await probeSession().catch(() => null);
    if (isStale()) return;
    const authMode = liveSession?.mode || session?.mode || 'token';
    showToast(t('stepUpToast'), 'warn', 4500);
    mountStepUpPrompt(feedbackSlot, {
      authMode,
      reauth: async token => {
        const reauthRes = await apiRequest('/api/session/reauth', { method: 'POST', body: { token } });
        if (reauthRes?.csrfToken) setCsrfToken(reauthRes.csrfToken);
      },
      retryFn: async () => {
        await apiRequest(`/api/${opId}/${decisionAction}`, { method: 'POST' });
        if (isStale()) return;
        hasActivePrompt = false;
        showToast(
          t(decisionAction === 'deny' ? 'denySuccess' : 'approveSuccess', { id: shortId }),
          decisionAction === 'deny' ? 'warn' : 'success'
        );
        statusSlot.replaceChildren(alertBox('success', t('stepUpVerified')));
        await load();
      },
      isStale,
    });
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
        showToast(err.message, 'error', 4500);
      }
    }
  }

  targetSelect.addEventListener('change', () => {
    hasActivePrompt = false;
    void load();
  });
  await load();
}
