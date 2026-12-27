import {
  API_ERROR_CODE,
  AUTH_METHOD,
  DECISION_ACTION,
  DESKTOP_ADMIN_ACTION,
  DESKTOP_ERROR_CODE,
  DESKTOP_INPUT_ACTION,
  OAUTH_CONTROL_MODE,
  OAUTH_KEY_STATE,
  OPERATION_KIND,
  OPERATION_STATE,
  OUTPUT_FORMAT,
  PROFILE_MODE,
  RECONCILIATION_OUTCOME,
  RELEASE_CHECK_STATUS,
  SECRET_UPDATE_ACTION,
  SOURCE_CONTRACT,
  TARGET_OS,
  UI_STATUS_STATE,
} from './api.js';
import { UI_LOCALE, UI_THEME, t } from './i18n.js';

export {
  API_ERROR_CODE,
  AUTH_METHOD,
  DECISION_ACTION,
  DESKTOP_ADMIN_ACTION,
  DESKTOP_ERROR_CODE,
  DESKTOP_INPUT_ACTION,
  OAUTH_CONTROL_MODE,
  OAUTH_KEY_STATE,
  OPERATION_KIND,
  OPERATION_STATE,
  OUTPUT_FORMAT,
  PROFILE_MODE,
  RECONCILIATION_OUTCOME,
  RELEASE_CHECK_STATUS,
  SECRET_UPDATE_ACTION,
  SOURCE_CONTRACT,
  TARGET_OS,
  UI_LOCALE,
  UI_STATUS_STATE,
  UI_THEME,
};

export const ADMIN_AUTH_MODE = Object.freeze({
  TOKEN: 'token',
  OIDC: 'oidc',
});

export const HOST_KEY_MODE = Object.freeze({
  STRICT: 'strict',
  TOFU: 'tofu',
});

export const READINESS_POLL_STATE = Object.freeze({
  READY: 'ready',
  PENDING: 'pending',
  FAILED: 'failed',
});

export const ALERT_TONE = Object.freeze({
  ERROR: 'error',
  INFO: 'info',
  SUCCESS: 'success',
  WARN: 'warn',
});

export const STEP_UP_REASON = Object.freeze({
  CANCELLED: 'cancelled',
  RELOAD: 'reload',
  EXPIRED: 'expired',
  VERIFIED: 'verified',
});

const ACTIVE_INSPECTOR_CLOSERS = new WeakMap();

/**
 * @param {string} tag
 * @param {Record<string, any>} [attrs]
 * @param {...any} children
 */
export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === null || value === undefined) continue;
    if (key === 'className') {
      node.className = String(value);
    } else if (key === 'textContent') {
      node.textContent = String(value);
    } else if (key.startsWith('on') && typeof value === 'function') {
      const eventName = key.slice(2).toLowerCase();
      const eventTarget = /** @type {any} */ (node);
      eventTarget.addEventListener(eventName, value);
    } else if (key === 'spellcheck') {
      node.setAttribute('spellcheck', value === false || value === 'false' ? 'false' : 'true');
    } else if (typeof value === 'boolean') {
      if (value) node.setAttribute(key, '');
    } else {
      node.setAttribute(key, String(value));
    }
  }
  for (const child of children) {
    if (child !== null && child !== undefined) {
      node.append(typeof child === 'string' ? document.createTextNode(child) : child);
    }
  }
  return node;
}

export function alertBox(kind, text) {
  return el('div', {
    className: `alert ${kind}`,
    role: kind === ALERT_TONE.ERROR ? 'alert' : 'status',
    textContent: text,
  });
}

export function isSafeHttpOrRelativeUrl(raw) {
  if (typeof raw !== 'string' || !raw || raw.trim() !== raw || /[\u0000-\u001F\u007F]/.test(raw)) {
    return false;
  }
  if (raw.startsWith('/')) {
    return !raw.startsWith('//') && !raw.includes('\\');
  }
  try {
    const parsed = new URL(raw);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:';
  } catch {
    return false;
  }
}

export function isComposingEvent(ev) {
  return Boolean(ev?.isComposing || ev?.keyCode === 229);
}

export function attachImeSafeEnter(inputEl, onEnter) {
  if (!inputEl) return;
  inputEl.addEventListener('keydown', ev => {
    if (ev.key !== 'Enter') return;
    if (isComposingEvent(ev)) {
      ev.preventDefault();
      return;
    }
    if (typeof onEnter === 'function') {
      ev.preventDefault();
      onEnter(ev);
    }
  });
}

/**
 * @param {any} button
 * @param {() => any} action
 * @param {{ syncDisabled?: (() => void) | null }} [options]
 */
export async function runLocked(button, action, { syncDisabled = null } = {}) {
  if (!button || button.disabled) {
    return;
  }
  button.disabled = true;
  button.dataset.loading = 'true';
  button.setAttribute('aria-busy', 'true');
  try {
    return await action();
  } finally {
    delete button.dataset.loading;
    button.removeAttribute('aria-busy');
    if (button.isConnected) {
      if (typeof syncDisabled === 'function') {
        syncDisabled();
      } else {
        button.disabled = false;
      }
    }
  }
}

const toastTimers = new WeakMap();

function dismissToast(node) {
  if (!node) {
    return;
  }
  const timerId = toastTimers.get(node);
  if (timerId !== undefined) {
    globalThis.clearTimeout(timerId);
    toastTimers.delete(node);
  }
  node.remove();
}

export function clearToasts() {
  const region = document.getElementById('toast-region');
  if (!region) {
    return;
  }
  while (region.firstElementChild) {
    dismissToast(region.firstElementChild);
  }
  region.replaceChildren();
}

export function showToast(message, kind = ALERT_TONE.INFO, durationMs = 2600) {
  const region = document.getElementById('toast-region');
  if (!region || !message) {
    return;
  }
  const closeBtn = el('button', {
    type: 'button',
    className: 'toast-dismiss',
    'aria-label': t('closePanel'),
    textContent: '×',
  });
  const toast = el('div', {
    className: `toast ${kind}`,
    role: kind === ALERT_TONE.ERROR ? 'alert' : 'status',
    textContent: message,
  }, closeBtn);
  const timerId = globalThis.setTimeout(() => {
    toastTimers.delete(toast);
    toast.remove();
  }, durationMs);
  toastTimers.set(toast, timerId);
  closeBtn.addEventListener('click', () => {
    dismissToast(toast);
  });
  region.append(toast);
  while (region.childElementCount > 4) {
    dismissToast(region.firstElementChild);
  }
}

export function statusClassForState(state) {
  switch (state) {
    case OPERATION_STATE.COMPLETED:
    case UI_STATUS_STATE.ACTIVE:
      return 'ok';
    case OPERATION_STATE.PENDING:
    case OPERATION_STATE.QUEUED:
      return 'warn';
    case OPERATION_STATE.STARTING:
    case OPERATION_STATE.RUNNING:
    case OPERATION_STATE.TERMINATING:
    case UI_STATUS_STATE.CANCELLING:
      return 'info';
    case OPERATION_STATE.FAILED:
    case OPERATION_STATE.DENIED:
    case OPERATION_STATE.EXPIRED:
    case OPERATION_STATE.UNKNOWN:
    case OPERATION_STATE.CANCELLED:
    case UI_STATUS_STATE.REVOKED:
    case RECONCILIATION_OUTCOME.NEVER_RAN:
      return 'danger';
    default:
      return '';
  }
}

export function makeStatusPill(state, label) {
  const variant = statusClassForState(state);
  const cls = variant ? `pill status-pill ${variant}` : 'pill status-pill';
  return el('span', { className: cls, textContent: label ?? String(state ?? '') });
}

export function metricBox(label, value, tone = '') {
  const numeric = Number(String(value ?? '0').replace(/[^0-9.-]/g, ''));
  const cls = tone && Number.isFinite(numeric) && numeric > 0
    ? `metric-box is-${tone}`
    : 'metric-box';
  return el('div', { className: cls },
    el('span', { textContent: label }),
    el('strong', { textContent: String(value ?? 0) })
  );
}

export function makePageHeader({ title, subtitle, actions, headingTag = 'h1' } = {}) {
  return el('div', { className: 'page-header' },
    el('div', { className: 'page-header-text' },
      el(headingTag === 'h2' ? 'h2' : 'h1', { textContent: title }),
      subtitle ? el('p', { className: 'page-subtitle', textContent: subtitle }) : null
    ),
    actions || null
  );
}

export function createLoadingState(text = t('loadingData')) {
  return el('div', { className: 'loading-state', role: 'status' },
    el('span', { className: 'loading-spinner', 'aria-hidden': 'true' }),
    el('span', { textContent: text })
  );
}

export function createEmptyState({ title, description, actionEl } = {}) {
  return el('div', { className: 'empty-state' },
    title ? el('strong', { textContent: title }) : null,
    description ? el('p', { className: 'muted', textContent: description }) : null,
    actionEl || null
  );
}

async function copyTextWithFallback(text) {
  if (globalThis.navigator?.clipboard?.writeText) {
    try {
      await globalThis.navigator.clipboard.writeText(text);
      return true;
    } catch (err) {
      console.debug?.('Clipboard API write failed; falling back to execCommand', err);
    }
  }
  const ta = el('textarea', {
    className: 'sr-only',
    readonly: true,
    tabindex: '-1',
  });
  ta.value = text;
  document.body.append(ta);
  try {
    ta.select();
    return Boolean(document.execCommand?.('copy'));
  } catch {
    return false;
  } finally {
    ta.remove();
  }
}

export function makeCopyButton(getText, optionsOrClass = {}) {
  const opts = typeof optionsOrClass === 'string'
    ? { extraClass: optionsOrClass }
    : (optionsOrClass || {});
  const extraClass = opts.extraClass || 'btn secondary small';
  const label = opts.label || t('copyText');
  const btn = el('button', {
    type: 'button',
    className: extraClass,
    textContent: label,
    'aria-label': opts.ariaLabel || null,
  });
  let resetTimer = null;
  btn.addEventListener('click', async () => {
    const text = typeof getText === 'function' ? getText() : String(getText ?? '');
    if (!text) return;
    const copied = await copyTextWithFallback(text);
    if (copied) {
      btn.textContent = t('copiedText');
      showToast(t('copiedToast'), ALERT_TONE.SUCCESS, 2000);
      if (resetTimer) globalThis.clearTimeout(resetTimer);
      resetTimer = globalThis.setTimeout(() => {
        if (btn.isConnected) {
          btn.textContent = label;
        }
      }, 1500);
    } else {
      showToast(t('copyFailed'), ALERT_TONE.ERROR);
    }
  });
  return btn;
}

/**
 * @param {any} slot
 * @param {{
 *   title?: any,
 *   subtitle?: any,
 *   actions?: any[],
 *   body?: any[],
 *   triggerEl?: any,
 *   onClose?: (() => void) | null,
 * }} [options]
 */
export function mountInspectorPanel(slot, {
  title,
  subtitle,
  actions = [],
  body = [],
  triggerEl = null,
  onClose = null,
} = {}) {
  if (!slot) {
    return () => {};
  }
  const previousClose = ACTIVE_INSPECTOR_CLOSERS.get(slot);
  if (typeof previousClose === 'function') {
    previousClose();
  }
  const heading = el('h3', { tabindex: '-1', textContent: title });
  const closeBtn = el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t('closePanel'),
    'aria-label': `${t('closePanel')}: ${title}`,
  });

  let closed = false;
  function closePanel({ restoreFocus = true } = {}) {
    if (closed) return;
    closed = true;
    if (ACTIVE_INSPECTOR_CLOSERS.get(slot) === dispose) {
      ACTIVE_INSPECTOR_CLOSERS.delete(slot);
    }
    document.removeEventListener('keydown', onKeyDown);
    slot.replaceChildren();
    onClose?.();
    if (restoreFocus && triggerEl && triggerEl.isConnected) {
      triggerEl.focus();
    }
  }
  const dispose = () => closePanel({ restoreFocus: false });
  ACTIVE_INSPECTOR_CLOSERS.set(slot, dispose);

  function onKeyDown(ev) {
    if (ev.key === 'Escape' && slot.childElementCount > 0) {
      ev.preventDefault();
      closePanel({ restoreFocus: true });
    }
  }

  closeBtn.addEventListener('click', () => closePanel({ restoreFocus: true }));
  document.addEventListener('keydown', onKeyDown);

  const panel = el('section', {
    className: 'card inspector-panel',
    role: 'region',
    'aria-label': title,
  },
  el('div', { className: 'inspector-header' },
    el('div', {},
      heading,
      subtitle ? el('p', { className: 'muted small-meta', textContent: subtitle }) : null
    ),
    el('div', { className: 'actions inline-controls' }, ...actions.filter(Boolean), closeBtn)
  ),
  ...body.filter(Boolean));

  slot.replaceChildren(panel);
  heading.focus();
  return dispose;
}

/** @param {string | null} [lang] */
export function makeReloadButton(lang = null) {
  return el('button', {
    type: 'button',
    className: 'btn small',
    textContent: lang ? t('reloadPageAction', {}, lang) : t('reloadPageAction'),
    onClick: () => globalThis.location?.reload?.(),
  });
}

export function renderInlineActionAlert(targetSlot, message, actionEl, { toast = true } = {}) {
  if (!targetSlot) return;
  targetSlot.replaceChildren(
    el('div', { className: 'alert error', role: 'alert' },
      el('p', { textContent: message }),
      actionEl ? el('div', { className: 'actions inline-controls' }, actionEl) : null
    )
  );
  targetSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
  if (toast) {
    showToast(message, ALERT_TONE.ERROR, 4500);
  }
}

/**
 * @param {any} targetSlot
 * @param {{
 *   refreshed?: any,
 *   fallbackMode?: string,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   lang?: string | null,
 * }} [options]
 */
export function renderSessionRecoveryAlert(
  targetSlot,
  { refreshed = null, fallbackMode = ADMIN_AUTH_MODE.TOKEN, onSessionUpdated = null, lang = null } = {}
) {
  const tr = (key, vars = {}) => (lang ? t(key, vars, lang) : t(key, vars));
  if (refreshed) {
    onSessionUpdated?.(refreshed);
  }
  if (refreshed?.authenticated) {
    renderInlineActionAlert(targetSlot, tr('sessionReloadHint'), makeReloadButton(lang));
    return;
  }
  const authMode = refreshed?.mode || fallbackMode || ADMIN_AUTH_MODE.TOKEN;
  const loginHref = authMode === ADMIN_AUTH_MODE.OIDC ? '/oauth2/authorization/oidc' : '/login';
  renderInlineActionAlert(
    targetSlot,
    tr('sessionExpiredHint'),
    el('a', { className: 'btn small', href: loginHref, textContent: tr('signInAgain') })
  );
}

export function showErrorFeedback(slot, message) {
  if (!slot) return;
  const text = String(message || t('unexpectedError'));
  slot.replaceChildren(alertBox(ALERT_TONE.ERROR, text));
  slot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
  showToast(text, ALERT_TONE.ERROR, 4500);
}

/**
 * @param {any} feedbackSlot
 * @param {{
 *   authMode?: string,
 *   reauth?: any,
 *   retryFn?: any,
 *   isStale?: () => boolean,
 *   checkSession?: (() => any) | null,
 *   onSessionExpired?: ((session: any) => void) | null,
 *   onReloadRequired?: ((err: any) => void) | null,
 *   onClose?: ((reason: string) => void) | null,
 *   lockButtons?: any[] | null,
 *   lang?: string | null,
 * }} [options]
 */
export function mountStepUpPrompt(feedbackSlot, {
  authMode = ADMIN_AUTH_MODE.TOKEN,
  reauth,
  retryFn,
  isStale = () => false,
  checkSession = null,
  onSessionExpired = null,
  onReloadRequired = null,
  onClose = null,
  lockButtons = null,
  lang = null,
} = {}) {
  if (!feedbackSlot) return;
  const tr = (key, vars = {}) => (lang ? t(key, vars, lang) : t(key, vars));
  let closed = false;
  const closeOnce = reason => {
    if (closed) return;
    closed = true;
    onClose?.(reason);
  };
  const makeCancelBtn = () => (typeof onClose === 'function' ? el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: tr('cancelAction'),
    onClick: () => {
      feedbackSlot.replaceChildren();
      closeOnce(STEP_UP_REASON.CANCELLED);
    },
  }) : null);

  if (authMode === ADMIN_AUTH_MODE.OIDC) {
    const cancelBtn = makeCancelBtn();
    feedbackSlot.replaceChildren(
      el('div', { className: 'alert error step-up-prompt', role: 'alert' },
        el('p', { textContent: tr('stepUpOidcHint') }),
        el('div', { className: 'actions inline-controls' },
          el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: tr('stepUpOidcAction') }),
          cancelBtn
        )
      )
    );
    feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
    return;
  }

  const inlineErrSlot = el('div', { className: 'step-up-error' });
  const tokenInput = el('input', {
    type: 'password',
    autocomplete: 'off',
    spellcheck: false,
    placeholder: tr('stepUpTokenPlaceholder'),
    'aria-label': tr('stepUpTokenPlaceholder'),
  });
  const verifyBtn = el('button', {
    type: 'button',
    className: 'btn small',
    textContent: tr('stepUpVerifyBtn'),
  });
  const cancelBtn = makeCancelBtn();

  const extraButtons = Array.isArray(lockButtons) ? lockButtons.filter(Boolean) : [];
  let verifyInFlight = false;
  const runVerify = () => void (async () => {
    if (verifyInFlight || verifyBtn.disabled) {
      return;
    }
    verifyInFlight = true;
    const prevDisabled = extraButtons.map(btn => btn.disabled);
    for (const btn of extraButtons) {
      btn.disabled = true;
    }
    if (cancelBtn) cancelBtn.disabled = true;
    try {
      await runLocked(verifyBtn, async () => {
        inlineErrSlot.replaceChildren();
        let reauthOk = false;
        try {
          await reauth(tokenInput.value);
          if (isStale()) return;
          reauthOk = true;
        } catch (reauthErr) {
          if (isStale()) return;
          if (reauthErr?.code === API_ERROR_CODE.SESSION_RELOAD_REQUIRED) {
            closeOnce(STEP_UP_REASON.RELOAD);
            if (typeof onReloadRequired === 'function') {
              onReloadRequired(reauthErr);
            } else {
              renderInlineActionAlert(feedbackSlot, tr('sessionReloadHint'), makeReloadButton(lang));
            }
            return;
          }
          if (reauthErr?.status === 401 || reauthErr?.code === API_ERROR_CODE.UNAUTHENTICATED) {
            let expiredSession = reauthErr?.payload && reauthErr.payload.authenticated === false
              ? reauthErr.payload
              : null;
            if (!expiredSession && typeof checkSession === 'function') {
              let live = null;
              try {
                live = await checkSession();
              } catch (probeErr) {
                if (isStale()) return;
                if (probeErr?.code === API_ERROR_CODE.SESSION_RELOAD_REQUIRED) {
                  closeOnce(STEP_UP_REASON.RELOAD);
                  if (typeof onReloadRequired === 'function') {
                    onReloadRequired(probeErr);
                  } else {
                    renderInlineActionAlert(feedbackSlot, tr('sessionReloadHint'), makeReloadButton(lang));
                  }
                  return;
                }
                console.warn?.('Session probe failed during step-up verification:', probeErr);
              }
              if (isStale()) return;
              if (live && live.authenticated === false) {
                expiredSession = live;
              }
            }
            if (expiredSession) {
              closeOnce(STEP_UP_REASON.EXPIRED);
              if (typeof onSessionExpired === 'function') {
                onSessionExpired(expiredSession);
              } else {
                renderSessionRecoveryAlert(feedbackSlot, { refreshed: expiredSession, fallbackMode: authMode, lang });
              }
              return;
            }
          }
          const msg = reauthErr?.message || String(reauthErr);
          inlineErrSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, msg));
          feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
          showToast(msg, ALERT_TONE.ERROR, 4500);
          tokenInput.focus?.();
        }
        if (reauthOk && !isStale()) {
          closeOnce(STEP_UP_REASON.VERIFIED);
          try {
            await retryFn();
          } catch (retryErr) {
            if (!isStale()) {
              showErrorFeedback(feedbackSlot, retryErr?.message || String(retryErr));
            }
          }
        }
      });
    } finally {
      verifyInFlight = false;
      if (cancelBtn && cancelBtn.isConnected) {
        cancelBtn.disabled = false;
      }
      extraButtons.forEach((btn, idx) => {
        if (btn.isConnected) {
          btn.disabled = prevDisabled[idx];
        }
      });
    }
  })();

  verifyBtn.addEventListener('click', runVerify);
  attachImeSafeEnter(tokenInput, runVerify);
  feedbackSlot.replaceChildren(
    el('div', { className: 'alert error step-up-prompt', role: 'alert' },
      el('p', { textContent: tr('stepUpRequiredHint') }),
      el('div', { className: 'actions inline-controls' }, tokenInput, verifyBtn, cancelBtn),
      inlineErrSlot
    )
  );
  feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
}

/**
 * @param {any} feedbackSlot
 * @param {{
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   probeSession?: any,
 *   reauth?: any,
 *   retryFn?: any,
 *   isStale?: () => boolean,
 *   onClose?: ((reason: string) => void) | null,
 *   lockButtons?: any[] | null,
 *   lang?: string | null,
 * }} [options]
 */
export async function mountLiveStepUp(feedbackSlot, {
  session = null,
  onSessionUpdated = null,
  probeSession,
  reauth,
  retryFn,
  isStale = () => false,
  onClose = null,
  lockButtons = null,
  lang = null,
} = {}) {
  if (!feedbackSlot) return;
  const tr = (key, vars = {}) => (lang ? t(key, vars, lang) : t(key, vars));
  let liveSession = null;
  if (typeof probeSession === 'function') {
    try {
      liveSession = await probeSession({ force: true });
    } catch (probeErr) {
      if (isStale()) return;
      if (probeErr?.code === API_ERROR_CODE.SESSION_RELOAD_REQUIRED) {
        onClose?.(STEP_UP_REASON.RELOAD);
        renderInlineActionAlert(feedbackSlot, tr('sessionReloadHint'), makeReloadButton(lang));
        return;
      }
      console.warn?.('Session probe failed before mounting step-up prompt:', probeErr);
    }
  }
  if (isStale()) return;
  if (liveSession && liveSession.authenticated === false) {
    onClose?.(STEP_UP_REASON.EXPIRED);
    renderSessionRecoveryAlert(feedbackSlot, {
      refreshed: liveSession,
      fallbackMode: session?.mode || ADMIN_AUTH_MODE.TOKEN,
      onSessionUpdated,
      lang,
    });
    return;
  }
  const authMode = liveSession?.mode || session?.mode || ADMIN_AUTH_MODE.TOKEN;
  showToast(tr('stepUpToast'), ALERT_TONE.WARN, 4500);
  mountStepUpPrompt(feedbackSlot, {
    authMode,
    reauth,
    retryFn,
    isStale,
    checkSession: typeof probeSession === 'function' ? () => probeSession({ force: true }) : null,
    onSessionExpired: expiredSession => renderSessionRecoveryAlert(feedbackSlot, {
      refreshed: expiredSession,
      fallbackMode: authMode,
      onSessionUpdated,
      lang,
    }),
    onReloadRequired: () => renderInlineActionAlert(feedbackSlot, tr('sessionReloadHint'), makeReloadButton(lang)),
    onClose,
    lockButtons,
    lang,
  });
}

/**
 * @param {{
 *   root: any,
 *   feedbackSlot: any,
 *   probeSession: any,
 *   onOnline: any,
 *   onError?: ((msg: string) => void) | null,
 *   isStale?: () => boolean,
 *   intervalMs?: number,
 *   maxAttempts?: number,
 * }} [options]
 */
export function createReadinessPoller({
  root,
  feedbackSlot,
  probeSession,
  onOnline,
  onError = null,
  isStale = () => false,
  intervalMs = 2000,
  maxAttempts = 30,
} = {}) {
  let pollTimer = null;
  let pollInFlight = false;
  let pollSeq = 0;

  function stop() {
    pollSeq++;
    if (pollTimer) {
      globalThis.clearInterval(pollTimer);
      pollTimer = null;
    }
    pollInFlight = false;
  }

  /**
   * @param {{
   *   initialMessage?: string,
   *   onlineMessage?: string,
   *   verifyReady?: ((session: any) => any) | null,
   *   onPollError?: ((err: any) => void) | null,
   * }} [options]
   */
  function start({
    initialMessage = t('restartPolling'),
    onlineMessage = t('restartOnline'),
    verifyReady = null,
    onPollError = null,
  } = {}) {
    stop();
    const mySeq = pollSeq;
    let attempts = 0;
    let lastTimeoutMessage = t('restartTimeout');
    const statusMsg = alertBox(ALERT_TONE.INFO, initialMessage);
    feedbackSlot.replaceChildren(statusMsg);

    pollTimer = globalThis.setInterval(async () => {
      if (pollInFlight || mySeq !== pollSeq) return;
      attempts++;
      if (!root.isConnected || isStale()) {
        stop();
        return;
      }
      if (attempts > maxAttempts) {
        stop();
        const retryBtn = el('button', {
          type: 'button',
          className: 'btn secondary small',
          textContent: t('checkReadinessAgain'),
          onClick: () => start({ initialMessage, onlineMessage, verifyReady, onPollError }),
        });
        feedbackSlot.replaceChildren(
          alertBox(ALERT_TONE.ERROR, lastTimeoutMessage),
          el('div', { className: 'actions' }, retryBtn)
        );
        feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
        showToast(lastTimeoutMessage, ALERT_TONE.ERROR, 4500);
        return;
      }
      statusMsg.textContent = t('readinessProgress', { attempt: attempts, max: maxAttempts });
      pollInFlight = true;
      try {
        const s = await probeSession();
        if (mySeq !== pollSeq) return;
        if (!root.isConnected || isStale()) {
          stop();
          return;
        }
        if (s && typeof s.authenticated === 'boolean') {
          if (typeof verifyReady === 'function') {
            const check = await verifyReady(s);
            if (mySeq !== pollSeq) return;
            if (!root.isConnected || isStale()) {
              stop();
              return;
            }
            if (check?.timeoutMessage) {
              lastTimeoutMessage = check.timeoutMessage;
            }
            if (check?.state === READINESS_POLL_STATE.FAILED) {
              stop();
              const errMsg = check.message || t('restartTimeout');
              if (typeof onError === 'function') {
                onError(errMsg);
              } else {
                feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, errMsg));
                showToast(errMsg, ALERT_TONE.ERROR, 4500);
              }
              return;
            }
            if (check?.state === READINESS_POLL_STATE.PENDING) {
              return;
            }
          }
          stop();
          const onlineSeq = pollSeq;
          feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, onlineMessage));
          showToast(onlineMessage, ALERT_TONE.SUCCESS);
          try {
            await onOnline?.();
          } catch (onlineErr) {
            if (onlineSeq !== pollSeq || !root.isConnected || isStale()) return;
            const errMsg = onlineErr?.message || String(onlineErr);
            if (typeof onError === 'function') {
              onError(errMsg);
            } else {
              feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, errMsg));
              showToast(errMsg, ALERT_TONE.ERROR, 4500);
            }
            onPollError?.(onlineErr);
            console.warn?.('Readiness onOnline handler failed:', onlineErr);
          }
        }
      } catch (err) {
        if (mySeq === pollSeq) {
          onPollError?.(err);
        }
      } finally {
        if (mySeq === pollSeq) {
          pollInFlight = false;
        }
      }
    }, intervalMs);
  }

  return { start, stop };
}

/**
 * Handles WAI-ARIA horizontal tablist keyboard navigation (ArrowRight/ArrowLeft/Home/End).
 *
 * @param {KeyboardEvent} ev
 * @param {number} idx
 * @param {readonly { key: string }[]} specs
 * @param {(nextKey: string, options?: { focusTab?: boolean }) => void} onSelect
 */
export function handleTabKeydown(ev, idx, specs, onSelect) {
  let nextIdx = null;
  if (ev.key === 'ArrowRight') nextIdx = (idx + 1) % specs.length;
  else if (ev.key === 'ArrowLeft') nextIdx = (idx - 1 + specs.length) % specs.length;
  else if (ev.key === 'Home') nextIdx = 0;
  else if (ev.key === 'End') nextIdx = specs.length - 1;
  if (nextIdx !== null) {
    ev.preventDefault();
    onSelect(specs[nextIdx].key, { focusTab: true });
  }
}

/**
 * Synchronizes tab button selection state, roving tabindex, optional focus, and optional panel visibility.
 *
 * @param {readonly { key: string, panel?: any }[]} specs
 * @param {Map<string, any>} buttons
 * @param {string} nextKey
 * @param {{ focusTab?: boolean, togglePanels?: boolean }} [options]
 */
export function syncTabSelection(specs, buttons, nextKey, { focusTab = false, togglePanels = true } = {}) {
  for (const spec of specs) {
    const selected = spec.key === nextKey;
    const btn = buttons.get(spec.key);
    if (btn) {
      btn.setAttribute('aria-selected', selected ? 'true' : 'false');
      btn.tabIndex = selected ? 0 : -1;
      if (selected && focusTab) {
        btn.focus();
      }
    }
    if (togglePanels && spec.panel) {
      spec.panel.hidden = !selected;
    }
  }
}

/**
 * Builds an accessible horizontal tablist with shared keyboard navigation.
 *
 * @param {{
 *   specs: readonly { key: string, label: string, panel?: any }[],
 *   label: string,
 *   idPrefix: string,
 *   onSelect: (nextKey: string, options?: { focusTab?: boolean }) => void,
 *   className?: string,
 *   buttonClassName?: string,
 *   renderButtonChildren?: ((spec: any) => any[]) | null,
 * }} options
 */
export function createTabList({
  specs,
  label,
  idPrefix,
  onSelect,
  className = 'servers-tablist',
  buttonClassName = 'tab-btn',
  renderButtonChildren = null,
}) {
  const buttons = new Map();
  const tablist = el('div', {
    className,
    role: 'tablist',
    'aria-label': label,
  }, ...specs.map((spec, idx) => {
    const attrs = {
      type: 'button',
      role: 'tab',
      className: buttonClassName,
      id: `${idPrefix}-tab-${spec.key}`,
      'aria-controls': `${idPrefix}-panel-${spec.key}`,
      onClick: () => onSelect(spec.key),
      onKeydown: ev => handleTabKeydown(ev, idx, specs, onSelect),
    };
    const btn = typeof renderButtonChildren === 'function'
      ? el('button', attrs, ...renderButtonChildren(spec))
      : el('button', { ...attrs, textContent: spec.label });
    buttons.set(spec.key, btn);
    return btn;
  }));
  return { tablist, buttons };
}
