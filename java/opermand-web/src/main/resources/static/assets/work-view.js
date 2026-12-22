import {
  API_ERROR_CODE,
  DECISION_ACTION,
  OPERATION_KIND,
  apiRequest,
  createLinkedAbortController,
  isAbortError,
  probeSession,
  reauthWithToken,
} from './api.js';
import {
  ADMIN_AUTH_MODE,
  ALERT_TONE,
  alertBox,
  createEmptyState,
  createLoadingState,
  el,
  makeCopyButton,
  makePageHeader,
  makeReloadButton,
  makeStatusPill,
  metricBox,
  mountInspectorPanel,
  mountLiveStepUp,
  renderInlineActionAlert,
  renderSessionRecoveryAlert,
  runLocked,
  showToast,
} from './dom.js';
import { formatBytes, formatDateTime, formatNumber, formatOpKind, formatOpState, t } from './i18n.js';

/**
 * @param {any} root
 * @param {{
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   onRefreshBanner?: () => any,
 *   onPendingCountChange?: (count: number) => void,
 *   registerCleanup?: (fn: () => void) => void,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 * }} [options]
 */
export async function renderWorkView(
  root,
  {
    session = null,
    onSessionUpdated = null,
    onRefreshBanner,
    onPendingCountChange,
    registerCleanup,
    isStale = () => false,
    signal = undefined,
  } = {}
) {
  const statusSlot = el('div', { className: 'card-feedback' });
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
    activePrompts.clear();
    activeErrors.clear();
    return load();
  }));

  let autoTimer = null;
  let loadSeq = 0;
  let loadInFlight = false;
  let loadAbort = null;
  let inspectSeq = 0;
  let inspectAbort = null;
  let closeInspector = null;
  let lastTargetKey = '';
  const activePrompts = new Set();
  const activeErrors = new Set();

  function cleanupView() {
    if (autoTimer) {
      globalThis.clearInterval(autoTimer);
      autoTimer = null;
    }
    loadAbort?.controller.abort();
    loadAbort = null;
    inspectAbort?.controller.abort();
    inspectAbort = null;
    activePrompts.clear();
    activeErrors.clear();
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
        if (
          !document.hidden
          && root.isConnected
          && !isStale()
          && activePrompts.size === 0
          && activeErrors.size === 0
          && statusSlot.children.length === 0
          && !loadInFlight
        ) {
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
    const myInspectSeq = ++inspectSeq;
    inspectAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    inspectAbort = linked;
    statusSlot.replaceChildren();
    try {
      const src = await apiRequest(`/api/${opId}/source`, { signal: linked.signal });
      if (isStale() || myInspectSeq !== inspectSeq) return;
      closeInspector?.();
      closeInspector = mountInspectorPanel(detailSlot, {
        title: t('sourceDetailTitle', { id: opId.slice(0, 12) }),
        subtitle: `${src.launcher || 'python'} · ${formatBytes(src.sourceBytes)} · ${src.sourceSha256 || ''}`,
        actions: [src.source ? makeCopyButton(() => src.source, { ariaLabel: `${t('copyText')}: ${opId}` }) : null],
        body: [el('pre', { className: 'code-block', textContent: src.source || t('sourceUnavailable') })],
        triggerEl,
      });
    } catch (err) {
      if (!isAbortError(err) && !isStale() && myInspectSeq === inspectSeq) {
        statusSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
        statusSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
        showToast(err.message, ALERT_TONE.ERROR, 4500);
      }
    } finally {
      linked.dispose();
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

  /**
   * @param {any} err
   * @param {string} opId
   * @param {string} shortId
   * @param {string} decisionAction
   * @param {any} cardFeedbackSlot
   * @param {any[] | null} [lockButtons]
   */
  async function handleDecisionError(err, opId, shortId, decisionAction, cardFeedbackSlot, lockButtons = null) {
    const targetSlot = cardFeedbackSlot || statusSlot;
    if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
      await showStepUpPrompt(opId, shortId, decisionAction, targetSlot, lockButtons);
      return;
    }
    if (err.code === API_ERROR_CODE.SESSION_RELOAD_REQUIRED) {
      activePrompts.delete(opId);
      renderInlineActionAlert(targetSlot, t('sessionReloadHint'), makeReloadButton());
      return;
    }
    if (err.code === API_ERROR_CODE.UNAUTHENTICATED || err.status === 401) {
      activePrompts.delete(opId);
      const refreshed = err.payload && typeof err.payload.authenticated === 'boolean'
        ? err.payload
        : await probeSession({ force: true }).catch(() => ({ mode: session?.mode || ADMIN_AUTH_MODE.TOKEN, authenticated: false }));
      if (isStale()) return;
      renderSessionRecoveryAlert(targetSlot, {
        refreshed,
        fallbackMode: session?.mode || ADMIN_AUTH_MODE.TOKEN,
        onSessionUpdated,
      });
      return;
    }
    if (err.code === API_ERROR_CODE.CSRF_REJECTED) {
      activePrompts.delete(opId);
      renderInlineActionAlert(targetSlot, t('csrfRefusedHint'), makeReloadButton());
      return;
    }
    activePrompts.delete(opId);
    activeErrors.add(opId);
    const msg = err?.message || String(err);
    targetSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, msg));
    targetSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
    showToast(msg, ALERT_TONE.ERROR, 4500);
  }

  function renderPendingList(items) {
    onPendingCountChange?.(items?.length ?? 0);
    if (!items?.length) {
      activePrompts.clear();
      activeErrors.clear();
      pendingSlot.replaceChildren(createEmptyState({
        title: t('noPending'),
        description: t('noPendingHint'),
      }));
      return;
    }
    const currentIds = new Set(items.map(op => op.id));
    for (const promptId of [...activePrompts]) {
      if (!currentIds.has(promptId)) {
        activePrompts.delete(promptId);
      }
    }
    for (const errId of [...activeErrors]) {
      if (!currentIds.has(errId)) {
        activeErrors.delete(errId);
      }
    }
    const list = el('div');
    for (const op of items) {
      const shortId = op.id.slice(0, 12);
      const cardFeedbackSlot = el('div', { className: 'card-feedback' });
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
        activePrompts.delete(op.id);
        activeErrors.delete(op.id);
        try {
          await apiRequest(`/api/${op.id}/${DECISION_ACTION.APPROVE}`, { method: 'POST' });
          if (isStale()) return;
          showToast(t('approveSuccess', { id: shortId }), ALERT_TONE.SUCCESS);
          await load();
        } catch (err) {
          if (!isStale()) {
            await handleDecisionError(err, op.id, shortId, DECISION_ACTION.APPROVE, cardFeedbackSlot, [approveBtn, denyBtn]);
          }
        }
      }));
      denyBtn.addEventListener('click', () => void runDecisionLocked(denyBtn, approveBtn, async () => {
        statusSlot.replaceChildren();
        cardFeedbackSlot.replaceChildren();
        activePrompts.delete(op.id);
        activeErrors.delete(op.id);
        try {
          await apiRequest(`/api/${op.id}/${DECISION_ACTION.DENY}`, { method: 'POST' });
          if (isStale()) return;
          showToast(t('denySuccess', { id: shortId }), ALERT_TONE.WARN);
          await load();
        } catch (err) {
          if (!isStale()) {
            await handleDecisionError(err, op.id, shortId, DECISION_ACTION.DENY, cardFeedbackSlot, [approveBtn, denyBtn]);
          }
        }
      }));

      const srcBtn = op.kind === OPERATION_KIND.SOURCE ? el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('inspectSource'),
        'aria-label': `${t('inspectSource')} ${shortId}`,
      }) : null;
      if (srcBtn) {
        srcBtn.addEventListener('click', () => void runLocked(srcBtn, () => inspectSource(op.id, srcBtn)));
      }

      /** @type {{ command?: string, remotePath?: string, fileName?: string, id?: string }} */
      const payloadOp = op;
      const payloadText = payloadOp.command || payloadOp.remotePath || payloadOp.fileName || payloadOp.id;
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

  /**
   * @param {string} opId
   * @param {string} shortId
   * @param {string} [action]
   * @param {any} [feedbackSlot]
   * @param {any[] | null} [lockButtons]
   */
  async function showStepUpPrompt(opId, shortId, action = DECISION_ACTION.APPROVE, feedbackSlot = statusSlot, lockButtons = null) {
    activePrompts.add(opId);
    const decisionAction = action === DECISION_ACTION.DENY ? DECISION_ACTION.DENY : DECISION_ACTION.APPROVE;
    await mountLiveStepUp(feedbackSlot, {
      session,
      onSessionUpdated,
      probeSession,
      reauth: reauthWithToken,
      retryFn: async () => {
        await apiRequest(`/api/${opId}/${decisionAction}`, { method: 'POST' });
        if (isStale()) return;
        activePrompts.delete(opId);
        showToast(
          t(decisionAction === DECISION_ACTION.DENY ? 'denySuccess' : 'approveSuccess', { id: shortId }),
          decisionAction === DECISION_ACTION.DENY ? ALERT_TONE.WARN : ALERT_TONE.SUCCESS
        );
        statusSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, t('stepUpVerified')));
        await load();
      },
      isStale,
      onClose: () => {
        activePrompts.delete(opId);
      },
      lockButtons,
    });
  }

  async function load() {
    const seq = ++loadSeq;
    loadAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    loadAbort = linked;
    loadInFlight = true;
    const selectedTarget = targetSelect.value;
    const qs = selectedTarget ? `?target=${encodeURIComponent(selectedTarget)}` : '';
    try {
      const [metrics, pending, targets] = await Promise.all([
        apiRequest(`/api/automation-metrics${qs}`, { signal: linked.signal }),
        apiRequest(`/api/pending${qs}`, { signal: linked.signal }),
        apiRequest('/api/targets', { signal: linked.signal }),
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
      if (!isAbortError(err) && !isStale() && seq === loadSeq) {
        statusSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
        showToast(err.message, ALERT_TONE.ERROR, 4500);
      }
    } finally {
      linked.dispose();
      if (seq === loadSeq) {
        loadInFlight = false;
      }
    }
  }

  targetSelect.addEventListener('change', () => {
    activePrompts.clear();
    activeErrors.clear();
    void load();
  });
  await load();
}
