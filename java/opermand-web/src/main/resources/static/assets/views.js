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

export async function renderWorkView(root, { onRefreshBanner }) {
  const statusSlot = el('div');
  const targetSelect = el('select', { id: 'work-target-filter', 'aria-label': t('targetsTitle') }, el('option', { value: '', textContent: t('allTargets') }));
  const metricsSlot = el('div', { className: 'metrics-row' });
  const pendingSlot = el('div');
  const requestsSlot = el('div');
  const detailSlot = el('div');
  const refreshBtn = el('button', { type: 'button', className: 'btn secondary', textContent: t('refresh') });

  refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, load));

  const headerCard = el('section', { className: 'card' },
    el('div', { className: 'row' },
      el('h1', { textContent: t('workTitle') }),
      el('div', { className: 'actions' }, targetSelect, refreshBtn)
    ),
    statusSlot,
    metricsSlot
  );

  const columns = el('div', { className: 'grid-two' },
    el('section', { className: 'card' }, el('h2', { textContent: t('pendingTitle') }), pendingSlot),
    el('section', { className: 'card' }, el('h2', { textContent: t('requestsTitle') }), requestsSlot)
  );

  root.replaceChildren(headerCard, columns, detailSlot);

  async function load() {
    statusSlot.replaceChildren();
    try {
      const selectedTarget = targetSelect.value;
      const query = selectedTarget ? `?target=${encodeURIComponent(selectedTarget)}` : '';
      const [targetsData, metrics, pending, requests] = await Promise.all([
        apiRequest('/api/targets'),
        apiRequest(`/api/automation-metrics${query}`),
        apiRequest(`/api/pending${query}`),
        apiRequest(`/api/requests${query}`),
      ]);

      const previous = targetSelect.value;
      targetSelect.replaceChildren(el('option', { value: '', textContent: t('allTargets') }));
      for (const tgt of targetsData?.targets ?? []) {
        targetSelect.append(el('option', { value: tgt.id, textContent: `${tgt.displayName || tgt.id} (${tgt.id})` }));
      }
      targetSelect.value = previous;

      metricsSlot.replaceChildren(
        metricBox(t('metricPending'), metrics.pending),
        metricBox(t('metricQueued'), metrics.queued),
        metricBox(t('metricRunning'), metrics.running),
        metricBox(t('metricCompleted'), metrics.completed),
        metricBox(t('metricFailed'), metrics.failed),
        metricBox(t('metricUnknown'), metrics.unknown)
      );

      renderPendingList(pending);
      renderRequestList(requests);
      await onRefreshBanner?.();
    } catch (err) {
      statusSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  function renderPendingList(items) {
    if (!items?.length) {
      pendingSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noPending') }));
      return;
    }
    const list = el('div');
    for (const op of items) {
      const approveBtn = el('button', { type: 'button', className: 'btn small', textContent: t('approve') });
      const denyBtn = el('button', { type: 'button', className: 'btn danger small', textContent: t('deny') });
      approveBtn.addEventListener('click', () => void runLocked(approveBtn, async () => {
        try {
          await apiRequest(`/api/${op.id}/approve`, { method: 'POST' });
          await load();
        } catch (err) {
          statusSlot.replaceChildren(alertBox('error', err.message));
        }
      }));
      denyBtn.addEventListener('click', () => void runLocked(denyBtn, async () => {
        try {
          await apiRequest(`/api/${op.id}/deny`, { method: 'POST' });
          await load();
        } catch (err) {
          statusSlot.replaceChildren(alertBox('error', err.message));
        }
      }));

      list.append(el('article', { className: 'card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${formatOpKind(op.kind)} · ${op.targetId}` }),
          el('span', { className: 'pill warn', textContent: formatOpState(op.state) })
        ),
        el('pre', { className: 'code-block', textContent: op.command || op.remotePath || op.fileName || op.id }),
        el('div', { className: 'actions' },
          approveBtn,
          denyBtn,
          op.kind === 'source' ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('inspectSource'),
            onClick: async () => {
              const src = await apiRequest(`/api/${op.id}/source`);
              detailSlot.replaceChildren(el('section', { className: 'card' },
                el('h3', { textContent: t('sourceDetailTitle', { id: op.id }) }),
                el('pre', { className: 'code-block', textContent: src.source || t('sourceUnavailable') })
              ));
            },
          }) : null
        )
      ));
    }
    pendingSlot.replaceChildren(list);
  }

  function renderRequestList(items) {
    if (!items?.length) {
      requestsSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noRequests') }));
      return;
    }
    const list = el('div');
    for (const op of items.slice(0, 20)) {
      list.append(el('article', { className: 'card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${formatOpKind(op.kind)} · ${op.targetId}` }),
          el('span', { className: 'pill', textContent: formatOpState(op.state) })
        ),
        el('p', { className: 'muted', textContent: `${op.id} · ${formatTime(op.createdAt)}` }),
        el('div', { className: 'actions' },
          op.output ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('readOutput'),
            onClick: async () => {
              const page = await apiRequest(`/api/outputs/${op.id}?offset=0&limit=4096`);
              detailSlot.replaceChildren(el('section', { className: 'card' },
                el('h3', { textContent: t('outputDetailTitle', { id: op.id }) }),
                el('pre', { className: 'code-block', textContent: page.text || t('outputEmpty') })
              ));
            },
          }) : null,
          op.kind === 'download' && op.state === 'completed' ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('downloadLink'),
            onClick: async () => {
              const dl = await apiRequest(`/api/${op.id}/download`, { method: 'POST' });
              detailSlot.replaceChildren(el('section', { className: 'card' },
                el('h3', { textContent: t('downloadCapabilityTitle') }),
                el('a', { className: 'link', href: dl.downloadUrl, textContent: dl.downloadUrl })
              ));
            },
          }) : null
        )
      ));
    }
    requestsSlot.replaceChildren(list);
  }

  targetSelect.addEventListener('change', () => void load());
  await load();
}

function metricBox(label, value) {
  return el('div', { className: 'metric-box' },
    el('span', { textContent: label }),
    el('strong', { textContent: String(value ?? 0) })
  );
}

export async function renderHistoryView(root) {
  const queryInput = el('input', { type: 'search', placeholder: t('historySearchPlaceholder'), 'aria-label': t('historySearchPlaceholder') });
  const stateSelect = el('select', { 'aria-label': t('colState') },
    el('option', { value: '', textContent: t('allStates') }),
    ...['pending', 'queued', 'running', 'completed', 'failed', 'denied', 'expired', 'unknown']
      .map(s => el('option', { value: s, textContent: formatOpState(s) }))
  );
  const searchBtn = el('button', { type: 'button', className: 'btn', textContent: t('search'), onClick: () => void loadHistory() });
  const resultsSlot = el('div');

  queryInput.addEventListener('keydown', ev => {
    if (ev.key === 'Enter' && !isComposingEvent(ev)) {
      ev.preventDefault();
      void loadHistory();
    }
  });

  root.replaceChildren(
    el('section', { className: 'card' },
      el('h1', { textContent: t('historyTitle') }),
      el('div', { className: 'actions' }, queryInput, stateSelect, searchBtn)
    ),
    el('section', { className: 'card' }, resultsSlot)
  );

  async function loadHistory(cursor = '') {
    const params = new URLSearchParams();
    if (queryInput.value.trim()) params.set('q', queryInput.value.trim());
    if (stateSelect.value) params.set('state', stateSelect.value);
    if (cursor) params.set('cursor', cursor);
    const qs = params.toString();
    try {
      const page = await apiRequest(`/api/history${qs ? `?${qs}` : ''}`);
      if (!page?.entries?.length) {
        resultsSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noMatchingHistory') }));
        return;
      }
      const table = el('table', {},
        el('thead', {}, el('tr', {},
          el('th', { textContent: t('colId') }),
          el('th', { textContent: t('colTarget') }),
          el('th', { textContent: t('colKind') }),
          el('th', { textContent: t('colState') }),
          el('th', { textContent: t('colCreated') })
        )),
        el('tbody', {}, ...page.entries.map(({ operation: op }) => el('tr', {},
          el('td', {}, el('code', { textContent: op.id.slice(0, 12) + '...' })),
          el('td', { textContent: op.targetId }),
          el('td', { textContent: formatOpKind(op.kind) }),
          el('td', { textContent: formatOpState(op.state) }),
          el('td', { textContent: formatTime(op.createdAt) })
        )))
      );
      const wrap = el('div', { className: 'table-wrap' }, table);
      if (page.nextCursor) {
        wrap.append(el('div', { className: 'actions' },
          el('button', { type: 'button', className: 'btn secondary', textContent: t('loadNextPage'), onClick: () => void loadHistory(page.nextCursor) })
        ));
      }
      resultsSlot.replaceChildren(wrap);
    } catch (err) {
      resultsSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  await loadHistory();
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

export async function renderServersView(root) {
  const feedbackSlot = el('div');
  const targetsSlot = el('div');
  const queueInput = el('input', { type: 'number', min: 1 });
  const concInput = el('input', { type: 'number', min: 1 });
  const policyArea = el('textarea', { rows: 10 });
  const ackCheck = el('input', { type: 'checkbox' });
  const capSaveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('saveCapacity') });
  const policySaveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('savePolicy') });
  let capacityVersion = 1;
  let policyRevision = 0;
  let reviewToken = '';

  const capForm = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
      await runLocked(capSaveBtn, async () => {
        try {
          const updated = await apiRequest('/api/capacity', {
            method: 'POST',
            body: {
              expectedVersion: capacityVersion,
              queueCapacity: Number(queueInput.value),
              maxConcurrency: Number(concInput.value),
            },
          });
          capacityVersion = updated.version;
          feedbackSlot.replaceChildren(alertBox('success', t('capacityUpdated', { version: updated.version })));
        } catch (err) {
          feedbackSlot.replaceChildren(alertBox('error', err.message));
        }
      });
    },
  },
  el('label', { className: 'field' }, t('queueCapacity'), queueInput),
  el('label', { className: 'field' }, t('maxConcurrency'), concInput),
  capSaveBtn);

  const policyForm = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
      await runLocked(policySaveBtn, async () => {
        try {
          const parsed = JSON.parse(policyArea.value);
          const rev = await apiRequest('/api/command-policy/review', {
            method: 'POST',
            body: { policy: parsed, expectedRevision: policyRevision },
          });
          reviewToken = rev.reviewToken;
          const saved = await apiRequest('/api/command-policy', {
            method: 'POST',
            body: { policy: parsed, expectedRevision: policyRevision, reviewToken, acknowledged: ackCheck.checked },
          });
          policyRevision = saved.revision;
          policyArea.value = JSON.stringify(saved.policy, null, 2);
          feedbackSlot.replaceChildren(alertBox('success', t('commandPolicySaved', { revision: saved.revision })));
        } catch (err) {
          feedbackSlot.replaceChildren(alertBox('error', err.message));
        }
      });
    },
  },
  el('label', { className: 'field' }, t('commandPolicyJson'), policyArea),
  el('label', {}, ackCheck, ` ${t('acknowledgePolicyChange')}`),
  el('div', { className: 'actions' }, policySaveBtn));

  root.replaceChildren(
    el('section', { className: 'card' }, el('h1', { textContent: t('serversTitle') }), feedbackSlot, targetsSlot),
    el('div', { className: 'grid-two' },
      el('section', { className: 'card' }, el('h2', { textContent: t('capacityTitle') }), capForm),
      el('section', { className: 'card' }, el('h2', { textContent: t('commandPolicyTitle') }), policyForm)
    )
  );

  try {
    const [targets, cap, policy] = await Promise.all([
      apiRequest('/api/targets'),
      apiRequest('/api/capacity'),
      apiRequest('/api/command-policy'),
    ]);
    const list = (targets?.targets ?? []).map(x => x.id).join(', ') || t('noneText');
    targetsSlot.replaceChildren(el('p', {
      textContent: t('registeredTargets', { count: (targets?.targets ?? []).length, list }),
    }));
    capacityVersion = cap.version;
    queueInput.value = String(cap.queueCapacity);
    concInput.value = String(cap.maxConcurrency);
    policyRevision = policy.revision;
    policyArea.value = JSON.stringify(policy.policy, null, 2);
  } catch (err) {
    feedbackSlot.replaceChildren(alertBox('error', err.message));
  }
}

export async function renderBridgeView(root) {
  const feedbackSlot = el('div');
  const formSlot = el('div');

  root.replaceChildren(el('section', { className: 'card' },
    el('h1', { textContent: t('envTitle') }),
    feedbackSlot,
    formSlot
  ));

  async function loadEnv() {
    feedbackSlot.replaceChildren();
    try {
      const state = await apiRequest('/api/environment');
      const inputs = new Map();
      const ack = el('input', { type: 'checkbox' });
      const rows = [];
      for (const entry of state.entries ?? []) {
        if (!entry.editable) {
          const statusText = entry.secret
            ? (entry.configured ? t('secretConfigured') : t('secretUnset'))
            : t('terminalOnly');
          rows.push(el('div', { className: 'row' },
            el('code', { textContent: entry.key }),
            el('span', { className: 'muted', textContent: statusText })
          ));
          continue;
        }
        const input = el('input', {
          type: entry.secret ? 'password' : 'text',
          value: entry.secret ? '' : (entry.value ?? ''),
          placeholder: entry.secret && entry.configured ? t('secretKeepPlaceholder') : '',
        });
        inputs.set(entry.key, { input, original: entry.value ?? '', secret: entry.secret });
        rows.push(el('label', { className: 'field' }, entry.key, input));
      }

      const saveBtn = el('button', {
        type: 'submit',
        className: 'btn',
        textContent: t('save'),
      });
      const restartBtn = el('button', {
        type: 'button',
        className: 'btn secondary',
        textContent: t('restart'),
        onClick: async () => {
          feedbackSlot.replaceChildren();
          await runLocked(restartBtn, async () => {
            try {
              const res = await apiRequest('/api/environment/restart', {
                method: 'POST',
                body: { expectedRevision: state.revision, acknowledged: ack.checked },
              });
              feedbackSlot.replaceChildren(alertBox(res.restartRequested ? 'success' : 'info', res.message));
            } catch (err) {
              feedbackSlot.replaceChildren(alertBox('error', err.message));
            }
          });
        },
      });

      const form = el('form', {
        onSubmit: async ev => {
          ev.preventDefault();
          feedbackSlot.replaceChildren();
          const changes = {};
          for (const [key, info] of inputs.entries()) {
            if (info.secret ? info.input.value !== '' : info.input.value !== info.original) {
              changes[key] = info.input.value;
            }
          }
          await runLocked(saveBtn, async () => {
            try {
              const res = await apiRequest('/api/environment', {
                method: 'POST',
                body: { expectedRevision: state.revision, changes, acknowledged: ack.checked },
              });
              feedbackSlot.replaceChildren(alertBox('success', res.message));
              await loadEnv();
            } catch (err) {
              feedbackSlot.replaceChildren(alertBox('error', err.message));
            }
          });
        },
      },
      el('p', { className: 'muted', textContent: t('envRevision', { revision: state.revision }) }),
      ...rows,
      el('label', {}, ack, ` ${t('acknowledgeEnvRestart')}`),
      el('div', { className: 'actions' }, saveBtn, restartBtn));

      formSlot.replaceChildren(form);
    } catch (err) {
      if (err.status === 404) {
        formSlot.replaceChildren(alertBox('info', t('envUnavailable')));
      } else {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  await loadEnv();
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
