import { apiRequest, submitTokenLogin } from './api.js';

const STRINGS = {
  en: {
    signInTitle: 'Sign in to Opermand',
    tokenModeHint: 'Enter your administrator token to open a browser session.',
    tokenLabel: 'Administrator token',
    signInBtn: 'Sign in',
    oidcModeHint: 'Authenticate with your configured OpenID Connect provider.',
    oidcBtn: 'Sign in with OIDC',
    loginRefused: 'Authentication failed or was refused. Please verify your account and try again.',
    signedOutTitle: 'Signed out',
    signedOutText: 'Your administrator browser session has ended. (로그아웃되었습니다.)',
    signInAgain: 'Sign in again',
    workTitle: 'Operations & Approvals',
    pendingTitle: 'Pending Approvals',
    requestsTitle: 'Recent Requests',
    targetsTitle: 'Targets',
    noPending: 'No pending approvals.',
    noRequests: 'No requests recorded.',
    approve: 'Approve',
    deny: 'Deny',
    inspectSource: 'Inspect source',
    readOutput: 'Read output',
    downloadLink: 'Get download link',
    historyTitle: 'Operation History',
    devicesTitle: 'Device Tokens',
    issueDevice: 'Issue device token',
    deviceName: 'Device name',
    revoke: 'Revoke',
    reconciliationTitle: 'Unknown Operations Reconciliation',
    reconcileCompleted: 'Confirm completed (완료로 정리)',
    reconcileFailed: 'Mark failed',
    reconcileNeverRan: 'Mark never ran',
    reconcileConfirm: 'Confirm reconciling this operation? No remote command will be re-executed.',
    serversTitle: 'Servers, Command Policy & Capacity',
    envTitle: 'Bridge Environment Editor',
    envUnavailable: 'Environment editor is not configured on this server.',
    prefsTitle: 'Browser Preferences',
    save: 'Save',
    restart: 'Restart service',
  },
  ko: {
    signInTitle: 'Opermand 로그인',
    tokenModeHint: '관리자 토큰을 입력해 브라우저 세션을 시작하세요.',
    tokenLabel: '관리자 토큰',
    signInBtn: '로그인',
    oidcModeHint: '설정된 OIDC(SSO) 공급자로 로그인하세요.',
    oidcBtn: 'OIDC로 로그인',
    loginRefused: '인증에 실패했거나 거절되었습니다. 계정을 확인한 뒤 다시 시도해 주세요.',
    signedOutTitle: '로그아웃되었습니다',
    signedOutText: '관리자 브라우저 세션이 종료되었습니다. (Signed out.)',
    signInAgain: '다시 로그인',
    workTitle: '작업 및 승인',
    pendingTitle: '승인 대기',
    requestsTitle: '최근 요청',
    targetsTitle: '대상 서버',
    noPending: '승인 대기 중인 요청이 없습니다.',
    noRequests: '기록된 요청이 없습니다.',
    approve: '승인',
    deny: '거부',
    inspectSource: '소스 보기',
    readOutput: '출력 보기',
    downloadLink: '다운로드 링크',
    historyTitle: '처리 이력',
    devicesTitle: '기기 토큰',
    issueDevice: '기기 토큰 발급',
    deviceName: '기기 이름',
    revoke: '회수',
    reconciliationTitle: '결과 불명(Unknown) 작업 정리',
    reconcileCompleted: '완료로 정리',
    reconcileFailed: '실패로 정리',
    reconcileNeverRan: '미실행으로 정리',
    reconcileConfirm: '이 작업을 정리하시겠습니까? 원격 명령은 다시 실행되지 않습니다.',
    serversTitle: '서버 · 명령 정책 · 용량',
    envTitle: '중계기 환경설정 편집기',
    envUnavailable: '이 서버에는 환경설정 편집기가 활성화되어 있지 않습니다.',
    prefsTitle: '화면 설정',
    save: '저장',
    restart: '서비스 재시작',
  },
};

export function getLang() {
  return localStorage.getItem('opermand.lang') === 'ko' ? 'ko' : 'en';
}

export function t(key) {
  return STRINGS[getLang()][key] ?? STRINGS.en[key] ?? key;
}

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

function fmtTime(ms) {
  return ms ? new Date(ms).toLocaleString() : '—';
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
    const form = el('form', {
      action: '/login/token',
      method: 'post',
      onSubmit: async ev => {
        ev.preventDefault();
        errorSlot.replaceChildren();
        try {
          await submitTokenLogin(tokenInput.value);
          tokenInput.value = '';
          await onAuthenticated();
        } catch (err) {
          errorSlot.append(alertBox('error', `${t('loginRefused')} (${err.code || err.message})`));
        }
      },
    },
    el('p', { className: 'muted', textContent: t('tokenModeHint') }),
    errorSlot,
    el('label', { className: 'field' }, t('tokenLabel'), tokenInput),
    el('button', { type: 'submit', className: 'btn', id: 'token-login-submit', textContent: t('signInBtn') }));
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
  const targetSelect = el('select', { id: 'work-target-filter' }, el('option', { value: '', textContent: 'All targets' }));
  const metricsSlot = el('div', { className: 'metrics-row' });
  const pendingSlot = el('div');
  const requestsSlot = el('div');
  const detailSlot = el('div');

  const headerCard = el('section', { className: 'card' },
    el('div', { className: 'row' },
      el('h1', { textContent: t('workTitle') }),
      el('div', { className: 'actions' },
        targetSelect,
        el('button', { type: 'button', className: 'btn secondary', textContent: 'Refresh', onClick: () => load() })
      )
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
      targetSelect.replaceChildren(el('option', { value: '', textContent: 'All targets' }));
      for (const tgt of targetsData?.targets ?? []) {
        targetSelect.append(el('option', { value: tgt.id, textContent: `${tgt.displayName || tgt.id} (${tgt.id})` }));
      }
      targetSelect.value = previous;

      metricsSlot.replaceChildren(
        metricBox('Pending', metrics.pending),
        metricBox('Queued', metrics.queued),
        metricBox('Running', metrics.running),
        metricBox('Completed', metrics.completed),
        metricBox('Failed', metrics.failed),
        metricBox('Unknown', metrics.unknown)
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
      list.append(el('article', { className: 'card' },
        el('div', { className: 'row' },
          el('strong', { textContent: `${op.kind} · ${op.targetId}` }),
          el('span', { className: 'pill warn', textContent: op.state })
        ),
        el('pre', { className: 'code-block', textContent: op.command || op.remotePath || op.fileName || op.id }),
        el('div', { className: 'actions' },
          el('button', {
            type: 'button',
            className: 'btn small',
            textContent: t('approve'),
            onClick: async () => {
              await apiRequest(`/api/${op.id}/approve`, { method: 'POST' });
              await load();
            },
          }),
          el('button', {
            type: 'button',
            className: 'btn danger small',
            textContent: t('deny'),
            onClick: async () => {
              await apiRequest(`/api/${op.id}/deny`, { method: 'POST' });
              await load();
            },
          }),
          op.kind === 'source' ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('inspectSource'),
            onClick: async () => {
              const src = await apiRequest(`/api/${op.id}/source`);
              detailSlot.replaceChildren(el('section', { className: 'card' },
                el('h3', { textContent: `Source: ${op.id}` }),
                el('pre', { className: 'code-block', textContent: src.source || '(unavailable)' })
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
          el('strong', { textContent: `${op.kind} · ${op.targetId}` }),
          el('span', { className: 'pill', textContent: op.state })
        ),
        el('p', { className: 'muted', textContent: `${op.id} · ${fmtTime(op.createdAt)}` }),
        el('div', { className: 'actions' },
          op.output ? el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('readOutput'),
            onClick: async () => {
              const page = await apiRequest(`/api/outputs/${op.id}?offset=0&limit=4096`);
              detailSlot.replaceChildren(el('section', { className: 'card' },
                el('h3', { textContent: `Output: ${op.id}` }),
                el('pre', { className: 'code-block', textContent: page.text || '(empty)' })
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
                el('h3', { textContent: 'Download Capability Link' }),
                el('a', { className: 'link', href: dl.downloadUrl, textContent: dl.downloadUrl })
              ));
            },
          }) : null
        )
      ));
    }
    requestsSlot.replaceChildren(list);
  }

  targetSelect.addEventListener('change', () => load());
  await load();
}

function metricBox(label, value) {
  return el('div', { className: 'metric-box' },
    el('span', { textContent: label }),
    el('strong', { textContent: String(value ?? 0) })
  );
}

export async function renderHistoryView(root) {
  const queryInput = el('input', { type: 'search', placeholder: 'Search id, target, command...' });
  const stateSelect = el('select', {},
    el('option', { value: '', textContent: 'All states' }),
    ...['pending', 'queued', 'running', 'completed', 'failed', 'denied', 'expired', 'unknown']
      .map(s => el('option', { value: s, textContent: s }))
  );
  const resultsSlot = el('div');

  root.replaceChildren(
    el('section', { className: 'card' },
      el('h1', { textContent: t('historyTitle') }),
      el('div', { className: 'actions' },
        queryInput,
        stateSelect,
        el('button', { type: 'button', className: 'btn', textContent: 'Search', onClick: () => loadHistory() })
      )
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
        resultsSlot.replaceChildren(el('p', { className: 'muted', textContent: 'No matching history entries.' }));
        return;
      }
      const table = el('table', {},
        el('thead', {}, el('tr', {}, el('th', { textContent: 'ID' }), el('th', { textContent: 'Target' }), el('th', { textContent: 'Kind' }), el('th', { textContent: 'State' }), el('th', { textContent: 'Created' }))),
        el('tbody', {}, ...page.entries.map(({ operation: op }) => el('tr', {},
          el('td', {}, el('code', { textContent: op.id.slice(0, 12) + '...' })),
          el('td', { textContent: op.targetId }),
          el('td', { textContent: op.kind }),
          el('td', { textContent: op.state }),
          el('td', { textContent: fmtTime(op.createdAt) })
        )))
      );
      const wrap = el('div', {}, table);
      if (page.nextCursor) {
        wrap.append(el('div', { className: 'actions' },
          el('button', { type: 'button', className: 'btn secondary', textContent: 'Load next page', onClick: () => loadHistory(page.nextCursor) })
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
  const nameInput = el('input', { type: 'text', id: 'device-name-input', placeholder: 'workstation-laptop', required: true });

  const form = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
      issuedSlot.replaceChildren();
      try {
        const created = await apiRequest('/api/devices', { method: 'POST', body: { name: nameInput.value.trim() } });
        nameInput.value = '';
        issuedSlot.replaceChildren(el('div', { className: 'token-reveal', id: 'issued-device-token' },
          el('strong', { textContent: 'Copy this device token now — it will never be shown again:' }),
          el('code', { textContent: created.token })
        ));
        await loadDevices();
      } catch (err) {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    },
  },
  el('label', { className: 'field' }, t('deviceName'), nameInput),
  el('button', { type: 'submit', className: 'btn', id: 'issue-device-btn', textContent: t('issueDevice') }));

  root.replaceChildren(
    el('section', { className: 'card' }, el('h1', { textContent: t('devicesTitle') }), feedbackSlot, form, issuedSlot),
    el('section', { className: 'card' }, el('h2', { textContent: 'Issued Devices' }), tableSlot)
  );

  async function loadDevices() {
    try {
      const data = await apiRequest('/api/devices');
      const devices = data?.devices ?? [];
      if (!devices.length) {
        tableSlot.replaceChildren(el('p', { className: 'muted', textContent: 'No device tokens issued.' }));
        return;
      }
      tableSlot.replaceChildren(el('table', {},
        el('thead', {}, el('tr', {}, el('th', { textContent: 'Name' }), el('th', { textContent: 'ID' }), el('th', { textContent: 'Created' }), el('th', { textContent: 'Status' }), el('th', { textContent: 'Action' }))),
        el('tbody', {}, ...devices.map(dev => el('tr', {},
          el('td', { textContent: dev.name }),
          el('td', {}, el('code', { textContent: dev.id })),
          el('td', { textContent: fmtTime(dev.createdAt) }),
          el('td', { textContent: dev.revokedAt ? `Revoked (${fmtTime(dev.revokedAt)})` : 'Active' }),
          el('td', {}, dev.revokedAt ? el('span', { className: 'muted', textContent: '—' }) : el('button', {
            type: 'button',
            className: 'btn danger small',
            textContent: t('revoke'),
            onClick: async () => {
              await apiRequest(`/api/devices/${dev.id}/revoke`, { method: 'POST' });
              await loadDevices();
            },
          }))
        )))
      ));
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

  root.replaceChildren(
    el('section', { className: 'card' },
      el('div', { className: 'row' },
        el('h1', { textContent: t('reconciliationTitle') }),
        el('button', { type: 'button', className: 'btn secondary', textContent: 'Refresh', onClick: () => load() })
      ),
      statusSlot,
      summarySlot
    ),
    el('section', { className: 'card' }, listSlot)
  );

  async function reconcile(id, outcome) {
    if (!globalThis.confirm(t('reconcileConfirm'))) {
      return;
    }
    statusSlot.replaceChildren();
    try {
      await apiRequest(`/api/operations/${id}/reconcile`, { method: 'POST', body: { outcome } });
      statusSlot.replaceChildren(alertBox('success', `Reconciled ${id} as ${outcome}.`));
      await load();
      await onRefreshBanner?.();
    } catch (err) {
      statusSlot.replaceChildren(alertBox('error', err.message));
    }
  }

  async function load() {
    try {
      const data = await apiRequest('/api/operations/reconciliation');
      summarySlot.replaceChildren(el('p', {
        textContent: `Unknown operations: ${data.unknownCount} / ${data.budget}${data.saturated ? ' (BLOCKED / SATURATED)' : ''}`,
      }));
      const ops = data?.operations ?? [];
      if (!ops.length) {
        listSlot.replaceChildren(el('p', { className: 'muted', textContent: 'No operations awaiting reconciliation.' }));
        return;
      }
      listSlot.replaceChildren(el('table', {},
        el('thead', {}, el('tr', {}, el('th', { textContent: 'Operation ID' }), el('th', { textContent: 'Kind' }), el('th', { textContent: 'Target' }), el('th', { textContent: 'Finished' }), el('th', { textContent: 'Actions' }))),
        el('tbody', {}, ...ops.map(op => el('tr', {},
          el('td', {}, el('code', { textContent: op.id })),
          el('td', { textContent: op.kind }),
          el('td', { textContent: op.target }),
          el('td', { textContent: fmtTime(op.finishedAt) }),
          el('td', {}, el('div', { className: 'actions' },
            el('button', { type: 'button', className: 'btn small', textContent: t('reconcileCompleted'), onClick: () => reconcile(op.id, 'completed') }),
            el('button', { type: 'button', className: 'btn danger small', textContent: t('reconcileFailed'), onClick: () => reconcile(op.id, 'failed') }),
            el('button', { type: 'button', className: 'btn secondary small', textContent: t('reconcileNeverRan'), onClick: () => reconcile(op.id, 'never_ran') })
          ))
        )))
      ));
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
  let capacityVersion = 1;
  let policyRevision = 0;
  let reviewToken = '';

  const capForm = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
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
        feedbackSlot.replaceChildren(alertBox('success', `Capacity updated (version ${updated.version}).`));
      } catch (err) {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    },
  },
  el('label', { className: 'field' }, 'Queue capacity', queueInput),
  el('label', { className: 'field' }, 'Max concurrency', concInput),
  el('button', { type: 'submit', className: 'btn', textContent: 'Save capacity' }));

  const policyForm = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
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
        feedbackSlot.replaceChildren(alertBox('success', `Command policy saved (revision ${saved.revision}).`));
      } catch (err) {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    },
  },
  el('label', { className: 'field' }, 'Command policy JSON', policyArea),
  el('label', {}, ackCheck, ' Acknowledge policy change'),
  el('div', { className: 'actions' }, el('button', { type: 'submit', className: 'btn', textContent: 'Review & save policy' })));

  root.replaceChildren(
    el('section', { className: 'card' }, el('h1', { textContent: t('serversTitle') }), feedbackSlot, targetsSlot),
    el('div', { className: 'grid-two' },
      el('section', { className: 'card' }, el('h2', { textContent: 'Capacity' }), capForm),
      el('section', { className: 'card' }, el('h2', { textContent: 'Command Policy' }), policyForm)
    )
  );

  try {
    const [targets, cap, policy] = await Promise.all([
      apiRequest('/api/targets'),
      apiRequest('/api/capacity'),
      apiRequest('/api/command-policy'),
    ]);
    targetsSlot.replaceChildren(el('p', {
      textContent: `Registered targets (${(targets?.targets ?? []).length}): ${(targets?.targets ?? []).map(x => x.id).join(', ') || 'none'}`,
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
          rows.push(el('div', { className: 'row' },
            el('code', { textContent: entry.key }),
            el('span', { className: 'muted', textContent: entry.secret ? (entry.configured ? 'secret (configured)' : 'secret (unset)') : 'terminal-only' })
          ));
          continue;
        }
        const input = el('input', {
          type: entry.secret ? 'password' : 'text',
          value: entry.secret ? '' : (entry.value ?? ''),
          placeholder: entry.secret && entry.configured ? 'Configured (leave blank to keep)' : '',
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
          try {
            const res = await apiRequest('/api/environment/restart', {
              method: 'POST',
              body: { expectedRevision: state.revision, acknowledged: ack.checked },
            });
            feedbackSlot.replaceChildren(alertBox(res.restartRequested ? 'success' : 'info', res.message));
          } catch (err) {
            feedbackSlot.replaceChildren(alertBox('error', err.message));
          }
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
        },
      },
      el('p', { className: 'muted', textContent: `Revision: ${state.revision}` }),
      ...rows,
      el('label', {}, ack, ' Acknowledge environment change / restart impact'),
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
  const langSelect = el('select', { id: 'pref-lang' },
    el('option', { value: 'en', textContent: 'English' }),
    el('option', { value: 'ko', textContent: '한국어' })
  );
  langSelect.value = getLang();

  const themeSelect = el('select', { id: 'pref-theme' },
    el('option', { value: 'system', textContent: 'System default' }),
    el('option', { value: 'light', textContent: 'Light' }),
    el('option', { value: 'dark', textContent: 'Dark' })
  );
  themeSelect.value = localStorage.getItem('opermand.theme') || 'system';

  langSelect.addEventListener('change', () => {
    localStorage.setItem('opermand.lang', langSelect.value);
    onPreferenceChange?.();
  });
  themeSelect.addEventListener('change', () => {
    localStorage.setItem('opermand.theme', themeSelect.value);
    onPreferenceChange?.();
  });

  root.replaceChildren(el('section', { className: 'card' },
    el('h1', { textContent: t('prefsTitle') }),
    el('label', { className: 'field' }, 'Language / 언어', langSelect),
    el('label', { className: 'field' }, 'Theme / 테마', themeSelect)
  ));
}
