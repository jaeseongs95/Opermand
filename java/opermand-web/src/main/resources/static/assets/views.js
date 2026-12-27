import {
  API_ERROR_CODE,
  RECONCILIATION_OUTCOME,
  UI_STATUS_STATE,
  apiRequest,
  createLinkedAbortController,
  isAbortError,
  probeSession,
  reauthWithToken,
  submitTokenLogin,
} from './api.js';
import {
  ADMIN_AUTH_MODE,
  ALERT_TONE,
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  isComposingEvent,
  makeCopyButton,
  makePageHeader,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showToast,
} from './dom.js';
import {
  UI_LOCALE,
  UI_THEME,
  detectBrowserLang,
  formatOpKind,
  formatOpState,
  formatTime,
  getLang,
  getLangPreference,
  getThemePreference,
  setLangPreference,
  setThemePreference,
  t,
} from './i18n.js';

export { detectBrowserLang, getLang, getLangPreference, setLangPreference, t };
export { renderOAuthView } from './oauth-view.js';

export function renderLoginView(root, session, { hasError, onAuthenticated }) {
  const card = el('section', { className: 'card auth-card' },
    el('div', { className: 'auth-header' },
      el('h1', { textContent: t('signInTitle') })
    )
  );
  if (hasError) {
    card.append(alertBox(ALERT_TONE.ERROR, t('loginRefused')));
  }
  if (session?.mode === ADMIN_AUTH_MODE.OIDC) {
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
      spellcheck: 'false',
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
            errorSlot.append(alertBox(ALERT_TONE.ERROR, `${t('loginRefused')} (${err.code || err.message})`));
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
import { renderSessionsView as renderSessionsViewModule } from './sessions-view.js';
import { renderUpdatesView as renderUpdatesViewModule } from './updates-view.js';

export async function renderWorkView(root, options = {}) {
  return renderWorkViewModule(root, options);
}

export async function renderHistoryView(root, options = {}) {
  return renderHistoryViewModule(root, options);
}

/**
 * @param {any} root
 * @param {{
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 * }} [options]
 */
export async function renderDevicesView(root, { isStale = () => false, signal = undefined, session = null, onSessionUpdated = null } = {}) {
  const feedbackSlot = el('div', { className: 'card-feedback' });
  const issuedSlot = el('div');
  const tableSlot = el('div', {}, createLoadingState());
  let loadSeq = 0;
  let loadAbort = null;
  const nameInput = el('input', {
    type: 'text',
    id: 'device-name-input',
    placeholder: t('deviceNamePlaceholder'),
    required: true,
  });
  const issueBtn = el('button', { type: 'submit', className: 'btn', id: 'issue-device-btn', textContent: t('issueDevice') });

  attachImeSafeEnter(nameInput);

  function showDeviceError(message) {
    feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, message));
    feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
    showToast(message, ALERT_TONE.ERROR, 4500);
  }

  async function issueDevice(trimmed) {
    try {
      const created = await apiRequest('/api/devices', { method: 'POST', body: { name: trimmed } });
      if (isStale()) return;
      nameInput.value = '';
      feedbackSlot.replaceChildren();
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
      if (isStale()) return;
      if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
        await mountLiveStepUp(feedbackSlot, {
          session,
          onSessionUpdated,
          probeSession,
          reauth: reauthWithToken,
          retryFn: () => issueDevice(trimmed),
          lockButtons: [issueBtn],
          isStale,
        });
      } else {
        showDeviceError(err.message);
      }
    }
  }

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
      await runLocked(issueBtn, () => issueDevice(trimmed));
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
    const seq = ++loadSeq;
    loadAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    loadAbort = linked;
    try {
      const data = await apiRequest('/api/devices', { signal: linked.signal });
      if (isStale() || seq !== loadSeq) return;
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
          let actionEl;
          if (dev.revokedAt) {
            actionEl = el('span', { className: 'muted', textContent: '—' });
          } else {
            const revokeBtn = el('button', {
              type: 'button',
              className: 'btn danger small',
              textContent: t('revoke'),
              'aria-label': `${t('revoke')} ${dev.name}`,
            });
            async function revokeDevice() {
              feedbackSlot.replaceChildren();
              try {
                await apiRequest(`/api/devices/${encodeURIComponent(dev.id)}/revoke`, { method: 'POST' });
                if (isStale()) return;
                showToast(t('deviceRevokedSuccess', { name: dev.name }), ALERT_TONE.SUCCESS);
                await loadDevices();
              } catch (err) {
                if (isStale()) return;
                if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
                  await mountLiveStepUp(feedbackSlot, {
                    session,
                    onSessionUpdated,
                    probeSession,
                    reauth: reauthWithToken,
                    retryFn: revokeDevice,
                    lockButtons: [revokeBtn],
                    isStale,
                  });
                } else {
                  showDeviceError(err.message);
                }
              }
            }
            revokeBtn.addEventListener('click', () => void runLocked(revokeBtn, revokeDevice));
            actionEl = revokeBtn;
          }
          return el('tr', {},
            el('td', { 'data-label': t('colName'), textContent: dev.name }),
            el('td', { 'data-label': t('colId') }, el('code', { textContent: dev.id })),
            el('td', { 'data-label': t('colCreated'), textContent: formatTime(dev.createdAt) }),
            el('td', { 'data-label': t('colStatus') }, dev.revokedAt
              ? makeStatusPill(UI_STATUS_STATE.REVOKED, t('deviceRevokedStatus', { time: formatTime(dev.revokedAt) }))
              : makeStatusPill(UI_STATUS_STATE.ACTIVE, t('deviceActiveStatus'))),
            el('td', { 'data-label': t('colAction'), className: 'cell-action' }, actionEl)
          );
        }))
      )));
    } catch (err) {
      if (!isAbortError(err) && !isStale() && seq === loadSeq) {
        tableSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
      }
    } finally {
      linked.dispose();
    }
  }

  await loadDevices();
}

export async function renderReconciliationView(root, { onRefreshBanner, isStale = () => false, signal = undefined } = {}) {
  const statusSlot = el('div');
  const summarySlot = el('div');
  const listSlot = el('div', {}, createLoadingState());
  let loadSeq = 0;
  let loadAbort = null;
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

  async function submitReconcile(id, outcome, outcomeLabel, rowButtons, triggerBtn) {
    statusSlot.replaceChildren();
    const siblingButtons = (rowButtons || []).filter(b => b && b !== triggerBtn);
    for (const b of siblingButtons) b.disabled = true;
    try {
      await runLocked(triggerBtn, async () => {
        try {
          await apiRequest(`/api/operations/${encodeURIComponent(id)}/reconcile`, { method: 'POST', body: { outcome } });
          if (isStale()) return;
          const msg = t('reconcileSuccess', { id: id.slice(0, 12), outcome: outcomeLabel });
          statusSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
          showToast(msg, ALERT_TONE.SUCCESS);
          await load();
          await onRefreshBanner?.();
        } catch (err) {
          if (!isStale()) {
            statusSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
            statusSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
            showToast(err.message, ALERT_TONE.ERROR, 4500);
          }
        }
      });
    } finally {
      for (const b of siblingButtons) {
        if (b.isConnected) b.disabled = false;
      }
    }
  }

  function promptReconcileConfirm(opId, outcome, rowButtons, triggerBtn, confirmSlot) {
    const shortId = opId.slice(0, 12);
    const outcomeLabel = formatOpState(outcome);
    for (const b of rowButtons) b.disabled = true;
    const confirmBtn = el('button', {
      type: 'button',
      className: outcome === RECONCILIATION_OUTCOME.FAILED ? 'btn danger small' : 'btn small',
      textContent: t('reconcileConfirmAction'),
    });
    const cancelBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('cancelAction'),
      onClick: () => {
        confirmSlot.replaceChildren();
        confirmSlot.hidden = true;
        for (const b of rowButtons) {
          if (b.isConnected) b.disabled = false;
        }
        triggerBtn?.focus?.();
      },
    });
    confirmBtn.addEventListener('click', () => {
      void submitReconcile(opId, outcome, outcomeLabel, [...rowButtons, confirmBtn, cancelBtn], confirmBtn);
    });
    confirmSlot.hidden = false;
    confirmSlot.replaceChildren(
      el('div', { className: 'inline-confirm-row', role: 'group', 'aria-label': t('reconcileConfirmDetail', { id: shortId, outcome: outcomeLabel }) },
        el('p', { className: 'small-meta', textContent: t('reconcileConfirmDetail', { id: shortId, outcome: outcomeLabel }) }),
        el('div', { className: 'actions inline-controls' }, confirmBtn, cancelBtn)
      )
    );
    if (outcome === RECONCILIATION_OUTCOME.FAILED) {
      cancelBtn.focus?.();
    } else {
      confirmBtn.focus?.();
    }
  }

  async function load() {
    const seq = ++loadSeq;
    loadAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    loadAbort = linked;
    try {
      const data = await apiRequest('/api/operations/reconciliation', { signal: linked.signal });
      if (isStale() || seq !== loadSeq) return;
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
          const confirmSlot = el('div', { className: 'inline-confirm-box', hidden: true });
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
          const rowButtons = [btnCompleted, btnFailed, btnNever];
          btnCompleted.addEventListener('click', () => promptReconcileConfirm(op.id, RECONCILIATION_OUTCOME.COMPLETED, rowButtons, btnCompleted, confirmSlot));
          btnFailed.addEventListener('click', () => promptReconcileConfirm(op.id, RECONCILIATION_OUTCOME.FAILED, rowButtons, btnFailed, confirmSlot));
          btnNever.addEventListener('click', () => promptReconcileConfirm(op.id, RECONCILIATION_OUTCOME.NEVER_RAN, rowButtons, btnNever, confirmSlot));
          return el('tr', {},
            el('td', { 'data-label': t('colOperationId') }, el('code', { title: op.id, textContent: op.id })),
            el('td', { 'data-label': t('colKind'), textContent: formatOpKind(op.kind) }),
            el('td', { 'data-label': t('colTarget'), textContent: op.target }),
            el('td', { 'data-label': t('colFinished'), textContent: formatTime(op.finishedAt) }),
            el('td', { 'data-label': t('colActions'), className: 'cell-action cell-action-multi' },
              el('div', { className: 'actions inline-controls' }, btnCompleted, btnFailed, btnNever),
              confirmSlot
            )
          );
        }))
      )));
    } catch (err) {
      if (!isAbortError(err) && !isStale() && seq === loadSeq) {
        listSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
      }
    } finally {
      linked.dispose();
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

export async function renderSessionsView(root, options = {}) {
  return renderSessionsViewModule(root, options);
}

export async function renderUpdatesView(root, options = {}) {
  return renderUpdatesViewModule(root, options);
}

export async function renderPreferencesView(root, { onPreferenceChange } = {}) {
  const activeLang = getLang();
  const pref = getLangPreference();
  const detectedName = detectBrowserLang() === UI_LOCALE.KO ? t('langNameKo', {}, activeLang) : t('langNameEn', {}, activeLang);
  const currentName = activeLang === UI_LOCALE.KO ? t('langNameKo', {}, activeLang) : t('langNameEn', {}, activeLang);

  const langSelect = el('select', { id: 'pref-lang' },
    el('option', { value: UI_LOCALE.AUTO, textContent: t('langAuto', { detected: detectedName }, activeLang) }),
    el('option', { value: UI_LOCALE.KO, textContent: t('langKo', {}, activeLang) }),
    el('option', { value: UI_LOCALE.EN, textContent: t('langEn', {}, activeLang) })
  );
  langSelect.value = pref;

  const langHint = el('p', {
    className: 'muted small-meta',
    textContent: pref === UI_LOCALE.AUTO
      ? t('prefsLangAutoHint', { detected: detectedName }, activeLang)
      : t('prefsLangManualHint', { current: currentName }, activeLang),
  });

  const currentTheme = getThemePreference();
  const themeSelect = el('select', { id: 'pref-theme' },
    el('option', { value: UI_THEME.SYSTEM, textContent: t('themeSystem', {}, activeLang) }),
    el('option', { value: UI_THEME.LIGHT, textContent: t('themeLight', {}, activeLang) }),
    el('option', { value: UI_THEME.DARK, textContent: t('themeDark', {}, activeLang) })
  );
  themeSelect.value = currentTheme;

  const currentThemeName = currentTheme === UI_THEME.LIGHT
    ? t('themeLight', {}, activeLang)
    : currentTheme === UI_THEME.DARK
      ? t('themeDark', {}, activeLang)
      : t('themeSystem', {}, activeLang);
  const themeHint = el('p', {
    className: 'muted small-meta',
    textContent: currentTheme === UI_THEME.SYSTEM
      ? t('prefsThemeSystemHint', {}, activeLang)
      : t('prefsThemeManualHint', { current: currentThemeName }, activeLang),
  });

  langSelect.addEventListener('change', () => {
    setLangPreference(langSelect.value);
    onPreferenceChange?.();
  });
  themeSelect.addEventListener('change', () => {
    setThemePreference(themeSelect.value);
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
        themeHint
      )
    )
  );

  root.replaceChildren(displayCard);
}
