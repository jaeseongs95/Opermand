import { API_ERROR_CODE, UI_STATUS_STATE, apiRequest, isAbortError, probeSession, reauthWithToken, setCsrfToken } from './api.js';
import {
  ADMIN_AUTH_MODE,
  ALERT_TONE,
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  makePageHeader,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showToast,
} from './dom.js';
import { UI_LOCALE, formatDateTime, getLang, t } from './i18n.js';

export const TTL_UNIT = Object.freeze({
  MINUTES: 'minutes',
  HOURS: 'hours',
  DAYS: 'days',
});

const MIN_TTL_MINUTES = 15;
const MAX_TTL_MINUTES = 43200;
const DEFAULT_TTL_MINUTES = 1440;

const UNIT_FACTORS = Object.freeze({
  [TTL_UNIT.MINUTES]: 1,
  [TTL_UNIT.HOURS]: 60,
  [TTL_UNIT.DAYS]: 1440,
});

const UNIT_INPUT_BOUNDS = Object.freeze({
  [TTL_UNIT.MINUTES]: { min: '15', max: '43200' },
  [TTL_UNIT.HOURS]: { min: '1', max: '720' },
  [TTL_UNIT.DAYS]: { min: '1', max: '30' },
});

export function decomposeTtlMinutes(ttlMinutes) {
  const numeric = Number(ttlMinutes);
  const mins = Number.isFinite(numeric)
    ? Math.max(MIN_TTL_MINUTES, Math.min(MAX_TTL_MINUTES, Math.round(numeric)))
    : DEFAULT_TTL_MINUTES;
  if (mins % 1440 === 0) {
    return { value: mins / 1440, unit: TTL_UNIT.DAYS };
  }
  if (mins % 60 === 0) {
    return { value: mins / 60, unit: TTL_UNIT.HOURS };
  }
  return { value: mins, unit: TTL_UNIT.MINUTES };
}

export function toTtlMinutes(rawValue, unit) {
  const trimmed = String(rawValue ?? '').trim();
  if (!/^\d+$/.test(trimmed) || !Object.hasOwn(UNIT_FACTORS, unit)) {
    return null;
  }
  const amount = Number(trimmed);
  if (!Number.isSafeInteger(amount) || amount <= 0) {
    return null;
  }
  const minutes = amount * UNIT_FACTORS[unit];
  if (minutes < MIN_TTL_MINUTES || minutes > MAX_TTL_MINUTES) {
    return null;
  }
  return minutes;
}

export function formatAbsoluteDuration(minutes, lang = getLang()) {
  const numeric = Number(minutes);
  const mins = Number.isFinite(numeric)
    ? Math.max(MIN_TTL_MINUTES, Math.min(MAX_TTL_MINUTES, Math.round(numeric)))
    : DEFAULT_TTL_MINUTES;
  const days = Math.floor(mins / 1440);
  const hours = Math.floor((mins % 1440) / 60);
  const remMins = mins % 60;
  if (lang === UI_LOCALE.KO) {
    return [
      days > 0 ? `${days}일` : '',
      hours > 0 ? `${hours}시간` : '',
      remMins > 0 ? `${remMins}분` : '',
    ].filter(Boolean).join(' ');
  }
  return [
    days > 0 ? `${days} ${days === 1 ? 'day' : 'days'}` : '',
    hours > 0 ? `${hours} ${hours === 1 ? 'hour' : 'hours'}` : '',
    remMins > 0 ? `${remMins} ${remMins === 1 ? 'minute' : 'minutes'}` : '',
  ].filter(Boolean).join(' ');
}

export function formatSessionAuthMode(mode, lang = getLang()) {
  if (mode === ADMIN_AUTH_MODE.TOKEN) return t('sessionAuthModeToken', {}, lang);
  if (mode === ADMIN_AUTH_MODE.OIDC) return t('sessionAuthModeOidc', {}, lang);
  return mode || '—';
}

function isMeaningfulTimestamp(iso) {
  if (!iso) return false;
  const parsed = Date.parse(iso);
  return Number.isFinite(parsed) && parsed > 0;
}

/**
 * @param {any} root
 * @param {{
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 * }} [options]
 */
export async function renderSessionsView(root, { session = null, onSessionUpdated = null, isStale = () => false, signal = undefined } = {}) {
  const activeLang = getLang();
  const feedbackSlot = el('div', { id: 'session-feedback', className: 'card-feedback' });
  const policyBody = el('div', {}, createLoadingState());
  const activeSessionsSlot = el('div', { id: 'active-sessions-body' }, createLoadingState());

  let revokeConfirming = false;
  const revokeCancelBtn = el('button', {
    id: 'session-revoke-all-cancel',
    type: 'button',
    className: 'btn secondary small',
    textContent: t('cancelAction', {}, activeLang),
    hidden: true,
    onClick: () => {
      revokeConfirming = false;
      revokeAllBtn.textContent = t('sessionRevokeAllBtn', {}, activeLang);
      revokeCancelBtn.hidden = true;
    },
  });

  function reportSessionError(message) {
    feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, message));
    feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
    showToast(message, ALERT_TONE.ERROR, 4500);
  }

  async function executeRevokeAll() {
    try {
      /** @type {{ signedOut?: boolean }} */
      const res = await apiRequest('/api/session/revoke-all', { method: 'POST', body: {} });
      if (isStale()) return;
      if (res?.signedOut) {
        showToast(t('sessionRevokeAllSuccess', {}, activeLang), ALERT_TONE.SUCCESS);
        globalThis.location.assign('/signed-out');
        return;
      }
      revokeConfirming = false;
      revokeAllBtn.textContent = t('sessionRevokeAllBtn', {}, activeLang);
      revokeCancelBtn.hidden = true;
      feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, t('sessionRevokeAllSuccess', {}, activeLang)));
    } catch (err) {
      if (isStale()) return;
      if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
        await showStepUpForSession(executeRevokeAll, [revokeAllBtn, revokeCancelBtn]);
      } else {
        reportSessionError(err.message);
      }
    }
  }

  const revokeAllBtn = el('button', {
    id: 'session-revoke-all',
    type: 'button',
    className: 'btn secondary',
    textContent: t('sessionRevokeAllBtn', {}, activeLang),
    onClick: () => {
      if (!revokeConfirming) {
        revokeConfirming = true;
        revokeAllBtn.textContent = t('sessionRevokeAllConfirm', {}, activeLang);
        revokeCancelBtn.hidden = false;
        return;
      }
      void runLocked(revokeAllBtn, async () => {
        revokeCancelBtn.disabled = true;
        try {
          await executeRevokeAll();
        } finally {
          revokeCancelBtn.disabled = false;
        }
      });
    },
  });

  const pageHeader = el('header', { className: 'sessions-page-header' },
    makePageHeader({
      title: t('sessionsTitle', {}, activeLang),
      subtitle: t('sessionsSubtitle', {}, activeLang),
      actions: el('div', { className: 'actions inline-controls' }, revokeAllBtn, revokeCancelBtn),
    })
  );

  const infoBanner = el('div', { className: 'alert info session-info-banner', role: 'note' },
    t('sessionInfoBanner', {}, activeLang)
  );

  const policyCard = el('section', { className: 'card', id: 'session-policy-card' },
    el('div', { className: 'section-header' },
      el('h2', { textContent: t('sessionPolicyTitle', {}, activeLang) })
    ),
    policyBody
  );

  const activeCard = el('section', { className: 'card', id: 'active-sessions-card' },
    el('div', { className: 'section-header' },
      el('h2', { textContent: t('sessionActiveTitle', {}, activeLang) })
    ),
    activeSessionsSlot
  );

  root.replaceChildren(pageHeader, infoBanner, feedbackSlot, policyCard, activeCard);

  let activeTtlMinutes = Number(session?.ttlMinutes) || DEFAULT_TTL_MINUTES;
  let updatedBy = null;
  let updatedAt = null;
  let activeSessions = [];
  let policyUnavailable = false;

  try {
    /** @type {{ ttlMinutes?: number, updatedBy?: string | null, updatedAt?: string | null, csrfToken?: string, activeSessions?: Array<any> } | null} */
    const policy = await apiRequest('/api/session/policy', { signal });
    if (isStale()) return;
    if (policy) {
      activeTtlMinutes = Number(policy.ttlMinutes) || activeTtlMinutes;
      updatedBy = policy.updatedBy || null;
      updatedAt = policy.updatedAt || null;
      if (policy.csrfToken) setCsrfToken(policy.csrfToken);
      if (Array.isArray(policy.activeSessions)) activeSessions = policy.activeSessions;
    }
  } catch (err) {
    if (isAbortError(err) || isStale()) return;
    policyUnavailable = true;
    feedbackSlot.replaceChildren(alertBox(ALERT_TONE.INFO, t('sessionPolicyUnavailable', {}, activeLang)));
  }
  revokeAllBtn.disabled = policyUnavailable;

  async function showStepUpForSession(retryFn, lockButtons = []) {
    await mountLiveStepUp(feedbackSlot, {
      session,
      onSessionUpdated,
      probeSession,
      reauth: reauthWithToken,
      retryFn,
      lockButtons,
      isStale,
      lang: activeLang,
    });
  }

  const metaSlot = el('div', { id: 'session-policy-meta', className: 'session-policy-meta' });
  function renderPolicyMeta() {
    const lines = [
      el('p', {
        className: 'muted small-meta',
        textContent: t('sessionAbsoluteLifetimeLabel', {
          duration: formatAbsoluteDuration(activeTtlMinutes, activeLang),
        }, activeLang),
      }),
    ];
    if (updatedBy && isMeaningfulTimestamp(updatedAt)) {
      lines.push(el('p', {
        className: 'muted small-meta',
        textContent: t('sessionLastUpdatedLabel', {
          actor: updatedBy,
          time: formatDateTime(updatedAt, activeLang),
        }, activeLang),
      }));
    }
    metaSlot.replaceChildren(...lines);
  }
  renderPolicyMeta();

  const initialParts = decomposeTtlMinutes(activeTtlMinutes);
  const initialBounds = UNIT_INPUT_BOUNDS[initialParts.unit];
  const ttlValueInput = el('input', {
    id: 'session-ttl-value',
    type: 'number',
    min: initialBounds.min,
    max: initialBounds.max,
    step: '1',
    value: String(initialParts.value),
    disabled: policyUnavailable,
  });
  const unitSelect = el('select', {
    id: 'session-ttl-unit',
    disabled: policyUnavailable,
  },
  el('option', { value: TTL_UNIT.MINUTES, textContent: t('sessionUnitMinutes', {}, activeLang) }),
  el('option', { value: TTL_UNIT.HOURS, textContent: t('sessionUnitHours', {}, activeLang) }),
  el('option', { value: TTL_UNIT.DAYS, textContent: t('sessionUnitDays', {}, activeLang) }));
  unitSelect.value = initialParts.unit;
  unitSelect.addEventListener('change', () => {
    const bounds = Object.hasOwn(UNIT_INPUT_BOUNDS, unitSelect.value)
      ? UNIT_INPUT_BOUNDS[unitSelect.value]
      : UNIT_INPUT_BOUNDS[TTL_UNIT.MINUTES];
    ttlValueInput.setAttribute('min', bounds.min);
    ttlValueInput.setAttribute('max', bounds.max);
  });

  const saveBtn = el('button', {
    id: 'session-policy-save',
    type: 'submit',
    className: 'btn',
    textContent: t('sessionSaveBtn', {}, activeLang),
    disabled: policyUnavailable,
  });

  function renderActiveSessionsTable(list) {
    const items = Array.isArray(list) ? list : [];
    const countText = items.length === 1
      ? t('sessionActiveCountOne', { count: 1 }, activeLang)
      : t('sessionActiveCount', { count: items.length }, activeLang);
    const countLabel = el('p', {
      id: 'active-sessions-count',
      className: 'session-count-label',
      textContent: countText,
    });
    if (items.length === 0) {
      activeSessionsSlot.replaceChildren(
        countLabel,
        createEmptyState({ title: t('sessionActiveEmpty', {}, activeLang) })
      );
      return;
    }
    const tbody = el('tbody', {}, ...items.map(item => {
      const displayId = item.shortId || (item.familyId ? item.familyId.slice(0, 8) : '—');
      const revokeRowBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('sessionRevokeBtn', {}, activeLang),
        'aria-label': `${t('sessionRevokeBtn', {}, activeLang)} ${displayId}`,
        onClick: () => void runLocked(revokeRowBtn, async () => {
          async function performRevokeRow() {
            try {
              /** @type {{ revokedCurrent?: boolean, activeSessions?: Array<any> }} */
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
              const revokedMsg = t('sessionRevokedMsg', {}, activeLang);
              feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, revokedMsg));
              showToast(revokedMsg, ALERT_TONE.SUCCESS);
            } catch (err) {
              if (isStale()) return;
              if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
                await showStepUpForSession(performRevokeRow, [revokeRowBtn]);
              } else {
                reportSessionError(err.message);
              }
            }
          }
          await performRevokeRow();
        }),
      });
      const sessionChip = el('code', { className: 'session-id-chip', textContent: displayId });
      const sessionGroup = item.current
        ? el('span', { className: 'session-id-group' },
            sessionChip,
            makeStatusPill(UI_STATUS_STATE.ACTIVE, t('sessionCurrentBadge', {}, activeLang)))
        : el('span', { className: 'session-id-group' }, sessionChip);
      const sessionCell = el('td', { 'data-label': t('sessionColSession', {}, activeLang) }, sessionGroup);
      return el('tr', {},
        sessionCell,
        el('td', { 'data-label': t('sessionColMode', {}, activeLang), textContent: formatSessionAuthMode(item.authMode, activeLang) }),
        el('td', { 'data-label': t('sessionColClient', {}, activeLang), textContent: item.clientFamily || '—' }),
        el('td', { 'data-label': t('sessionColSignedIn', {}, activeLang), textContent: formatDateTime(item.createdAt, activeLang) }),
        el('td', { 'data-label': t('sessionColLastSeen', {}, activeLang), textContent: formatDateTime(item.lastSeenAt, activeLang) }),
        el('td', { 'data-label': t('sessionColExpires', {}, activeLang), textContent: formatDateTime(item.effectiveExpiresAt, activeLang) }),
        el('td', { 'data-label': t('sessionColAction', {}, activeLang), className: 'cell-action' }, revokeRowBtn)
      );
    }));
    const table = el('table', {
      id: 'active-sessions-table',
      className: 'data-table responsive-table',
      'aria-label': t('sessionActiveTitle', {}, activeLang),
    },
    el('thead', {},
      el('tr', {},
        el('th', { scope: 'col', textContent: t('sessionColSession', {}, activeLang) }),
        el('th', { scope: 'col', textContent: t('sessionColMode', {}, activeLang) }),
        el('th', { scope: 'col', textContent: t('sessionColClient', {}, activeLang) }),
        el('th', { scope: 'col', textContent: t('sessionColSignedIn', {}, activeLang) }),
        el('th', { scope: 'col', textContent: t('sessionColLastSeen', {}, activeLang) }),
        el('th', { scope: 'col', textContent: t('sessionColExpires', {}, activeLang) }),
        el('th', { scope: 'col', textContent: t('sessionColAction', {}, activeLang) })
      )
    ),
    tbody);
    activeSessionsSlot.replaceChildren(countLabel, el('div', { className: 'table-wrap' }, table));
  }

  async function savePolicy() {
    const ttlMinutes = toTtlMinutes(ttlValueInput.value, unitSelect.value);
    if (ttlMinutes === null) {
      reportSessionError(t('sessionValidationError', {}, activeLang));
      ttlValueInput.focus?.();
      return;
    }
    try {
      /** @type {{ csrfToken?: string, ttlMinutes?: number, updatedBy?: string | null, updatedAt?: string | null, activeSessions?: Array<any> }} */
      const saved = await apiRequest('/api/session/policy', {
        method: 'POST',
        body: { ttlMinutes },
      });
      if (isStale()) return;
      if (saved?.csrfToken) setCsrfToken(saved.csrfToken);
      activeTtlMinutes = Number(saved?.ttlMinutes) || ttlMinutes;
      if (saved?.updatedBy) updatedBy = saved.updatedBy;
      if (saved?.updatedAt) updatedAt = saved.updatedAt;
      const savedParts = decomposeTtlMinutes(activeTtlMinutes);
      const savedBounds = UNIT_INPUT_BOUNDS[savedParts.unit];
      ttlValueInput.value = String(savedParts.value);
      unitSelect.value = savedParts.unit;
      ttlValueInput.setAttribute('min', savedBounds.min);
      ttlValueInput.setAttribute('max', savedBounds.max);
      renderPolicyMeta();
      if (Array.isArray(saved?.activeSessions)) {
        activeSessions = saved.activeSessions;
        renderActiveSessionsTable(activeSessions);
      }
      const durationText = formatAbsoluteDuration(activeTtlMinutes, activeLang);
      const msg = t('sessionSavedMsg', { duration: durationText }, activeLang);
      feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
      showToast(msg, ALERT_TONE.SUCCESS);
      const freshSession = await probeSession().catch(() => null);
      if (freshSession) onSessionUpdated?.(freshSession);
    } catch (err) {
      if (isStale()) return;
      if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
        await showStepUpForSession(savePolicy, [saveBtn]);
      } else {
        reportSessionError(err.message);
      }
    }
  }

  const triggerSave = () => void runLocked(saveBtn, savePolicy);
  attachImeSafeEnter(ttlValueInput, triggerSave);
  const policyForm = el('form', {
    className: 'session-policy-form',
    onSubmit: ev => {
      ev.preventDefault();
      triggerSave();
    },
  },
  el('label', { className: 'field session-ttl-field', for: 'session-ttl-value' },
    t('sessionLifetimeLabel', {}, activeLang),
    ttlValueInput
  ),
  el('label', { className: 'field session-unit-field', for: 'session-ttl-unit' },
    t('sessionUnitLabel', {}, activeLang),
    unitSelect
  ),
  el('div', { className: 'session-policy-submit' }, saveBtn));

  const policyHint = el('p', {
    className: 'muted small-meta session-policy-hint',
    textContent: t('sessionPolicyHint', {}, activeLang),
  });

  policyBody.replaceChildren(metaSlot, policyForm, policyHint);
  renderActiveSessionsTable(activeSessions);
}
