import { apiRequest, createLinkedAbortController, isAbortError, probeSession, reauthWithToken } from './api.js';
import {
  alertBox,
  createEmptyState,
  createLoadingState,
  el,
  makeCopyButton,
  makePageHeader,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showErrorFeedback,
  showToast,
} from './dom.js';
import { formatTime, t } from './i18n.js';

function fieldRow(labelText, inputEl, hintText = '') {
  return el('label', { className: 'field' },
    el('span', { className: 'field-label', textContent: labelText }),
    inputEl,
    hintText ? el('small', { className: 'muted', textContent: hintText }) : null
  );
}

function keyStateToPillState(state) {
  if (state === 'ACTIVE') return 'active';
  if (state === 'VERIFY_ONLY') return 'pending';
  return 'inactive';
}

function setExtraDisabled(buttons, primaryBtn, disabled) {
  for (const extra of buttons) {
    if (extra && extra !== primaryBtn) {
      extra.disabled = disabled;
    }
  }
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
  const lockSet = Array.from(new Set([btn, ...extraLockButtons].filter(Boolean)));
  const executeAction = async () => {
    try {
      await action();
    } catch (err) {
      if (err?.status === 403 && err?.code === 'OWNER_REAUTH_REQUIRED') {
        await showStepUpPrompt(ctx, executeAction, lockSet);
        return;
      }
      showErrorFeedback(ctx.feedbackSlot, err?.message || t('requestFailed'));
    }
  };
  return runLocked(btn, async () => {
    setExtraDisabled(extraLockButtons, btn, true);
    try {
      await executeAction();
    } finally {
      setExtraDisabled(extraLockButtons, btn, false);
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
    alertBox('warn', `${t('oauthClientSecretOnce')} ${clientSecret}`),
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
    className: 'btn',
    textContent: t('oauthConsentApproveHost', { host: consent.redirectHost || '' }),
  });
  const denyBtn = el('button', { type: 'button', className: 'btn secondary', textContent: t('oauthConsentDeny') });
  let deciding = false;

  const submitDecision = async (decision, triggerBtn, otherBtn) => {
    if (deciding) return;
    deciding = true;
    try {
      await runWithStepUp(ctx, triggerBtn, async () => {
        const body = decision === 'approve'
          ? { decision: 'approve', consentId: consent.consentId, ownerId: ownerInput.value.trim() }
          : { decision: 'deny', consentId: consent.consentId };
        let res;
        try {
          res = await apiRequest('/api/oauth/consent/current', { method: 'POST', body });
        } catch (err) {
          if (err?.status === 409 && err?.code === 'OAUTH_CONSENT_CHANGED') {
            showToast(t('oauthConsentChanged'), 'warn');
            await ctx.loadAll();
            return;
          }
          throw err;
        }
        if (res?.redirectUrl) {
          globalThis.location.assign(res.redirectUrl);
        } else {
          await ctx.loadAll();
        }
      }, [otherBtn]);
    } finally {
      deciding = false;
    }
  };

  approveBtn.addEventListener('click', () => void submitDecision('approve', approveBtn, denyBtn));
  denyBtn.addEventListener('click', () => void submitDecision('deny', denyBtn, approveBtn));

  return el('section', { className: 'card' },
    el('h2', { textContent: t('oauthConsentTitle') }),
    isDcr ? alertBox('warn', t('oauthConsentDcrWarn')) : null,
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
      showToast(updated?.persistedToEnv ? t('oauthPolicySavedEnv') : t('oauthPolicySavedMemory'), 'ok');
      await ctx.loadAll();
    });
  };

  return el('form', { onSubmit: handleSubmit },
    el('div', { className: 'form-grid' },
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
    el('div', { className: 'card-header' },
      el('h2', { textContent: t('oauthPolicyTitle') }),
      el('div', { className: 'inline-controls' },
        makeStatusPill(policy.mcpOAuthEnabled ? 'active' : 'inactive', `MCP OAuth: ${policy.mcpOAuthEnabled ? 'ON' : 'OFF'}`),
        makeStatusPill(policy.adminOAuthEnabled ? 'active' : 'inactive', `Admin OAuth: ${policy.adminOAuthEnabled ? 'ON' : 'OFF'}`)
      )
    ),
    el('p', { className: 'muted', textContent: t('oauthPolicyHint') }),
    buildPolicyForm(ctx, policy)
  );
}

function buildClientRow(ctx, client) {
  const revoked = Boolean(client.revokedAt);
  const revokeBtn = el('button', {
    type: 'button',
    className: 'btn danger small',
    textContent: t('revoke'),
    disabled: revoked,
    onClick: () => void runWithStepUp(ctx, revokeBtn, async () => {
      await apiRequest(`/api/oauth/clients/${encodeURIComponent(client.clientId)}/revoke`, { method: 'POST' });
      showToast(t('oauthClientRevoked'), 'ok');
      await ctx.loadAll();
    }),
  });
  return el('tr', {},
    el('td', { textContent: client.clientName }),
    el('td', {}, el('code', { textContent: client.clientId })),
    el('td', { textContent: `${client.registrationKind} / ${client.tokenEndpointAuthMethod}` }),
    el('td', {}, makeStatusPill(revoked ? 'revoked' : 'active', revoked ? t('revoked') : t('active'))),
    el('td', {}, revoked ? el('span', { className: 'muted', textContent: '—' }) : revokeBtn)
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
        showToast(t('oauthClientCreated'), 'ok');
        ctx.pendingCreatedSecret = created?.clientSecret ? { clientSecret: created.clientSecret } : null;
        await ctx.loadAll();
      });
    },
  },
  el('div', { className: 'form-grid' },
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
    : el('table', { className: 'data-table' },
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
    textContent: t('revoke'),
    onClick: () => void runWithStepUp(ctx, revokeBtn, async () => {
      await apiRequest(`/api/oauth/connections/${encodeURIComponent(conn.familyId)}/revoke`, { method: 'POST' });
      showToast(t('oauthConnectionRevoked'), 'ok');
      await ctx.loadAll();
    }),
  });
  return el('tr', {},
    el('td', {}, el('code', { textContent: conn.ownerId })),
    el('td', {}, el('code', { textContent: conn.clientId })),
    el('td', { textContent: conn.grantedScopes }),
    el('td', { textContent: formatTime(conn.expiresAt) }),
    el('td', {}, revokeBtn)
  );
}

function buildConnectionsCard(ctx, connections) {
  const listEl = connections.length === 0
    ? createEmptyState({ title: t('oauthConnectionsEmpty') })
    : el('table', { className: 'data-table' },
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
    );

  return el('section', { className: 'card' },
    el('h2', { textContent: t('oauthConnectionsTitle') }),
    listEl
  );
}

function buildKeyActions(ctx, key) {
  const actions = [];
  if (key.state === 'ACTIVE') {
    const retireBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('oauthKeyRetire'),
      onClick: () => void runWithStepUp(ctx, retireBtn, async () => {
        await apiRequest(`/api/oauth/keys/${encodeURIComponent(key.keyId)}/retire`, { method: 'POST' });
        showToast(t('oauthKeyRotated'), 'ok');
        await ctx.loadAll();
      }),
    });
    actions.push(retireBtn);
  }
  if (key.state !== 'RETIRED') {
    const forceBtn = el('button', {
      type: 'button',
      className: 'btn danger small',
      textContent: t('oauthKeyForceRetire'),
      onClick: () => void runWithStepUp(ctx, forceBtn, async () => {
        await apiRequest(`/api/oauth/keys/${encodeURIComponent(key.keyId)}/force-retire`, { method: 'POST' });
        showToast(t('oauthKeyForceRetired'), 'ok');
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
    : el('table', { className: 'data-table' },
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
          el('td', {}, el('code', { textContent: k.keyId })),
          el('td', {}, makeStatusPill(keyStateToPillState(k.state), k.state)),
          el('td', { textContent: formatTime(k.createdAt) }),
          el('td', { className: 'inline-controls' }, ...buildKeyActions(ctx, k))
        ))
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
      sections: [el('section', { className: 'card', 'data-oauth-section': 'disabled' }, alertBox('info', t('oauthDisabledNotice')))],
    };
  }
  const [consent, clientsRes, connectionsRes, keysRes] = await Promise.all([
    apiRequest('/api/oauth/consent/current', { signal: reqSignal }).catch(() => ({ pending: false })),
    apiRequest('/api/oauth/clients', { signal: reqSignal }),
    apiRequest('/api/oauth/connections', { signal: reqSignal }),
    apiRequest('/api/oauth/keys', { signal: reqSignal }),
  ]);
  if (ctx.isStale() || reqSignal.aborted) return null;
  const consentCard = consent?.pending ? buildConsentCard(ctx, consent) : null;
  if (consentCard) consentCard.setAttribute?.('data-oauth-section', 'consent');
  return {
    consentCard,
    sections: [
      buildClientsCard(ctx, clientsRes?.clients || []),
      buildConnectionsCard(ctx, connectionsRes?.connections || []),
      buildKeysCard(ctx, keysRes?.keys || []),
    ],
  };
}

function assembleOrderedSections(ctx, policy, fetched) {
  const statusCard = buildStatusAndPolicyCard(ctx, policy);
  statusCard.setAttribute?.('data-oauth-section', 'status');
  if (fetched.consentCard) {
    return [fetched.consentCard, statusCard, ...fetched.sections];
  }
  return [statusCard, ...fetched.sections];
}

async function loadOAuthViewData(ctx, routeSignal) {
  ctx.loadAbort?.controller.abort();
  ctx.loadAbort?.dispose?.();
  const currentLoad = createLinkedAbortController(routeSignal);
  ctx.loadAbort = currentLoad;
  const reqSignal = currentLoad.signal;
  ctx.contentSlot.replaceChildren(el('section', { className: 'card' }, createLoadingState()));
  try {
    const policy = await apiRequest('/api/oauth/policy', { signal: reqSignal });
    if (ctx.isStale() || reqSignal.aborted) return;
    const fetched = await fetchAdminSections(ctx, policy, reqSignal);
    if (!fetched) return;
    ctx.contentSlot.replaceChildren(...assembleOrderedSections(ctx, policy, fetched));
  } catch (err) {
    if (isAbortError(err) || ctx.isStale()) return;
    ctx.contentSlot.replaceChildren(
      el('section', { className: 'card' }, alertBox('error', err?.message || t('requestFailed')))
    );
  } finally {
    currentLoad.dispose?.();
    if (ctx.loadAbort === currentLoad) {
      ctx.loadAbort = null;
    }
  }
}

export async function renderOAuthView(
  root,
  { registerCleanup, isStale = () => false, signal = undefined, session = null, onSessionUpdated = null } = {}
) {
  const feedbackSlot = el('div', { 'aria-live': 'polite' });
  const contentSlot = el('div', {}, createLoadingState());
  const ctx = {
    feedbackSlot,
    contentSlot,
    isStale,
    session,
    onSessionUpdated,
    loadAbort: null,
    pendingCreatedSecret: null,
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
