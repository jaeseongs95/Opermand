import { apiRequest, probeSession, setCsrfToken, submitTokenLogin } from './api.js';
import {
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  isComposingEvent,
  makeCopyButton,
  makePageHeader,
  makeStatusPill,
  runLocked,
  showToast,
} from './dom.js';
import {
  detectBrowserLang,
  formatDateTime,
  formatOpKind,
  formatOpState,
  formatTime,
  getLang,
  getLangPreference,
  setLangPreference,
  t,
} from './i18n.js';

export { detectBrowserLang, getLang, getLangPreference, setLangPreference, t };

export function renderLoginView(root, session, { hasError, onAuthenticated }) {
  const card = el('section', { className: 'card auth-card' },
    el('div', { className: 'auth-header' },
      el('h1', { textContent: t('signInTitle') })
    )
  );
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
    const tokenInput = el('input', {
      type: 'password',
      name: 'token',
      id: 'login-token-input',
      autocomplete: 'current-password',
      required: true,
    });
    const toggleVisBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('showToken'),
      'aria-label': t('toggleTokenVisibility'),
      'aria-pressed': 'false',
      onClick: () => {
        const revealed = tokenInput.type === 'text';
        tokenInput.type = revealed ? 'password' : 'text';
        toggleVisBtn.textContent = revealed ? t('showToken') : t('hideToken');
        toggleVisBtn.setAttribute('aria-pressed', String(!revealed));
      },
    });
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
    el('label', { className: 'field', for: 'login-token-input' },
      t('tokenLabel'),
      el('div', { className: 'input-with-action' }, tokenInput, toggleVisBtn)
    ),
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
  root.replaceChildren(el('section', { className: 'card auth-card' },
    el('div', { className: 'auth-header' },
      el('h1', { textContent: t('signedOutTitle') }),
      el('p', { className: 'muted', textContent: t('signedOutText') })
    ),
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

export async function renderDevicesView(root, { isStale = () => false } = {}) {
  const feedbackSlot = el('div', { 'aria-live': 'polite' });
  const issuedSlot = el('div');
  const tableSlot = el('div', {}, createLoadingState());
  const nameInput = el('input', {
    type: 'text',
    id: 'device-name-input',
    placeholder: t('deviceNamePlaceholder'),
    required: true,
  });
  const issueBtn = el('button', { type: 'submit', className: 'btn', id: 'issue-device-btn', textContent: t('issueDevice') });

  attachImeSafeEnter(nameInput);

  const form = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
      issuedSlot.replaceChildren();
      const trimmed = nameInput.value.trim();
      if (!trimmed) {
        nameInput.focus();
        return;
      }
      await runLocked(issueBtn, async () => {
        try {
          const created = await apiRequest('/api/devices', { method: 'POST', body: { name: trimmed } });
          if (isStale()) return;
          nameInput.value = '';
          const revealBox = el('div', { className: 'token-reveal', id: 'issued-device-token', role: 'status' },
            el('div', { className: 'token-reveal-header' },
              el('strong', { textContent: t('copyDeviceTokenOnce') }),
              makeCopyButton(() => created.token, { label: t('copyToken'), ariaLabel: `${t('copyToken')}: ${created.name || trimmed}` })
            ),
            el('code', { textContent: created.token })
          );
          issuedSlot.replaceChildren(revealBox);
          await loadDevices();
        } catch (err) {
          if (!isStale()) {
            feedbackSlot.replaceChildren(alertBox('error', err.message));
          }
        }
      });
    },
  },
  el('label', { className: 'field', for: 'device-name-input' }, t('deviceName'), nameInput),
  el('div', { className: 'actions' }, issueBtn));

  const guideBox = el('aside', { className: 'info-guide', 'aria-label': t('devicesGuideTitle') },
    el('strong', { textContent: t('devicesGuideTitle') }),
    el('ul', {},
      el('li', { textContent: t('devicesGuidePurpose') }),
      el('li', { textContent: t('devicesGuideAllowed') }),
      el('li', { textContent: t('devicesGuideBlocked') }),
      el('li', { textContent: t('devicesGuideWhen') })
    )
  );

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({ title: t('devicesTitle'), subtitle: t('devicesSubtitle') }),
      guideBox,
      feedbackSlot,
      form,
      issuedSlot
    ),
    el('section', { className: 'card' },
      el('div', { className: 'section-header' }, el('h2', { textContent: t('issuedDevicesTitle') })),
      tableSlot
    )
  );

  async function loadDevices() {
    try {
      const data = await apiRequest('/api/devices');
      if (isStale()) return;
      const devices = data?.devices ?? [];
      if (!devices.length) {
        tableSlot.replaceChildren(createEmptyState({
          title: t('noDevices'),
          description: t('noDevicesHint'),
        }));
        return;
      }
      tableSlot.replaceChildren(el('div', { className: 'table-wrap' }, el('table', { className: 'responsive-table', 'aria-label': t('issuedDevicesTitle') },
        el('thead', {}, el('tr', {},
          el('th', { scope: 'col', textContent: t('colName') }),
          el('th', { scope: 'col', textContent: t('colId') }),
          el('th', { scope: 'col', textContent: t('colCreated') }),
          el('th', { scope: 'col', textContent: t('colStatus') }),
          el('th', { scope: 'col', textContent: t('colAction') })
        )),
        el('tbody', {}, ...devices.map(dev => {
          const revokeBtn = dev.revokedAt ? null : el('button', {
            type: 'button',
            className: 'btn danger small',
            textContent: t('revoke'),
            'aria-label': `${t('revoke')} ${dev.name}`,
          });
          if (revokeBtn) {
            revokeBtn.addEventListener('click', () => void runLocked(revokeBtn, async () => {
              feedbackSlot.replaceChildren();
              try {
                await apiRequest(`/api/devices/${dev.id}/revoke`, { method: 'POST' });
                if (isStale()) return;
                showToast(t('deviceRevokedSuccess', { name: dev.name }), 'success');
                await loadDevices();
              } catch (err) {
                if (!isStale()) {
                  feedbackSlot.replaceChildren(alertBox('error', err.message));
                }
              }
            }));
          }
          return el('tr', {},
            el('td', { 'data-label': t('colName'), textContent: dev.name }),
            el('td', { 'data-label': t('colId') }, el('code', { textContent: dev.id })),
            el('td', { 'data-label': t('colCreated'), textContent: formatTime(dev.createdAt) }),
            el('td', { 'data-label': t('colStatus') }, dev.revokedAt
              ? makeStatusPill('revoked', t('deviceRevokedStatus', { time: formatTime(dev.revokedAt) }))
              : makeStatusPill('active', t('deviceActiveStatus'))),
            el('td', { 'data-label': t('colAction'), className: 'cell-action' }, dev.revokedAt ? el('span', { className: 'muted', textContent: '—' }) : revokeBtn)
          );
        }))
      )));
    } catch (err) {
      if (!isStale()) {
        tableSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  await loadDevices();
}

export async function renderReconciliationView(root, { onRefreshBanner, isStale = () => false } = {}) {
  const statusSlot = el('div', { 'aria-live': 'polite' });
  const summarySlot = el('div');
  const listSlot = el('div', {}, createLoadingState());
  const refreshBtn = el('button', { type: 'button', className: 'btn secondary', textContent: t('refresh') });
  refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, load));

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({
        title: t('reconciliationTitle'),
        subtitle: t('reconciliationSubtitle'),
        actions: refreshBtn,
      }),
      statusSlot,
      summarySlot
    ),
    el('section', { className: 'card' }, listSlot)
  );

  async function reconcile(id, outcome, btn) {
    const outcomeLabel = formatOpState(outcome);
    if (!globalThis.confirm(t('reconcileConfirmDetail', { id: id.slice(0, 12), outcome: outcomeLabel }))) {
      return;
    }
    statusSlot.replaceChildren();
    await runLocked(btn, async () => {
      try {
        await apiRequest(`/api/operations/${id}/reconcile`, { method: 'POST', body: { outcome } });
        if (isStale()) return;
        const msg = t('reconcileSuccess', { id: id.slice(0, 12), outcome: outcomeLabel });
        statusSlot.replaceChildren(alertBox('success', msg));
        showToast(msg, 'success');
        await load();
        await onRefreshBanner?.();
      } catch (err) {
        if (!isStale()) {
          statusSlot.replaceChildren(alertBox('error', err.message));
        }
      }
    });
  }

  async function load() {
    try {
      const data = await apiRequest('/api/operations/reconciliation');
      if (isStale()) return;
      summarySlot.replaceChildren(el('p', {
        textContent: t('reconciliationSummary', {
          count: data.unknownCount,
          budget: data.budget,
          saturatedSuffix: data.saturated ? t('reconciliationSaturatedSuffix') : '',
        }),
      }));
      const ops = data?.operations ?? [];
      if (!ops.length) {
        listSlot.replaceChildren(createEmptyState({ title: t('noPendingReconciliation') }));
        return;
      }
      listSlot.replaceChildren(el('div', { className: 'table-wrap' }, el('table', { className: 'responsive-table', 'aria-label': t('reconciliationTitle') },
        el('thead', {}, el('tr', {},
          el('th', { scope: 'col', textContent: t('colOperationId') }),
          el('th', { scope: 'col', textContent: t('colKind') }),
          el('th', { scope: 'col', textContent: t('colTarget') }),
          el('th', { scope: 'col', textContent: t('colFinished') }),
          el('th', { scope: 'col', textContent: t('colActions') })
        )),
        el('tbody', {}, ...ops.map(op => {
          const shortId = op.id.slice(0, 12);
          const btnCompleted = el('button', {
            type: 'button',
            className: 'btn small',
            textContent: t('reconcileCompleted'),
            'aria-label': `${t('reconcileCompleted')} (${shortId})`,
          });
          const btnFailed = el('button', {
            type: 'button',
            className: 'btn danger small',
            textContent: t('reconcileFailed'),
            'aria-label': `${t('reconcileFailed')} (${shortId})`,
          });
          const btnNever = el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('reconcileNeverRan'),
            'aria-label': `${t('reconcileNeverRan')} (${shortId})`,
          });
          btnCompleted.addEventListener('click', () => void reconcile(op.id, 'completed', btnCompleted));
          btnFailed.addEventListener('click', () => void reconcile(op.id, 'failed', btnFailed));
          btnNever.addEventListener('click', () => void reconcile(op.id, 'never_ran', btnNever));
          return el('tr', {},
            el('td', { 'data-label': t('colOperationId') }, el('code', { title: op.id, textContent: op.id })),
            el('td', { 'data-label': t('colKind'), textContent: formatOpKind(op.kind) }),
            el('td', { 'data-label': t('colTarget'), textContent: op.target }),
            el('td', { 'data-label': t('colFinished'), textContent: formatTime(op.finishedAt) }),
            el('td', { 'data-label': t('colActions'), className: 'cell-action cell-action-multi' }, el('div', { className: 'actions inline-controls' }, btnCompleted, btnFailed, btnNever))
          );
        }))
      )));
    } catch (err) {
      if (!isStale()) {
        listSlot.replaceChildren(alertBox('error', err.message));
      }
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

export async function renderPreferencesView(root, { onPreferenceChange, session = null, onSessionUpdated = null, isStale = () => false } = {}) {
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
    className: 'muted small-meta',
    textContent: pref === 'auto'
      ? t('prefsLangAutoHint', { detected: detectedName }, activeLang)
      : t('prefsLangManualHint', { current: currentName }, activeLang),
  });

  const currentTheme = localStorage.getItem('opermand.theme') || 'system';
  const themeSelect = el('select', { id: 'pref-theme' },
    el('option', { value: 'system', textContent: t('themeSystem', {}, activeLang) }),
    el('option', { value: 'light', textContent: t('themeLight', {}, activeLang) }),
    el('option', { value: 'dark', textContent: t('themeDark', {}, activeLang) })
  );
  themeSelect.value = currentTheme;

  const themeRadios = ['system', 'light', 'dark'].map(themeValue => {
    const labelText = themeValue === 'light'
      ? t('themeLight', {}, activeLang)
      : themeValue === 'dark'
        ? t('themeDark', {}, activeLang)
        : t('themeSystem', {}, activeLang);
    const radio = el('input', {
      type: 'radio',
      name: 'pref-theme-card',
      value: themeValue,
      checked: currentTheme === themeValue ? true : null,
    });
    radio.addEventListener('change', () => {
      if (!radio.checked) return;
      themeSelect.value = themeValue;
      localStorage.setItem('opermand.theme', themeValue);
      onPreferenceChange?.();
    });
    return el('label', {
      className: `pref-theme-card${currentTheme === themeValue ? ' is-selected' : ''}`,
    }, radio, el('span', { textContent: labelText }));
  });

  langSelect.addEventListener('change', () => {
    setLangPreference(langSelect.value);
    onPreferenceChange?.();
  });
  themeSelect.addEventListener('change', () => {
    localStorage.setItem('opermand.theme', themeSelect.value);
    onPreferenceChange?.();
  });

  const displayCard = el('section', { className: 'card' },
    makePageHeader({ title: t('prefsTitle', {}, activeLang), subtitle: t('prefsSubtitle', {}, activeLang) }),
    el('div', { className: 'grid-two' },
      el('div', {},
        el('label', { className: 'field', for: 'pref-lang' }, t('prefsLangLabel', {}, activeLang), langSelect),
        langHint
      ),
      el('div', {},
        el('label', { className: 'field', for: 'pref-theme' }, t('prefsThemeLabel', {}, activeLang), themeSelect),
        el('div', { className: 'pref-theme-options', role: 'group', 'aria-label': t('prefsThemeLabel', {}, activeLang) }, ...themeRadios)
      )
    )
  );

  const sessionBody = el('div', {}, createLoadingState());
  const sessionFeedback = el('div', { 'aria-live': 'polite' });
  const sessionCard = el('section', { className: 'card', id: 'session-security-card' },
    makePageHeader({ title: t('sessionSecurityTitle', {}, activeLang), subtitle: t('sessionSecuritySubtitle', {}, activeLang), headingTag: 'h2' }),
    sessionFeedback,
    sessionBody
  );

  root.replaceChildren(displayCard, sessionCard);

  let currentExpiresAt = session?.effectiveExpiresAt || session?.sessionExpiresAt || null;
  let activeTtlMinutes = Number(session?.ttlMinutes) || 1440;
  let activeSessions = [];

  function formatDurationLabel(minutes, lang) {
    const mins = Math.max(15, Math.round(Number(minutes) || 1440));
    if (mins % 1440 === 0) {
      const days = mins / 1440;
      return lang === 'ko' ? `${days}일` : `${days}d`;
    }
    if (mins % 60 === 0) {
      const hrs = mins / 60;
      return lang === 'ko' ? `${hrs}시간` : `${hrs}h`;
    }
    return lang === 'ko' ? `${mins}분` : `${mins}m`;
  }

  try {
    const policy = await apiRequest('/api/session/policy');
    if (isStale()) return;
    if (policy) {
      activeTtlMinutes = Number(policy.ttlMinutes) || activeTtlMinutes;
      if (policy.effectiveExpiresAt) currentExpiresAt = policy.effectiveExpiresAt;
      if (policy.csrfToken) setCsrfToken(policy.csrfToken);
      if (Array.isArray(policy.activeSessions)) activeSessions = policy.activeSessions;
    }
  } catch (err) {
    if (isStale()) return;
    sessionFeedback.replaceChildren(alertBox('info', t('sessionPolicyUnavailable', {}, activeLang)));
  }

  const metaExpires = el('p', {
    className: 'muted small-meta',
    textContent: t('sessionExpiresAtLabel', { time: formatDateTime(currentExpiresAt, activeLang) }, activeLang),
  });
  const metaPolicy = el('p', {
    className: 'muted small-meta',
    textContent: t('sessionPolicyActiveLabel', {
      duration: formatDurationLabel(activeTtlMinutes, activeLang),
      minutes: activeTtlMinutes,
    }, activeLang),
  });

  const ttlInput = el('input', {
    id: 'pref-session-ttl-min',
    type: 'number',
    min: '15',
    max: '43200',
    step: '1',
    value: String(Math.max(15, Math.min(43200, Math.round(activeTtlMinutes)))),
  });

  function showStepUpForSession(retryFn) {
    const authMode = session?.mode || 'token';
    if (authMode === 'oidc') {
      sessionFeedback.replaceChildren(
        el('div', { className: 'alert error', role: 'alert' },
          el('p', { textContent: t('stepUpOidcHint', {}, activeLang) }),
          el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: t('stepUpOidcAction', {}, activeLang) })
        )
      );
      return;
    }
    const tokenInput = el('input', {
      type: 'password',
      placeholder: t('stepUpTokenPlaceholder', {}, activeLang),
      'aria-label': t('stepUpTokenPlaceholder', {}, activeLang),
    });
    const verifyBtn = el('button', {
      type: 'button',
      className: 'btn small',
      textContent: t('stepUpVerifyBtn', {}, activeLang),
      onClick: () => void runLocked(verifyBtn, async () => {
        try {
          const reauthRes = await apiRequest('/api/session/reauth', { method: 'POST', body: { token: tokenInput.value } });
          if (reauthRes?.csrfToken) setCsrfToken(reauthRes.csrfToken);
          await retryFn();
        } catch (reauthErr) {
          if (!isStale()) {
            sessionFeedback.replaceChildren(alertBox('error', reauthErr.message));
          }
        }
      }),
    });
    sessionFeedback.replaceChildren(
      el('div', { className: 'alert error', role: 'alert' },
        el('p', { textContent: t('stepUpRequiredHint', {}, activeLang) }),
        el('div', { className: 'actions inline-controls' }, tokenInput, verifyBtn)
      )
    );
  }

  const activeSessionsSlot = el('div', { id: 'pref-active-sessions' });

  function renderActiveSessionsTable(list) {
    const items = Array.isArray(list) ? list : [];
    const heading = el('h3', { className: 'section-title', textContent: t('sessionActiveTitle', {}, activeLang) });
    if (items.length === 0) {
      activeSessionsSlot.replaceChildren(heading, createEmptyState(t('sessionActiveEmpty', {}, activeLang)));
      return;
    }
    const tbody = el('tbody', {}, ...items.map(item => {
      const revokeRowBtn = el('button', {
        type: 'button',
        className: 'btn danger small',
        textContent: t('sessionRevokeBtn', {}, activeLang),
        'aria-label': `${t('sessionRevokeBtn', {}, activeLang)} ${item.shortId || ''}`,
        onClick: () => void runLocked(revokeRowBtn, async () => {
          try {
            const res = await apiRequest('/api/session/revoke', {
              method: 'POST',
              body: { familyId: item.familyId },
            });
            if (isStale()) return;
            if (res?.revokedCurrent) {
              globalThis.location.assign('/signed-out');
              return;
            }
            activeSessions = Array.isArray(res?.activeSessions) ? res.activeSessions : [];
            renderActiveSessionsTable(activeSessions);
            sessionFeedback.replaceChildren(alertBox('success', t('sessionRevokedMsg', {}, activeLang)));
            showToast(t('sessionRevokedMsg', {}, activeLang), 'success');
          } catch (err) {
            if (!isStale()) {
              sessionFeedback.replaceChildren(alertBox('error', err.message));
            }
          }
        }),
      });
      const clientLabel = el('span', { textContent: item.clientFamily || '-' });
      const clientCell = item.current
        ? el('td', { 'data-label': t('sessionColClient', {}, activeLang) },
            clientLabel, ' ', el('span', { className: 'pill', textContent: t('sessionCurrentBadge', {}, activeLang) }))
        : el('td', { 'data-label': t('sessionColClient', {}, activeLang) }, clientLabel);
      return el('tr', {},
        clientCell,
        el('td', { 'data-label': t('sessionColMode', {}, activeLang), textContent: item.authMode || '-' }),
        el('td', { 'data-label': t('sessionColLastSeen', {}, activeLang), textContent: formatDateTime(item.lastSeenAt, activeLang) }),
        el('td', { 'data-label': t('sessionColExpires', {}, activeLang), textContent: formatDateTime(item.effectiveExpiresAt, activeLang) }),
        el('td', { 'data-label': t('sessionRevokeBtn', {}, activeLang) }, revokeRowBtn)
      );
    }));
    const table = el('table', { className: 'data-table responsive-table' },
      el('thead', {},
        el('tr', {},
          el('th', { textContent: t('sessionColClient', {}, activeLang) }),
          el('th', { textContent: t('sessionColMode', {}, activeLang) }),
          el('th', { textContent: t('sessionColLastSeen', {}, activeLang) }),
          el('th', { textContent: t('sessionColExpires', {}, activeLang) }),
          el('th', { textContent: '' })
        )
      ),
      tbody
    );
    activeSessionsSlot.replaceChildren(heading, el('div', { className: 'table-wrap' }, table));
  }

  renderActiveSessionsTable(activeSessions);

  async function savePolicy() {
    const ttlMinutes = Math.round(Number(ttlInput.value));
    if (!Number.isFinite(ttlMinutes) || ttlMinutes < 15 || ttlMinutes > 43200) {
      sessionFeedback.replaceChildren(alertBox('error', t('sessionValidationError', {}, activeLang)));
      return;
    }
    try {
      const saved = await apiRequest('/api/session/policy', {
        method: 'POST',
        body: { ttlMinutes },
      });
      if (isStale()) return;
      if (saved?.csrfToken) setCsrfToken(saved.csrfToken);
      const savedMinutes = Number(saved?.ttlMinutes) || ttlMinutes;
      ttlInput.value = String(savedMinutes);
      if (saved?.effectiveExpiresAt) {
        metaExpires.textContent = t('sessionExpiresAtLabel', { time: formatDateTime(saved.effectiveExpiresAt, activeLang) }, activeLang);
      }
      if (Array.isArray(saved?.activeSessions)) {
        activeSessions = saved.activeSessions;
        renderActiveSessionsTable(activeSessions);
      }
      const durationText = formatDurationLabel(savedMinutes, activeLang);
      metaPolicy.textContent = t('sessionPolicyActiveLabel', { duration: durationText, minutes: savedMinutes }, activeLang);
      const msg = t('sessionSavedMsg', { duration: durationText }, activeLang);
      sessionFeedback.replaceChildren(alertBox('success', msg));
      showToast(msg, 'success');
      const freshSession = await probeSession().catch(() => null);
      if (freshSession) onSessionUpdated?.(freshSession);
    } catch (err) {
      if (isStale()) return;
      if (err.code === 'OWNER_REAUTH_REQUIRED') {
        showStepUpForSession(savePolicy);
      } else {
        sessionFeedback.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  let revokeConfirming = false;
  async function executeRevokeAll() {
    try {
      const res = await apiRequest('/api/session/revoke-all', { method: 'POST', body: {} });
      if (isStale()) return;
      if (res?.signedOut) {
        showToast(t('sessionRevokeAllSuccess', {}, activeLang), 'success');
        globalThis.location.assign('/signed-out');
        return;
      }
      revokeConfirming = false;
      revokeBtn.textContent = t('sessionRevokeAllBtn', {}, activeLang);
      revokeCancelBtn.hidden = true;
      sessionFeedback.replaceChildren(alertBox('success', t('sessionRevokeAllSuccess', {}, activeLang)));
    } catch (err) {
      if (isStale()) return;
      sessionFeedback.replaceChildren(alertBox('error', err.message));
    }
  }

  const presets = [
    { key: 'sessionPreset15m', minutes: 15 },
    { key: 'sessionPreset1h', minutes: 60 },
    { key: 'sessionPreset8h', minutes: 480 },
    { key: 'sessionPreset1d', minutes: 1440 },
    { key: 'sessionPreset7d', minutes: 10080 },
    { key: 'sessionPreset30d', minutes: 43200 },
  ].map(p => el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t(p.key, {}, activeLang),
    onClick: () => {
      ttlInput.value = String(p.minutes);
    },
  }));

  const saveBtn = el('button', {
    id: 'pref-session-save',
    type: 'button',
    className: 'btn',
    textContent: t('sessionSaveBtn', {}, activeLang),
    onClick: () => void runLocked(saveBtn, savePolicy),
  });
  const revokeCancelBtn = el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t('cancelAction', {}, activeLang),
    hidden: true,
    onClick: () => {
      revokeConfirming = false;
      revokeBtn.textContent = t('sessionRevokeAllBtn', {}, activeLang);
      revokeCancelBtn.hidden = true;
    },
  });
  const revokeBtn = el('button', {
    id: 'pref-session-revoke-all',
    type: 'button',
    className: 'btn danger secondary',
    textContent: t('sessionRevokeAllBtn', {}, activeLang),
    onClick: () => {
      if (!revokeConfirming) {
        revokeConfirming = true;
        revokeBtn.textContent = t('sessionRevokeAllConfirm', {}, activeLang);
        revokeCancelBtn.hidden = false;
        return;
      }
      void runLocked(revokeBtn, executeRevokeAll);
    },
  });

  sessionBody.replaceChildren(
    metaExpires,
    metaPolicy,
    el('div', { className: 'field' },
      el('span', { className: 'muted small-meta', textContent: t('sessionPresetsLabel', {}, activeLang) }),
      el('div', { className: 'actions inline-controls' }, ...presets)
    ),
    el('label', { className: 'field', for: 'pref-session-ttl-min' }, t('sessionTtlMinutesLabel', {}, activeLang), ttlInput),
    el('div', { className: 'actions inline-controls' }, saveBtn, revokeBtn, revokeCancelBtn),
    activeSessionsSlot
  );
}
