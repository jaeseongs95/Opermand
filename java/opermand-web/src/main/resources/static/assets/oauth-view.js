import {
  API_ERROR_CODE,
  DECISION_ACTION,
  OAUTH_CONTROL_MODE,
  OAUTH_KEY_STATE,
  OPERATION_STATE,
  UI_STATUS_STATE,
  apiRequest,
  createLinkedAbortController,
  isAbortError,
  probeSession,
  reauthWithToken,
} from './api.js';
import {
  ALERT_TONE,
  alertBox,
  createEmptyState,
  createLoadingState,
  el,
  isSafeHttpOrRelativeUrl,
  makeCopyButton,
  makePageHeader,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showErrorFeedback,
  showToast,
} from './dom.js';
import { formatTime, t } from './i18n.js';

export const OAUTH_TAB = Object.freeze({
  CONTROL: 'control',
  POLICY: 'policy',
  CLIENTS: 'clients',
  CONNECTIONS: 'connections',
  KEYS: 'keys',
});

function fieldRow(labelText, inputEl, hintText = '') {
  return el('label', { className: 'field' },
    el('span', { className: 'field-label', textContent: labelText }),
    inputEl,
    hintText ? el('small', { className: 'muted', textContent: hintText }) : null
  );
}

function keyStateToPillState(state) {
  if (state === OAUTH_KEY_STATE.ACTIVE) return UI_STATUS_STATE.ACTIVE;
  if (state === OAUTH_KEY_STATE.VERIFY_ONLY) return OPERATION_STATE.PENDING;
  return UI_STATUS_STATE.INACTIVE;
}

function showStepUpPrompt(ctx, retryFn, lockButtons = []) {
  return mountLiveStepUp(ctx.feedbackSlot, {
    session: ctx.session,
    onSessionUpdated: ctx.onSessionUpdated,
    probeSession,
    reauth: reauthWithToken,
    retryFn,
    lockButtons,
    isStale: ctx.isStale,
  });
}

async function runWithStepUp(ctx, btn, action, extraLockButtons = []) {
  const extras = (extraLockButtons || []).filter(extra => extra && extra !== btn);
  const lockSet = Array.from(new Set([btn, ...extras].filter(Boolean)));
  const executeAction = async () => {
    try {
      await action();
    } catch (err) {
      if (err?.status === 403 && err?.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
        await showStepUpPrompt(ctx, executeAction, lockSet);
        return;
      }
      showErrorFeedback(ctx.feedbackSlot, err?.message || t('requestFailed'));
    }
  };
  return runLocked(btn, async () => {
    const prevDisabled = extras.map(extra => extra.disabled);
    for (const extra of extras) {
      extra.disabled = true;
    }
    try {
      await executeAction();
    } finally {
      extras.forEach((extra, idx) => {
        if (extra.isConnected !== false) {
          extra.disabled = prevDisabled[idx];
        }
      });
    }
  });
}

function renderSecretBanner(ctx, secretSlot) {
  if (!ctx.pendingCreatedSecret) {
    secretSlot.replaceChildren();
    return;
  }
  const { clientSecret } = ctx.pendingCreatedSecret;
  const dismissBtn = el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t('closePanel'),
    onClick: () => {
      ctx.pendingCreatedSecret = null;
      secretSlot.replaceChildren();
    },
  });
  secretSlot.replaceChildren(
    alertBox(ALERT_TONE.WARN, `${t('oauthClientSecretOnce')} ${clientSecret}`),
    el('div', { className: 'actions inline-controls' }, makeCopyButton(() => clientSecret), dismissBtn)
  );
}

function buildConsentCard(ctx, consent) {
  const ownerInput = el('input', {
    type: 'text',
    value: consent.suggestedOwnerId || '',
    placeholder: 'oauth:client-name',
    className: 'env-control',
  });
  const isDcr = consent.registrationKind === 'DCR';
  const approveBtn = el('button', {
    type: 'button',
    className: 'btn oauth-consent-approve-btn',
    textContent: t('oauthConsentApproveHost', { host: consent.redirectHost || '' }),
  });
  const denyBtn = el('button', { type: 'button', className: 'btn secondary', textContent: t('oauthConsentDeny') });
  let deciding = false;

  const submitDecision = async (decision, triggerBtn, otherBtn) => {
    if (deciding) return;
    deciding = true;
    try {
      await runWithStepUp(ctx, triggerBtn, async () => {
        const body = decision === DECISION_ACTION.APPROVE
          ? { decision: DECISION_ACTION.APPROVE, consentId: consent.consentId, ownerId: ownerInput.value.trim() }
          : { decision: DECISION_ACTION.DENY, consentId: consent.consentId };
        let res;
        try {
          res = await apiRequest('/api/oauth/consent/current', { method: 'POST', body });
        } catch (err) {
          if (err?.status === 409 && err?.code === API_ERROR_CODE.OAUTH_CONSENT_CHANGED) {
            showToast(t('oauthConsentChanged'), ALERT_TONE.WARN);
            await ctx.loadAll();
            return;
          }
          throw err;
        }
        if (res?.redirectUrl) {
          if (!isSafeHttpOrRelativeUrl(res.redirectUrl)) {
            throw new Error(t('requestFailed'));
          }
          globalThis.location.assign(res.redirectUrl);
        } else {
          await ctx.loadAll();
        }
      }, [otherBtn]);
    } finally {
      deciding = false;
    }
  };

  approveBtn.addEventListener('click', () => void submitDecision(DECISION_ACTION.APPROVE, approveBtn, denyBtn));
  denyBtn.addEventListener('click', () => void submitDecision(DECISION_ACTION.DENY, denyBtn, approveBtn));

  return el('section', { className: 'card' },
    el('h2', { textContent: t('oauthConsentTitle') }),
    isDcr ? alertBox(ALERT_TONE.WARN, t('oauthConsentDcrWarn')) : null,
    el('p', { className: 'consent-redirect-host' },
      el('span', { textContent: `${t('oauthRedirectHost')}: ` }),
      el('strong', { className: 'consent-redirect-host-value', textContent: consent.redirectHost || '' })
    ),
    el('dl', { className: 'kv-list' },
      el('dt', { textContent: isDcr ? t('oauthConsentUnverifiedName') : t('oauthClientName') }),
      el('dd', { textContent: `${consent.clientName} (${consent.clientId})` }),
      el('dt', { textContent: t('oauthRedirectUri') }),
      el('dd', { textContent: consent.redirectUri }),
      el('dt', { textContent: t('oauthResourceUri') }),
      el('dd', { textContent: consent.resourceUri }),
      el('dt', { textContent: t('oauthScopes') }),
      el('dd', { textContent: (consent.scopes || []).join(' ') }),
      el('dt', { textContent: t('oauthOwnerIdLabel') }),
      el('dd', {}, ownerInput)
    ),
    el('div', { className: 'actions inline-controls' }, approveBtn, denyBtn)
  );
}

function makeBoundedNumberInput(minVal, maxVal, currentVal) {
  return el('input', {
    type: 'number',
    min: String(minVal),
    max: String(maxVal),
    value: String(currentVal),
  });
}

function buildPolicyForm(ctx, policy) {
  const b = policy.bounds || {};
  const accessInput = makeBoundedNumberInput(b.minAccessTokenTtlSeconds ?? 60, b.maxAccessTokenTtlSeconds ?? 86400, policy.accessTokenTtlSeconds);
  const refreshInput = makeBoundedNumberInput(b.minRefreshTokenTtlSeconds ?? 300, b.maxRefreshTokenTtlSeconds ?? 31536000, policy.refreshTokenTtlSeconds);
  const authCodeInput = makeBoundedNumberInput(b.minAuthCodeTtlSeconds ?? 30, b.maxAuthCodeTtlSeconds ?? 600, policy.authCodeTtlSeconds);
  const handoffInput = makeBoundedNumberInput(b.minHandoffTtlSeconds ?? 60, b.maxHandoffTtlSeconds ?? 900, policy.handoffTtlSeconds);
  const dcrSelect = el('select', {},
    el('option', { value: 'false', textContent: 'false' }),
    el('option', { value: 'true', textContent: 'true' })
  );
  dcrSelect.value = policy.dcrEnabled ? 'true' : 'false';
  const dcrMaxInput = makeBoundedNumberInput(b.minDcrMaxClients ?? 1, b.maxDcrMaxClients ?? 10000, policy.dcrMaxClients);
  const pruneInput = makeBoundedNumberInput(b.minPruneRetentionSeconds ?? 3600, b.maxPruneRetentionSeconds ?? 7776000, policy.pruneRetentionSeconds);
  const dcrHostsInput = el('input', {
    type: 'text',
    className: 'env-control',
    value: (policy.dcrRedirectHosts || []).join(', '),
    placeholder: 'app.example.com, client.example.org',
  });
  const saveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('oauthPolicySave') });

  const handleSubmit = ev => {
    ev.preventDefault();
    const accessTtl = Number.parseInt(accessInput.value, 10);
    const refreshTtl = Number.parseInt(refreshInput.value, 10);
    if (Number.isFinite(accessTtl) && Number.isFinite(refreshTtl) && accessTtl > refreshTtl) {
      showErrorFeedback(ctx.feedbackSlot, t('oauthPolicyAccessGtRefresh'));
      return;
    }
    void runWithStepUp(ctx, saveBtn, async () => {
      const updated = await apiRequest('/api/oauth/policy', {
        method: 'PUT',
        body: {
          accessTokenTtlSeconds: accessTtl,
          refreshTokenTtlSeconds: refreshTtl,
          authCodeTtlSeconds: Number.parseInt(authCodeInput.value, 10),
          handoffTtlSeconds: Number.parseInt(handoffInput.value, 10),
          dcrEnabled: dcrSelect.value === 'true',
          dcrMaxClients: Number.parseInt(dcrMaxInput.value, 10),
          pruneRetentionSeconds: Number.parseInt(pruneInput.value, 10),
          dcrRedirectHosts: dcrHostsInput.value.split(/[,\s]+/).map(h => h.trim()).filter(Boolean),
        },
      });
      showToast(updated?.persistedToEnv ? t('oauthPolicySavedEnv') : t('oauthPolicySavedMemory'), ALERT_TONE.SUCCESS);
      await ctx.loadAll();
    });
  };

  return el('form', { onSubmit: handleSubmit },
    el('div', { className: 'grid-two' },
      fieldRow(t('envKey_BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS_label'), accessInput, '60..86400s'),
      fieldRow(t('envKey_BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS_label'), refreshInput, '300..31536000s'),
      fieldRow(t('envKey_BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS_label'), authCodeInput, '30..600s'),
      fieldRow(t('envKey_BRIDGE_OAUTH_HANDOFF_TTL_SECONDS_label'), handoffInput, '60..900s'),
      fieldRow(t('envKey_BRIDGE_OAUTH_DCR_ENABLED_label'), dcrSelect, 'RFC 7591'),
      fieldRow(t('envKey_BRIDGE_OAUTH_DCR_MAX_CLIENTS_label'), dcrMaxInput, '1..10000'),
      fieldRow(t('envKey_BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS_label'), pruneInput, '3600..7776000s'),
      fieldRow(t('envKey_BRIDGE_OAUTH_DCR_REDIRECT_HOSTS_label'), dcrHostsInput, t('oauthDcrRedirectHostsHint'))
    ),
    el('div', { className: 'actions inline-controls' }, saveBtn)
  );
}

function buildStatusAndPolicyCard(ctx, policy) {
  return el('section', { className: 'card' },
    el('div', { className: 'section-header' },
      el('h2', { textContent: t('oauthPolicyTitle') }),
      el('div', { className: 'inline-controls' },
        makeStatusPill(
          policy.mcpOAuthEnabled ? UI_STATUS_STATE.ACTIVE : UI_STATUS_STATE.INACTIVE,
          `MCP OAuth: ${policy.mcpOAuthEnabled ? OAUTH_CONTROL_MODE.ON : OAUTH_CONTROL_MODE.OFF}`
        ),
        makeStatusPill(
          policy.adminOAuthEnabled ? UI_STATUS_STATE.ACTIVE : UI_STATUS_STATE.INACTIVE,
          `Admin OAuth: ${policy.adminOAuthEnabled ? OAUTH_CONTROL_MODE.ON : OAUTH_CONTROL_MODE.OFF}`
        )
      )
    ),
    el('p', { className: 'muted', textContent: t('oauthPolicyHint') }),
    buildPolicyForm(ctx, policy)
  );
}

const CONTROL_ERROR_KEYS = {
  [API_ERROR_CODE.OAUTH_FORCED_OFF]: 'oauthControlErrForcedOff',
  [API_ERROR_CODE.OAUTH_URLS_LOCKED]: 'oauthControlErrUrlsLocked',
  [API_ERROR_CODE.OAUTH_INVALID_URL]: 'oauthControlErrInvalidUrl',
  [API_ERROR_CODE.OAUTH_KEY_RING_UNAVAILABLE]: 'oauthControlErrKeyRing',
  [API_ERROR_CODE.OAUTH_SETTINGS_NOT_SAVED]: 'oauthControlErrNotSaved',
};

function modeToPillState(mode) {
  if (mode === OAUTH_CONTROL_MODE.ON) return UI_STATUS_STATE.ACTIVE;
  if (mode === OAUTH_CONTROL_MODE.OFF) return UI_STATUS_STATE.INACTIVE;
  return OPERATION_STATE.PENDING;
}

async function controlRequest(path, options) {
  try {
    return await apiRequest(path, options);
  } catch (err) {
    const key = (typeof err?.code === 'string' && Object.hasOwn(CONTROL_ERROR_KEYS, err.code))
      ? CONTROL_ERROR_KEYS[err.code]
      : null;
    if (key) {
      const mapped = new Error(t(key));
      mapped.status = err.status;
      mapped.code = err.code;
      throw mapped;
    }
    throw err;
  }
}

function capacityLine(labelKey, value, limit) {
  return el('p', {},
    `${t(labelKey)}: `,
    el('strong', { textContent: t('oauthCapacityValue', { value: String(value), limit: String(limit) }) })
  );
}

function buildModeButtons(ctx, control) {
  const buttons = [];
  const makeModeButton = (mode, labelKey, className) => {
    const disabled = control.mode === mode || (control.forceOff && mode !== OAUTH_CONTROL_MODE.OFF);
    const btn = el('button', {
      type: 'button',
      className,
      textContent: t(labelKey),
      'data-oauth-control-action': `mode-${mode}`,
      disabled,
    });
    btn.addEventListener('click', () => void runWithStepUp(ctx, btn, async () => {
      const res = await controlRequest('/api/oauth/control/mode', { method: 'PUT', body: { mode } });
      const savedKey = res?.persistedToEnv ? 'oauthControlSavedEnv' : 'oauthControlSavedMemory';
      showToast(t(savedKey, { mode: t(`oauthMode_${mode}`) }), ALERT_TONE.SUCCESS);
      await ctx.loadAll();
    }, buttons));
    buttons.push(btn);
    return btn;
  };
  makeModeButton(OAUTH_CONTROL_MODE.ON, 'oauthControlTurnOn', 'btn');
  makeModeButton(OAUTH_CONTROL_MODE.PAUSED, 'oauthControlPause', 'btn secondary');
  makeModeButton(OAUTH_CONTROL_MODE.OFF, 'oauthControlTurnOff', 'btn danger');
  return buttons;
}

function buildUrlForm(ctx, control) {
  const makeUrlInput = value => el('input', {
    type: 'url',
    className: 'env-control',
    value: value || '',
    placeholder: 'https://',
    disabled: !control.urlsEditable,
  });
  const publicInput = makeUrlInput(control.publicUrl);
  const authInput = makeUrlInput(control.authorizationUrl);
  const resourceInput = makeUrlInput(control.adminMcpResourceUrl);
  const saveBtn = el('button', {
    type: 'submit',
    className: 'btn secondary',
    textContent: t('oauthControlSaveUrls'),
    'data-oauth-control-action': 'save-urls',
    disabled: !control.urlsEditable,
  });
  const handleSubmit = ev => {
    ev.preventDefault();
    if (!control.urlsEditable) return;
    void runWithStepUp(ctx, saveBtn, async () => {
      const res = await controlRequest('/api/oauth/control/urls', {
        method: 'PUT',
        body: {
          publicUrl: publicInput.value.trim(),
          authorizationUrl: authInput.value.trim(),
          adminMcpResourceUrl: resourceInput.value.trim(),
        },
      });
      showToast(res?.persistedToEnv ? t('oauthControlUrlsSavedEnv') : t('oauthControlUrlsSavedMemory'), ALERT_TONE.SUCCESS);
      await ctx.loadAll();
    });
  };
  return el('form', { onSubmit: handleSubmit, 'data-oauth-control': 'urls' },
    el('p', { className: 'muted', textContent: control.urlsEditable ? t('oauthControlUrlsHint') : t('oauthControlUrlsLockedHint') }),
    el('div', { className: 'grid-two' },
      fieldRow(t('oauthControlPublicUrl'), publicInput, 'BRIDGE_OAUTH_PUBLIC_URL'),
      fieldRow(t('oauthControlAuthorizationUrl'), authInput, 'BRIDGE_OAUTH_AUTHORIZATION_URL'),
      fieldRow(t('oauthControlResourceUrl'), resourceInput, 'BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL')
    ),
    el('div', { className: 'actions inline-controls' }, saveBtn)
  );
}

function buildCapacitySection(ctx, control) {
  const cap = control.capacity || {};
  const clearBtn = el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t('oauthControlClearPending'),
    'data-oauth-control-action': 'clear-pending',
    disabled: !cap.pendingConsents,
  });
  clearBtn.addEventListener('click', () => void runWithStepUp(ctx, clearBtn, async () => {
    const res = await controlRequest('/api/oauth/control/pending-consents/clear', { method: 'POST' });
    showToast(t('oauthControlPendingCleared', { count: String(res?.clearedConsents ?? 0) }), ALERT_TONE.SUCCESS);
    await ctx.loadAll();
  }));
  const cleanupBtn = el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t('oauthControlCleanupDcr'),
    'data-oauth-control-action': 'cleanup-dcr',
    disabled: !cap.dcrClients,
  });
  cleanupBtn.addEventListener('click', () => void runWithStepUp(ctx, cleanupBtn, async () => {
    const res = await controlRequest('/api/oauth/control/dcr-clients/cleanup', { method: 'POST' });
    showToast(t('oauthControlDcrCleaned', { count: String(res?.revokedClients ?? 0) }), ALERT_TONE.SUCCESS);
    await ctx.loadAll();
  }));
  return el('div', { 'data-oauth-control': 'capacity' },
    el('h3', { textContent: t('oauthControlCapacityTitle') }),
    capacityLine('oauthCapacityPending', cap.pendingConsents ?? 0, cap.pendingConsentLimit ?? 0),
    el('p', { className: 'muted', textContent: t('oauthCapacityPendingHint', { perClient: String(cap.pendingConsentPerClientLimit ?? 0) }) }),
    capacityLine('oauthCapacityDcr', cap.dcrClients ?? 0, cap.dcrClientLimit ?? 0),
    el('p', { className: 'muted', textContent: t('oauthCapacityDcrHint') }),
    el('div', { className: 'actions inline-controls' }, clearBtn, cleanupBtn)
  );
}

function buildRevokeAllSection(ctx, control) {
  const reasonInput = el('input', {
    type: 'text',
    className: 'env-control',
    maxlength: 200,
    placeholder: t('oauthControlRevokeAllReasonPlaceholder'),
  });
  const revokeBtn = el('button', {
    type: 'button',
    className: 'btn danger',
    textContent: t('oauthControlRevokeAll'),
    'data-oauth-control-action': 'revoke-all',
  });
  revokeBtn.addEventListener('click', () => {
    const reason = reasonInput.value.trim();
    if (!reason) {
      showErrorFeedback(ctx.feedbackSlot, t('oauthControlRevokeAllReasonRequired'));
      return;
    }
    void runWithStepUp(ctx, revokeBtn, async () => {
      const res = await controlRequest('/api/oauth/control/revoke-all', { method: 'POST', body: { reason } });
      showToast(t('oauthControlRevokedAll', { count: String(res?.revokedConnections ?? 0) }), ALERT_TONE.SUCCESS);
      reasonInput.value = '';
      await ctx.loadAll();
    });
  });
  const connections = control.capacity?.activeConnections ?? 0;
  return el('div', { 'data-oauth-control': 'revoke-all' },
    el('h3', { textContent: t('oauthControlRevokeAllTitle') }),
    el('p', { className: 'muted', textContent: t('oauthControlRevokeAllHint', { count: String(connections) }) }),
    fieldRow(t('oauthControlRevokeAllReason'), reasonInput),
    el('div', { className: 'actions inline-controls' }, revokeBtn)
  );
}

function buildControlCard(ctx, control) {
  const notices = [];
  if (control.forceOff) notices.push(alertBox(ALERT_TONE.WARN, t('oauthControlForceOffNotice')));
  if (control.mode === OAUTH_CONTROL_MODE.MIXED) notices.push(alertBox(ALERT_TONE.INFO, t('oauthControlMixedNotice')));
  if (control.mode === OAUTH_CONTROL_MODE.PAUSED) notices.push(alertBox(ALERT_TONE.INFO, t('oauthControlPausedNotice')));
  if (!control.persistenceAvailable) notices.push(alertBox(ALERT_TONE.INFO, t('oauthControlMemoryOnlyNotice')));
  if (!control.keyDirectoryConfigured) notices.push(alertBox(ALERT_TONE.WARN, t('oauthControlNoKeyDirNotice')));
  return el('section', { className: 'card', 'data-oauth-section': 'control' },
    el('div', { className: 'section-header' },
      el('h2', { textContent: t('oauthControlTitle') }),
      makeStatusPill(modeToPillState(control.mode), t(`oauthMode_${control.mode}`))
    ),
    el('p', { className: 'muted', textContent: t('oauthControlHint') }),
    ...notices,
    el('div', { className: 'actions inline-controls', 'data-oauth-control': 'mode' }, ...buildModeButtons(ctx, control)),
    buildUrlForm(ctx, control),
    buildCapacitySection(ctx, control),
    buildRevokeAllSection(ctx, control)
  );
}

function buildClientRow(ctx, client) {
  const revoked = Boolean(client.revokedAt);
  const revokeBtn = el('button', {
    type: 'button',
    className: 'btn danger small',
    textContent: t('oauthRevoke'),
    disabled: revoked,
    onClick: () => void runWithStepUp(ctx, revokeBtn, async () => {
      await apiRequest(`/api/oauth/clients/${encodeURIComponent(client.clientId)}/revoke`, { method: 'POST' });
      showToast(t('oauthClientRevoked'), ALERT_TONE.SUCCESS);
      await ctx.loadAll();
    }),
  });
  return el('tr', {},
    el('td', { 'data-label': t('oauthClientName'), textContent: client.clientName }),
    el('td', { 'data-label': 'client_id' }, el('code', { textContent: client.clientId })),
    el('td', { 'data-label': t('oauthKind'), textContent: `${client.registrationKind} / ${client.tokenEndpointAuthMethod}` }),
    el('td', { 'data-label': t('status') }, makeStatusPill(revoked ? UI_STATUS_STATE.REVOKED : UI_STATUS_STATE.ACTIVE, revoked ? t('revoked') : t('active'))),
    el('td', { 'data-label': t('actions'), className: 'cell-action' }, revoked ? el('span', { className: 'muted', textContent: '—' }) : revokeBtn)
  );
}

function buildClientCreateForm(ctx) {
  const nameInput = el('input', { type: 'text', placeholder: 'My Remote MCP Client', required: true });
  const redirectInput = el('input', {
    type: 'text',
    placeholder: 'https://client.example/callback, http://127.0.0.1/callback',
    required: true,
  });
  const authSelect = el('select', {},
    el('option', { value: 'none', textContent: 'none (Public + PKCE)' }),
    el('option', { value: 'client_secret_post', textContent: 'client_secret_post' }),
    el('option', { value: 'client_secret_basic', textContent: 'client_secret_basic' })
  );
  const addBtn = el('button', { type: 'submit', className: 'btn', textContent: t('oauthClientRegisterBtn') });

  return el('form', {
    onSubmit: ev => {
      ev.preventDefault();
      void runWithStepUp(ctx, addBtn, async () => {
        const created = await apiRequest('/api/oauth/clients', {
          method: 'POST',
          body: {
            clientName: nameInput.value.trim(),
            redirectUris: redirectInput.value.split(',').map(v => v.trim()).filter(Boolean),
            tokenEndpointAuthMethod: authSelect.value,
          },
        });
        nameInput.value = '';
        redirectInput.value = '';
        showToast(t('oauthClientCreated'), ALERT_TONE.SUCCESS);
        ctx.pendingCreatedSecret = created?.clientSecret ? { clientSecret: created.clientSecret } : null;
        await ctx.loadAll();
      });
    },
  },
  el('div', { className: 'grid-two' },
    fieldRow(t('oauthClientName'), nameInput),
    fieldRow(t('oauthRedirectUris'), redirectInput),
    fieldRow(t('oauthAuthMethod'), authSelect)
  ),
  el('div', { className: 'actions inline-controls' }, addBtn)
  );
}

function buildClientsCard(ctx, clients) {
  const secretSlot = el('div', { className: 'oauth-client-secret-slot' });
  renderSecretBanner(ctx, secretSlot);
  const listEl = clients.length === 0
    ? createEmptyState({ title: t('oauthClientsEmpty') })
    : el('div', { className: 'table-wrap' },
      el('table', { className: 'data-table responsive-table' },
        el('thead', {},
          el('tr', {},
            el('th', { textContent: t('oauthClientName') }),
            el('th', { textContent: 'client_id' }),
            el('th', { textContent: t('oauthKind') }),
            el('th', { textContent: t('status') }),
            el('th', { textContent: t('actions') })
          )
        ),
        el('tbody', {}, ...clients.map(c => buildClientRow(ctx, c)))
      )
    );

  return el('section', { className: 'card' },
    el('h2', { textContent: t('oauthClientsTitle') }),
    secretSlot,
    buildClientCreateForm(ctx),
    listEl
  );
}

function buildConnectionRow(ctx, conn) {
  const revokeBtn = el('button', {
    type: 'button',
    className: 'btn danger small',
    textContent: t('oauthRevoke'),
    onClick: () => void runWithStepUp(ctx, revokeBtn, async () => {
      await apiRequest(`/api/oauth/connections/${encodeURIComponent(conn.familyId)}/revoke`, { method: 'POST' });
      showToast(t('oauthConnectionRevoked'), ALERT_TONE.SUCCESS);
      await ctx.loadAll();
    }),
  });
  return el('tr', {},
    el('td', { 'data-label': 'owner_id' }, el('code', { textContent: conn.ownerId })),
    el('td', { 'data-label': 'client_id' }, el('code', { textContent: conn.clientId })),
    el('td', { 'data-label': t('oauthScopes'), textContent: conn.grantedScopes }),
    el('td', { 'data-label': t('expiresAt'), textContent: formatTime(conn.expiresAt) }),
    el('td', { 'data-label': t('actions'), className: 'cell-action' }, revokeBtn)
  );
}

function buildConnectionsCard(ctx, connections) {
  const listEl = connections.length === 0
    ? createEmptyState({ title: t('oauthConnectionsEmpty') })
    : el('div', { className: 'table-wrap' },
      el('table', { className: 'data-table responsive-table' },
        el('thead', {},
          el('tr', {},
            el('th', { textContent: 'owner_id' }),
            el('th', { textContent: 'client_id' }),
            el('th', { textContent: t('oauthScopes') }),
            el('th', { textContent: t('expiresAt') }),
            el('th', { textContent: t('actions') })
          )
        ),
        el('tbody', {}, ...connections.map(conn => buildConnectionRow(ctx, conn)))
      )
    );

  return el('section', { className: 'card' },
    el('h2', { textContent: t('oauthConnectionsTitle') }),
    listEl
  );
}

function buildKeyActions(ctx, key) {
  const actions = [];
  if (key.state === OAUTH_KEY_STATE.ACTIVE) {
    const retireBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('oauthKeyRetire'),
      onClick: () => void runWithStepUp(ctx, retireBtn, async () => {
        await apiRequest(`/api/oauth/keys/${encodeURIComponent(key.keyId)}/retire`, { method: 'POST' });
        showToast(t('oauthKeyRotated'), ALERT_TONE.SUCCESS);
        await ctx.loadAll();
      }),
    });
    actions.push(retireBtn);
  }
  if (key.state !== OAUTH_KEY_STATE.RETIRED) {
    const forceBtn = el('button', {
      type: 'button',
      className: 'btn danger small',
      textContent: t('oauthKeyForceRetire'),
      onClick: () => void runWithStepUp(ctx, forceBtn, async () => {
        await apiRequest(`/api/oauth/keys/${encodeURIComponent(key.keyId)}/force-retire`, { method: 'POST' });
        showToast(t('oauthKeyForceRetired'), ALERT_TONE.SUCCESS);
        await ctx.loadAll();
      }),
    });
    actions.push(forceBtn);
  }
  return actions.length ? actions : [el('span', { className: 'muted', textContent: '—' })];
}

function buildKeysCard(ctx, keys) {
  const listEl = keys.length === 0
    ? createEmptyState({ title: t('oauthKeysEmpty') })
    : el('div', { className: 'table-wrap' },
      el('table', { className: 'data-table responsive-table' },
        el('thead', {},
          el('tr', {},
            el('th', { textContent: 'kid' }),
            el('th', { textContent: t('status') }),
            el('th', { textContent: t('createdAt') }),
            el('th', { textContent: t('actions') })
          )
        ),
        el('tbody', {},
          ...keys.map(k => el('tr', {},
            el('td', { 'data-label': 'kid' }, el('code', { textContent: k.keyId })),
            el('td', { 'data-label': t('status') }, makeStatusPill(keyStateToPillState(k.state), k.state)),
            el('td', { 'data-label': t('createdAt'), textContent: formatTime(k.createdAt) }),
            el('td', { 'data-label': t('actions'), className: 'cell-action cell-action-multi' },
              el('div', { className: 'actions inline-controls' }, ...buildKeyActions(ctx, k))
            )
          ))
        )
      )
    );

  return el('section', { className: 'card' },
    el('h2', { textContent: t('oauthKeysTitle') }),
    listEl
  );
}

async function fetchAdminSections(ctx, policy, reqSignal) {
  if (!policy.adminOAuthEnabled) {
    return {
      consentCard: null,
      disabledCard: el('section', { className: 'card', 'data-oauth-section': 'disabled' }, alertBox(ALERT_TONE.INFO, t('oauthDisabledNotice'))),
      sections: [],
    };
  }
  let consentError = null;
  const [consent, clientsRes, connectionsRes, keysRes] = await Promise.all([
    apiRequest('/api/oauth/consent/current', { signal: reqSignal }).catch(err => {
      if (isAbortError(err)) throw err;
      console.warn?.('Failed to load pending OAuth consent:', err);
      consentError = err;
      return { pending: false };
    }),
    apiRequest('/api/oauth/clients', { signal: reqSignal }),
    apiRequest('/api/oauth/connections', { signal: reqSignal }),
    apiRequest('/api/oauth/keys', { signal: reqSignal }),
  ]);
  if (ctx.isStale() || reqSignal.aborted) return null;
  let consentCard = null;
  if (consentError) {
    consentCard = el('section', { className: 'card', 'data-oauth-section': 'consent-error' },
      alertBox(ALERT_TONE.ERROR, consentError?.message || t('oauthConsentLoadError'))
    );
  } else if (consent?.pending) {
    consentCard = buildConsentCard(ctx, consent);
    consentCard.setAttribute?.('data-oauth-section', 'consent');
  }
  return {
    consentCard,
    sections: [
      { key: OAUTH_TAB.CLIENTS, label: t('oauthTabClients'), panel: buildClientsCard(ctx, clientsRes?.clients || []) },
      { key: OAUTH_TAB.CONNECTIONS, label: t('oauthTabConnections'), panel: buildConnectionsCard(ctx, connectionsRes?.connections || []) },
      { key: OAUTH_TAB.KEYS, label: t('oauthTabKeys'), panel: buildKeysCard(ctx, keysRes?.keys || []) },
    ],
  };
}

const OAUTH_TAB_KEYS = Object.freeze(Object.values(OAUTH_TAB));

function normalizeOAuthTab(value) {
  return OAUTH_TAB_KEYS.includes(value) ? value : null;
}

function buildOAuthTabs(ctx, tabSpecs) {
  const validTabs = new Set(tabSpecs.map(spec => spec.key));
  if (!validTabs.has(ctx.activeTab)) {
    ctx.activeTab = tabSpecs[0].key;
  }
  const tabButtons = new Map();

  function selectTab(nextKey, { focusTab = false } = {}) {
    ctx.activeTab = nextKey;
    for (const spec of tabSpecs) {
      const selected = spec.key === nextKey;
      const btn = tabButtons.get(spec.key);
      if (btn) {
        btn.setAttribute('aria-selected', String(selected));
        btn.tabIndex = selected ? 0 : -1;
        if (selected && focusTab) {
          btn.focus();
        }
      }
      spec.panel.hidden = !selected;
    }
  }

  for (const spec of tabSpecs) {
    spec.panel.setAttribute('role', 'tabpanel');
    spec.panel.setAttribute('id', `oauth-panel-${spec.key}`);
    spec.panel.setAttribute('aria-labelledby', `oauth-tab-${spec.key}`);
  }

  const tablist = el('div', {
    className: 'servers-tablist',
    role: 'tablist',
    'aria-label': t('oauthTitle'),
  }, ...tabSpecs.map((spec, idx) => {
    const btn = el('button', {
      type: 'button',
      role: 'tab',
      className: 'tab-btn',
      id: `oauth-tab-${spec.key}`,
      'aria-controls': `oauth-panel-${spec.key}`,
      textContent: spec.label,
      onClick: () => selectTab(spec.key),
      onKeydown: ev => {
        let nextIdx = null;
        if (ev.key === 'ArrowRight') nextIdx = (idx + 1) % tabSpecs.length;
        else if (ev.key === 'ArrowLeft') nextIdx = (idx - 1 + tabSpecs.length) % tabSpecs.length;
        else if (ev.key === 'Home') nextIdx = 0;
        else if (ev.key === 'End') nextIdx = tabSpecs.length - 1;
        if (nextIdx !== null) {
          ev.preventDefault();
          selectTab(tabSpecs[nextIdx].key, { focusTab: true });
        }
      },
    });
    tabButtons.set(spec.key, btn);
    return btn;
  }));

  selectTab(ctx.activeTab);
  return tablist;
}

function assembleOrderedSections(ctx, policy, control, fetched) {
  const statusCard = buildStatusAndPolicyCard(ctx, policy);
  statusCard.setAttribute?.('data-oauth-section', 'status');
  const tabSpecs = [];
  if (control) {
    tabSpecs.push({ key: OAUTH_TAB.CONTROL, label: t('oauthTabControl'), panel: buildControlCard(ctx, control) });
  }
  tabSpecs.push({ key: OAUTH_TAB.POLICY, label: t('oauthTabPolicy'), panel: statusCard });
  tabSpecs.push(...fetched.sections);
  const tablist = buildOAuthTabs(ctx, tabSpecs);
  // A pending consent request and the "admin OAuth is off" notice stay above
  // the tabs so they are visible whichever tab is open.
  const above = [fetched.consentCard, fetched.disabledCard].filter(Boolean);
  return [...above, tablist, ...tabSpecs.map(spec => spec.panel)];
}

async function loadOAuthViewData(ctx, routeSignal) {
  ctx.loadAbort?.controller.abort();
  ctx.loadAbort?.dispose?.();
  const currentLoad = createLinkedAbortController(routeSignal);
  ctx.loadAbort = currentLoad;
  const reqSignal = currentLoad.signal;
  ctx.contentSlot.replaceChildren(el('section', { className: 'card' }, createLoadingState()));
  try {
    const [policy, control] = await Promise.all([
      apiRequest('/api/oauth/policy', { signal: reqSignal }),
      apiRequest('/api/oauth/control', { signal: reqSignal }),
    ]);
    if (ctx.isStale() || reqSignal.aborted) return;
    const fetched = await fetchAdminSections(ctx, policy, reqSignal);
    if (!fetched) return;
    ctx.contentSlot.replaceChildren(...assembleOrderedSections(ctx, policy, control, fetched));
  } catch (err) {
    if (isAbortError(err) || ctx.isStale()) return;
    ctx.contentSlot.replaceChildren(
      el('section', { className: 'card' }, alertBox(ALERT_TONE.ERROR, err?.message || t('requestFailed')))
    );
  } finally {
    currentLoad.dispose?.();
    if (ctx.loadAbort === currentLoad) {
      ctx.loadAbort = null;
    }
  }
}

/**
 * @param {any} root
 * @param {{
 *   registerCleanup?: (fn: () => void) => void,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   initialTab?: string | null,
 * }} [options]
 */
export async function renderOAuthView(
  root,
  {
    registerCleanup,
    isStale = () => false,
    signal = undefined,
    session = null,
    onSessionUpdated = null,
    initialTab = null,
  } = {}
) {
  const feedbackSlot = el('div', { className: 'card-feedback' });
  const contentSlot = el('div', {}, createLoadingState());
  const ctx = {
    feedbackSlot,
    contentSlot,
    isStale,
    session,
    onSessionUpdated,
    loadAbort: null,
    pendingCreatedSecret: null,
    activeTab: normalizeOAuthTab(initialTab) || OAUTH_TAB.CONTROL,
    loadAll: null,
  };
  ctx.loadAll = () => loadOAuthViewData(ctx, signal);

  registerCleanup?.(() => {
    ctx.loadAbort?.controller.abort();
    ctx.loadAbort?.dispose?.();
    ctx.loadAbort = null;
    ctx.pendingCreatedSecret = null;
  });

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({ title: t('oauthTitle'), subtitle: t('oauthSubtitle') }),
      feedbackSlot
    ),
    contentSlot
  );

  await ctx.loadAll();
}
