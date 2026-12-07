import { t } from './i18n.js';

export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === null || value === undefined) continue;
    if (key === 'className') {
      node.className = value;
    } else if (key === 'textContent') {
      node.textContent = value;
    } else if (key.startsWith('on') && typeof value === 'function') {
      node.addEventListener(key.slice(2).toLowerCase(), value);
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
    role: kind === 'error' ? 'alert' : 'status',
    textContent: text,
  });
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

export function clearToasts() {
  const region = document.getElementById('toast-region');
  region?.replaceChildren();
}

export function showToast(message, kind = 'info', durationMs = 2600) {
  const region = document.getElementById('toast-region');
  if (!region || !message) {
    return;
  }
  const toast = el('div', {
    className: `toast ${kind}`,
    role: kind === 'error' ? 'alert' : 'status',
    textContent: message,
  });
  region.append(toast);
  while (region.childElementCount > 4) {
    region.firstElementChild?.remove();
  }
  globalThis.setTimeout(() => {
    toast.remove();
  }, durationMs);
}

export function statusClassForState(state) {
  switch (state) {
    case 'completed':
    case 'active':
      return 'ok';
    case 'pending':
    case 'queued':
      return 'warn';
    case 'running':
    case 'cancelling':
      return 'info';
    case 'failed':
    case 'denied':
    case 'expired':
    case 'unknown':
    case 'cancelled':
    case 'revoked':
    case 'never_ran':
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
    } catch {
      // Fallback below when Clipboard API fails in restricted contexts.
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
      showToast(t('copiedToast'), 'success', 2000);
      if (resetTimer) globalThis.clearTimeout(resetTimer);
      resetTimer = globalThis.setTimeout(() => {
        if (btn.isConnected) {
          btn.textContent = label;
        }
      }, 1500);
    } else {
      showToast(t('copyFailed'), 'error');
    }
  });
  return btn;
}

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
    document.removeEventListener('keydown', onKeyDown);
    slot.replaceChildren();
    onClose?.();
    if (restoreFocus && triggerEl && triggerEl.isConnected) {
      triggerEl.focus();
    }
  }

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
  return () => closePanel({ restoreFocus: false });
}

export function mountStepUpPrompt(feedbackSlot, {
  authMode = 'token',
  reauth,
  retryFn,
  isStale = () => false,
} = {}) {
  if (!feedbackSlot) return;
  if (authMode === 'oidc') {
    feedbackSlot.replaceChildren(
      el('div', { className: 'alert error', role: 'alert' },
        el('p', { textContent: t('stepUpOidcHint') }),
        el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: t('stepUpOidcAction') })
      )
    );
    feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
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
  });
  const runVerify = () => void runLocked(verifyBtn, async () => {
    try {
      await reauth(tokenInput.value);
      await retryFn();
    } catch (reauthErr) {
      if (!isStale()) {
        feedbackSlot.replaceChildren(alertBox('error', reauthErr.message));
      }
    }
  });
  verifyBtn.addEventListener('click', runVerify);
  attachImeSafeEnter(tokenInput, runVerify);
  feedbackSlot.replaceChildren(
    el('div', { className: 'alert error', role: 'alert' },
      el('p', { textContent: t('stepUpRequiredHint') }),
      el('div', { className: 'actions inline-controls' }, tokenInput, verifyBtn)
    )
  );
  feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
}

export function createReadinessPoller({
  root,
  feedbackSlot,
  probeSession,
  onOnline,
  isStale = () => false,
  intervalMs = 2000,
  maxAttempts = 30,
} = {}) {
  let pollTimer = null;
  let pollInFlight = false;

  function stop() {
    if (pollTimer) {
      globalThis.clearInterval(pollTimer);
      pollTimer = null;
    }
    pollInFlight = false;
  }

  function start({ initialMessage = t('restartPolling'), onlineMessage = t('restartOnline') } = {}) {
    stop();
    let attempts = 0;
    const statusMsg = alertBox('info', initialMessage);
    feedbackSlot.replaceChildren(statusMsg);

    pollTimer = globalThis.setInterval(async () => {
      if (pollInFlight) return;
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
          onClick: () => start({ initialMessage, onlineMessage }),
        });
        feedbackSlot.replaceChildren(
          alertBox('error', t('restartTimeout')),
          el('div', { className: 'actions' }, retryBtn)
        );
        return;
      }
      statusMsg.textContent = t('readinessProgress', { attempt: attempts, max: maxAttempts });
      pollInFlight = true;
      try {
        const s = await probeSession();
        if (s && typeof s.authenticated === 'boolean' && !isStale()) {
          stop();
          feedbackSlot.replaceChildren(alertBox('success', onlineMessage));
          showToast(onlineMessage, 'success');
          await onOnline?.();
        }
      } catch {
        // Still restarting; keep polling cleanly.
      } finally {
        pollInFlight = false;
      }
    }, intervalMs);
  }

  return { start, stop };
}
