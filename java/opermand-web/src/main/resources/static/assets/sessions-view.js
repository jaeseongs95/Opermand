import { apiRequest, probeSession, setCsrfToken } from './api.js';
import {
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  makePageHeader,
  makeStatusPill,
  runLocked,
  showToast,
} from './dom.js';
import { formatDateTime, getLang, t } from './i18n.js';

const MIN_TTL_MINUTES = 15;
const MAX_TTL_MINUTES = 43200;
const DEFAULT_TTL_MINUTES = 1440;

const UNIT_FACTORS = Object.freeze({
  minutes: 1,
  hours: 60,
  days: 1440,
});

const UNIT_INPUT_BOUNDS = Object.freeze({
  minutes: { min: '15', max: '43200' },
  hours: { min: '1', max: '720' },
  days: { min: '1', max: '30' },
});

export function decomposeTtlMinutes(ttlMinutes) {
  const numeric = Number(ttlMinutes);
  const mins = Number.isFinite(numeric)
    ? Math.max(MIN_TTL_MINUTES, Math.min(MAX_TTL_MINUTES, Math.round(numeric)))
    : DEFAULT_TTL_MINUTES;
  if (mins % 1440 === 0) {
    return { value: mins / 1440, unit: 'days' };
  }
  if (mins % 60 === 0) {
    return { value: mins / 60, unit: 'hours' };
  }
  return { value: mins, unit: 'minutes' };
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
  if (lang === 'ko') {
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
  if (mode === 'token') return t('sessionAuthModeToken', {}, lang);
  if (mode === 'oidc') return t('sessionAuthModeOidc', {}, lang);
  return mode || '—';
}

function isMeaningfulTimestamp(iso) {
  if (!iso) return false;
  const parsed = Date.parse(iso);
  return Number.isFinite(parsed) && parsed > 0;
}

export async function renderSessionsView(root, { session = null, onSessionUpdated = null, isStale = () => false } = {}) {
  const activeLang = getLang();
  const feedbackSlot = el('div', { id: 'session-feedback', 'aria-live': 'polite' });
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
      revokeAllBtn.textContent = t('sessionRevokeAllBtn', {}, activeLang);
      revokeCancelBtn.hidden = true;
      feedbackSlot.replaceChildren(alertBox('success', t('sessionRevokeAllSuccess', {}, activeLang)));
    } catch (err) {
      if (!isStale()) {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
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
      void runLocked(revokeAllBtn, executeRevokeAll);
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
    const policy = await apiRequest('/api/session/policy');
    if (isStale()) return;
    if (policy) {
      activeTtlMinutes = Number(policy.ttlMinutes) || activeTtlMinutes;
      updatedBy = policy.updatedBy || null;
      updatedAt = policy.updatedAt || null;
      if (policy.csrfToken) setCsrfToken(policy.csrfToken);
      if (Array.isArray(policy.activeSessions)) activeSessions = policy.activeSessions;
    }
  } catch {
    if (isStale()) return;
    policyUnavailable = true;
    feedbackSlot.replaceChildren(alertBox('info', t('sessionPolicyUnavailable', {}, activeLang)));
  }

  function showStepUpForSession(retryFn) {
    const authMode = session?.mode || 'token';
    showToast(t('stepUpToast', {}, activeLang), 'warn', 4500);
    if (authMode === 'oidc') {
      feedbackSlot.replaceChildren(
        el('div', { className: 'alert error', role: 'alert' },
          el('p', { textContent: t('stepUpOidcHint', {}, activeLang) }),
          el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: t('stepUpOidcAction', {}, activeLang) })
        )
      );
      feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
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
    });
    const runVerify = () => void runLocked(verifyBtn, async () => {
      try {
        const reauthRes = await apiRequest('/api/session/reauth', { method: 'POST', body: { token: tokenInput.value } });
        if (reauthRes?.csrfToken) setCsrfToken(reauthRes.csrfToken);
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
        el('p', { textContent: t('stepUpRequiredHint', {}, activeLang) }),
        el('div', { className: 'actions inline-controls' }, tokenInput, verifyBtn)
      )
    );
    feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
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
  el('option', { value: 'minutes', textContent: t('sessionUnitMinutes', {}, activeLang) }),
  el('option', { value: 'hours', textContent: t('sessionUnitHours', {}, activeLang) }),
  el('option', { value: 'days', textContent: t('sessionUnitDays', {}, activeLang) }));
  unitSelect.value = initialParts.unit;
  unitSelect.addEventListener('change', () => {
    const bounds = UNIT_INPUT_BOUNDS[unitSelect.value] || UNIT_INPUT_BOUNDS.minutes;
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
            const revokedMsg = t('sessionRevokedMsg', {}, activeLang);
            feedbackSlot.replaceChildren(alertBox('success', revokedMsg));
            showToast(revokedMsg, 'success');
          } catch (err) {
            if (!isStale()) {
              feedbackSlot.replaceChildren(alertBox('error', err.message));
            }
          }
        }),
      });
      const sessionChip = el('code', { className: 'session-id-chip', textContent: displayId });
      const sessionGroup = item.current
        ? el('span', { className: 'session-id-group' },
            sessionChip,
            makeStatusPill('active', t('sessionCurrentBadge', {}, activeLang)))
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
      feedbackSlot.replaceChildren(alertBox('error', t('sessionValidationError', {}, activeLang)));
      ttlValueInput.focus?.();
      return;
    }
    try {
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
      feedbackSlot.replaceChildren(alertBox('success', msg));
      showToast(msg, 'success');
      const freshSession = await probeSession().catch(() => null);
      if (freshSession) onSessionUpdated?.(freshSession);
    } catch (err) {
      if (isStale()) return;
      if (err.code === 'OWNER_REAUTH_REQUIRED') {
        showStepUpForSession(savePolicy);
      } else {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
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
