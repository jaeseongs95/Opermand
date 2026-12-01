import { apiRequest, submitTokenLogin } from './api.js';
import {
  detectBrowserLang,
  formatOpKind,
  formatOpState,
  formatTime,
  getLang,
  getLangPreference,
  setLangPreference,
  t,
} from './i18n.js';

export { detectBrowserLang, getLang, getLangPreference, setLangPreference, t };

function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v === undefined || v === null) continue;
    if (k === 'className') node.className = v;
    else if (k === 'textContent') node.textContent = v;
    else if (k.startsWith('on') && typeof v === 'function') node.addEventListener(k.slice(2).toLowerCase(), v);
    else if (typeof v === 'boolean') {
      if (v) node.setAttribute(k, '');
    } else {
      node.setAttribute(k, String(v));
    }
  }
  for (const child of children) {
    if (child !== undefined && child !== null) {
      node.append(typeof child === 'string' ? document.createTextNode(child) : child);
    }
  }
  return node;
}

function alertBox(kind, text) {
  return el('div', { className: `alert ${kind}`, role: kind === 'error' ? 'alert' : 'status', textContent: text });
}

function isComposingEvent(ev) {
  return Boolean(ev?.isComposing || ev?.keyCode === 229);
}

async function runLocked(btn, fn) {
  if (btn) btn.disabled = true;
  try {
    return await fn();
  } finally {
    if (btn && btn.isConnected) btn.disabled = false;
  }
}

export function renderLoginView(root, session, { hasError, onAuthenticated }) {
  const card = el('section', { className: 'card' });
  card.append(el('h1', { textContent: t('signInTitle') }));
  if (hasError) {
    card.append(alertBox('error', t('loginRefused')));
  }
  if (session?.mode === 'oidc') {
    card.append(
      el('p', { className: 'muted', textContent: t('oidcModeHint') }),
      el('a', { className: 'btn', href: '/oauth2/authorization/oidc', id: 'oidc-login-link', textContent: t('oidcBtn') })
    );
  } else {
    const errorSlot = el('div');
    const tokenInput = el('input', { type: 'password', name: 'token', id: 'login-token-input', autocomplete: 'current-password', required: true });
    const submitBtn = el('button', { type: 'submit', className: 'btn', id: 'token-login-submit', textContent: t('signInBtn') });
    tokenInput.addEventListener('keydown', ev => {
      if (ev.key === 'Enter' && isComposingEvent(ev)) {
        ev.preventDefault();
      }
    });
    const form = el('form', {
      action: '/login/token',
      method: 'post',
      onSubmit: async ev => {
        ev.preventDefault();
        errorSlot.replaceChildren();
        await runLocked(submitBtn, async () => {
          try {
            await submitTokenLogin(tokenInput.value);
            tokenInput.value = '';
            await onAuthenticated();
          } catch (err) {
            errorSlot.append(alertBox('error', `${t('loginRefused')} (${err.code || err.message})`));
          }
        });
      },
    },
    el('p', { className: 'muted', textContent: t('tokenModeHint') }),
    errorSlot,
    el('label', { className: 'field' }, t('tokenLabel'), tokenInput),
    submitBtn);
    card.append(form);
  }
  root.replaceChildren(card);
}

export function renderSignedOutView(root, onNavigate) {
  const link = el('a', {
    className: 'btn',
    href: '/login',
    textContent: t('signInAgain'),
    onClick: ev => {
      ev.preventDefault();
      onNavigate('/login');
    },
  });
  root.replaceChildren(el('section', { className: 'card' },
    el('h1', { textContent: t('signedOutTitle') }),
    el('p', { textContent: t('signedOutText') }),
    link
  ));
}

import { renderWorkView as renderWorkViewModule } from './work-view.js';
import { renderHistoryView as renderHistoryViewModule } from './history-view.js';
import { renderServersView as renderServersViewModule } from './servers-panels.js';
import { renderBridgeView as renderBridgeViewModule } from './bridge-view.js';

export async function renderWorkView(root, options = {}) {
  return renderWorkViewModule(root, options);
}

export async function renderHistoryView(root, options = {}) {
  return renderHistoryViewModule(root, options);
}

export async function renderDevicesView(root) {
  const feedbackSlot = el('div');
  const issuedSlot = el('div');
  const tableSlot = el('div');
  const nameInput = el('input', { type: 'text', id: 'device-name-input', placeholder: t('deviceNamePlaceholder'), required: true });
  const issueBtn = el('button', { type: 'submit', className: 'btn', id: 'issue-device-btn', textContent: t('issueDevice') });

  nameInput.addEventListener('keydown', ev => {
    if (ev.key === 'Enter' && isComposingEvent(ev)) {
      ev.preventDefault();
    }
  });

  const form = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
      issuedSlot.replaceChildren();
      await runLocked(issueBtn, async () => {
        try {
          const created = await apiRequest('/api/devices', { method: 'POST', body: { name: nameInput.value.trim() } });
          nameInput.value = '';
          issuedSlot.replaceChildren(el('div', { className: 'token-reveal', id: 'issued-device-token' },
            el('strong', { textContent: t('copyDeviceTokenOnce') }),
            el('code', { textContent: created.token })
          ));
          await loadDevices();
        } catch (err) {
          feedbackSlot.replaceChildren(alertBox('error', err.message));
        }
      });
    },
  },
  el('label', { className: 'field' }, t('deviceName'), nameInput),
  issueBtn);

  root.replaceChildren(
    el('section', { className: 'card' }, el('h1', { textContent: t('devicesTitle') }), feedbackSlot, form, issuedSlot),
    el('section', { className: 'card' }, el('h2', { textContent: t('issuedDevicesTitle') }), tableSlot)
  );

  async function loadDevices() {
    try {
      const data = await apiRequest('/api/devices');
      const devices = data?.devices ?? [];
      if (!devices.length) {
        tableSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noDevices') }));
        return;
      }
      tableSlot.replaceChildren(el('div', { className: 'table-wrap' }, el('table', {},
        el('thead', {}, el('tr', {},
          el('th', { textContent: t('colName') }),
          el('th', { textContent: t('colId') }),
          el('th', { textContent: t('colCreated') }),
          el('th', { textContent: t('colStatus') }),
          el('th', { textContent: t('colAction') })
        )),
        el('tbody', {}, ...devices.map(dev => {
          const revokeBtn = dev.revokedAt ? null : el('button', {
            type: 'button',
            className: 'btn danger small',
            textContent: t('revoke'),
          });
          if (revokeBtn) {
            revokeBtn.addEventListener('click', () => void runLocked(revokeBtn, async () => {
              try {
                await apiRequest(`/api/devices/${dev.id}/revoke`, { method: 'POST' });
                await loadDevices();
              } catch (err) {
                feedbackSlot.replaceChildren(alertBox('error', err.message));
              }
            }));
          }
          return el('tr', {},
            el('td', { textContent: dev.name }),
            el('td', {}, el('code', { textContent: dev.id })),
            el('td', { textContent: formatTime(dev.createdAt) }),
            el('td', { textContent: dev.revokedAt ? t('deviceRevokedStatus', { time: formatTime(dev.revokedAt) }) : t('deviceActiveStatus') }),
            el('td', {}, dev.revokedAt ? el('span', { className: 'muted', textContent: '—' }) : revokeBtn)
          );
        }))
      )));
    } catch (err) {
      tableSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  await loadDevices();
}

export async function renderReconciliationView(root, { onRefreshBanner }) {
  const statusSlot = el('div');
  const summarySlot = el('div');
  const listSlot = el('div');
  const refreshBtn = el('button', { type: 'button', className: 'btn secondary', textContent: t('refresh') });
  refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, load));

  root.replaceChildren(
    el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h1', { textContent: t('reconciliationTitle') }),
        refreshBtn
      ),
      statusSlot,
      summarySlot
    ),
    el('section', { className: 'card' }, listSlot)
  );

  async function reconcile(id, outcome, btn) {
    if (!globalThis.confirm(t('reconcileConfirm'))) {
      return;
    }
    statusSlot.replaceChildren();
    await runLocked(btn, async () => {
      try {
        await apiRequest(`/api/operations/${id}/reconcile`, { method: 'POST', body: { outcome } });
        statusSlot.replaceChildren(alertBox('success', t('reconcileSuccess', { id, outcome: formatOpState(outcome === 'never_ran' ? 'denied' : outcome) })));
        await load();
        await onRefreshBanner?.();
      } catch (err) {
        statusSlot.replaceChildren(alertBox('error', err.message));
      }
    });
  }

  async function load() {
    try {
      const data = await apiRequest('/api/operations/reconciliation');
      summarySlot.replaceChildren(el('p', {
        textContent: t('reconciliationSummary', {
          count: data.unknownCount,
          budget: data.budget,
          saturatedSuffix: data.saturated ? t('reconciliationSaturatedSuffix') : '',
        }),
      }));
      const ops = data?.operations ?? [];
      if (!ops.length) {
        listSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noPendingReconciliation') }));
        return;
      }
      listSlot.replaceChildren(el('div', { className: 'table-wrap' }, el('table', {},
        el('thead', {}, el('tr', {},
          el('th', { textContent: t('colOperationId') }),
          el('th', { textContent: t('colKind') }),
          el('th', { textContent: t('colTarget') }),
          el('th', { textContent: t('colFinished') }),
          el('th', { textContent: t('colActions') })
        )),
        el('tbody', {}, ...ops.map(op => {
          const btnCompleted = el('button', { type: 'button', className: 'btn small', textContent: t('reconcileCompleted') });
          const btnFailed = el('button', { type: 'button', className: 'btn danger small', textContent: t('reconcileFailed') });
          const btnNever = el('button', { type: 'button', className: 'btn secondary small', textContent: t('reconcileNeverRan') });
          btnCompleted.addEventListener('click', () => void reconcile(op.id, 'completed', btnCompleted));
          btnFailed.addEventListener('click', () => void reconcile(op.id, 'failed', btnFailed));
          btnNever.addEventListener('click', () => void reconcile(op.id, 'never_ran', btnNever));
          return el('tr', {},
            el('td', {}, el('code', { textContent: op.id })),
            el('td', { textContent: formatOpKind(op.kind) }),
            el('td', { textContent: op.target }),
            el('td', { textContent: formatTime(op.finishedAt) }),
            el('td', {}, el('div', { className: 'actions' }, btnCompleted, btnFailed, btnNever))
          );
        }))
      )));
    } catch (err) {
      listSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  await load();
}

export async function renderServersView(root, options = {}) {
  return renderServersViewModule(root, options);
}

export async function renderBridgeView(root, options = {}) {
  return renderBridgeViewModule(root, options);
}

export function renderPreferencesView(root, { onPreferenceChange }) {
  const activeLang = getLang();
  const pref = getLangPreference();
  const detectedName = detectBrowserLang() === 'ko' ? t('langNameKo', {}, activeLang) : t('langNameEn', {}, activeLang);
  const currentName = activeLang === 'ko' ? t('langNameKo', {}, activeLang) : t('langNameEn', {}, activeLang);

  const langSelect = el('select', { id: 'pref-lang' },
    el('option', { value: 'auto', textContent: t('langAuto', { detected: detectedName }, activeLang) }),
    el('option', { value: 'ko', textContent: t('langKo', {}, activeLang) }),
    el('option', { value: 'en', textContent: t('langEn', {}, activeLang) })
  );
  langSelect.value = pref;

  const langHint = el('p', {
    className: 'muted',
    textContent: pref === 'auto'
      ? t('prefsLangAutoHint', { detected: detectedName }, activeLang)
      : t('prefsLangManualHint', { current: currentName }, activeLang),
  });

  const themeSelect = el('select', { id: 'pref-theme' },
    el('option', { value: 'system', textContent: t('themeSystem', {}, activeLang) }),
    el('option', { value: 'light', textContent: t('themeLight', {}, activeLang) }),
    el('option', { value: 'dark', textContent: t('themeDark', {}, activeLang) })
  );
  themeSelect.value = localStorage.getItem('opermand.theme') || 'system';

  langSelect.addEventListener('change', () => {
    setLangPreference(langSelect.value);
    onPreferenceChange?.();
  });
  themeSelect.addEventListener('change', () => {
    localStorage.setItem('opermand.theme', themeSelect.value);
    onPreferenceChange?.();
  });

  root.replaceChildren(el('section', { className: 'card' },
    el('h1', { textContent: t('prefsTitle') }),
    el('label', { className: 'field' }, t('prefsLangLabel'), langSelect),
    langHint,
    el('label', { className: 'field' }, t('prefsThemeLabel'), themeSelect)
  ));
}
