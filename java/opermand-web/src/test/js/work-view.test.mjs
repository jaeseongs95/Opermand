import assert from 'node:assert/strict';
import test from 'node:test';
import { FakeElement as BaseFakeElement, installUnrefSetTimeout } from './helpers/fake-dom.mjs';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UI');

installUnrefSetTimeout(test);

class FakeElement extends BaseFakeElement {
  get childElementCount() {
    return this.children.length;
  }
  get firstElementChild() {
    return this.children[0] ?? null;
  }
}

const toastRegion = new FakeElement('div');
globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  hidden: false,
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: id => id === 'toast-region' ? toastRegion : null,
};

const { setCsrfToken } = await import('../../main/resources/static/assets/api.js');
const { renderWorkView } = await import('../../main/resources/static/assets/work-view.js');

async function mountWorkRoot() {
  const root = new FakeElement('div');
  let cleanup;
  await renderWorkView(root, { registerCleanup: fn => { cleanup = fn; }, isStale: () => false });
  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  return { root, cleanup, approveBtn };
}

async function mountAutoRefreshWork() {
  const mounted = await mountWorkRoot();
  const autoCheck = mounted.root.queryAll(n => n.tagName === 'INPUT' && n.type === 'checkbox')[0];
  autoCheck.checked = true;
  autoCheck.dispatch('change');
  return mounted;
}

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

function htmlResponse(html, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'text/html; charset=utf-8' : null },
    async json() { throw new SyntaxError('Unexpected token <'); },
    async text() { return html; },
  };
}

test('work view retries /deny after step-up reauth inline in card and updates CSRF token', veridgerCase('SSH_PORTAL-TC-UI-0238', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('initial-csrf-token');
  const opId = 'c'.repeat(48);
  const postedRequests = [];
  let stepUpRefreshed = false;

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (method === 'POST') {
      postedRequests.push({ url, csrf: opts?.headers?.['X-CSRF-TOKEN'] ?? null });
    }
    if (url === '/api/session') {
      return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'initial-csrf-token' });
    }
    if (url === '/api/targets') {
      return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    }
    if (url.startsWith('/api/automation-metrics')) {
      return jsonResponse({ pending: 1, completed: 0, denied: 0 });
    }
    if (url.startsWith('/api/pending')) {
      return jsonResponse(stepUpRefreshed ? [] : [{
        id: opId,
        targetId: 'alpha',
        kind: 'command',
        state: 'pending',
        command: 'rm -rf /tmp/test',
        createdAt: '2026-12-02T00:00:00Z',
      }]);
    }
    if (url === `/api/${opId}/deny` && method === 'POST') {
      if (!stepUpRefreshed) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', detail: 'OWNER_REAUTH_REQUIRED' }, 403);
      }
      return jsonResponse({ id: opId, state: 'denied' });
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      stepUpRefreshed = true;
      return jsonResponse({ mode: 'token', authenticated: true, stepUpFresh: true, csrfToken: 'rotated-stepup-csrf' });
    }
    if (url === `/api/${opId}/approve`) {
      throw new Error('Must NOT call /approve when retrying a Deny step-up!');
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderWorkView(root, { registerCleanup: () => {}, isStale: () => false });

  const denyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Deny')[0];
  assert.ok(denyBtn, 'Expected Deny button for pending op');
  await denyBtn.click();
  await new Promise(r => setTimeout(r, 15));

  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  assert.ok(cardFeedback, 'Expected inline .card-feedback slot inside pending card');
  assert.equal(cardFeedback.getAttribute('aria-live'), null, 'cardFeedback slot must not wrap role=alert in aria-live=polite');
  const statusSlot = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'SECTION')[0];
  assert.ok(statusSlot, 'Expected statusSlot to carry .card-feedback class');
  assert.equal(statusSlot.getAttribute('aria-live'), null, 'statusSlot must not wrap role=alert in aria-live=polite');
  assert.ok(cardFeedback.scrollCalls.length > 0, 'Expected inline card feedback to scroll into view');
  assert.ok(toastRegion.children.some(t => t.className.includes('warn')), 'Expected warning toast for step-up reauth');

  const pwInput = cardFeedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  const verifyBtn = cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn, 'Expected step-up prompt controls inline inside pending card');
  pwInput.value = 'admin-token-0123456789';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 15));

  assert.deepEqual(postedRequests, [
    { url: `/api/${opId}/deny`, csrf: 'initial-csrf-token' },
    { url: '/api/session/reauth', csrf: 'initial-csrf-token' },
    { url: `/api/${opId}/deny`, csrf: 'rotated-stepup-csrf' },
  ]);
}));

test('work view step-up prompt uses ?stepUp=1 inline inside card for OIDC mode', veridgerCase('SSH_PORTAL-TC-UI-0239', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oidc-csrf');
  const opId = 'd'.repeat(48);
  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'oidc', authenticated: true, csrfToken: 'oidc-csrf' });
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
    if (url.startsWith('/api/pending')) {
      return jsonResponse([
        { id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'ls', createdAt: '2026-12-02T00:00:00Z' },
      ]);
    }
    if (url === `/api/${opId}/approve` && method === 'POST') {
      return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', detail: 'OWNER_REAUTH_REQUIRED' }, 403);
    }
    return jsonResponse({}, 404);
  };

  const { root, approveBtn } = await mountWorkRoot();
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 15));

  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  const oidcLink = cardFeedback.queryAll(n => n.tagName === 'A' && (n.href || '').includes('/oauth2/authorization/oidc'))[0];
  assert.ok(oidcLink, 'Expected OIDC step-up link inside pending card');
  assert.equal(oidcLink.href, '/oauth2/authorization/oidc?stepUp=1');
  assert.ok(cardFeedback.scrollCalls.length > 0, 'Expected cardFeedback.scrollIntoView on OIDC step-up');
  assert.ok(toastRegion.children.some(t => t.className.includes('warn')), 'Expected step-up warning toast');
}));

test('apiRequest recovers once from 403 CSRF_REJECTED on approve and deny and bounds retries', veridgerCase('SSH_PORTAL-TC-UI-0240', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('stale-csrf-1');
  const opApprove = '1'.repeat(48);
  const opDeny = '2'.repeat(48);
  const opAlwaysFail = '3'.repeat(48);
  let activeCsrf = 'fresh-csrf-2';
  let remaining = [
    { id: opApprove, targetId: 'alpha', kind: 'command', state: 'pending', command: 'uname -a', createdAt: '2026-12-02T00:00:00Z' },
    { id: opDeny, targetId: 'alpha', kind: 'command', state: 'pending', command: 'id', createdAt: '2026-12-02T00:00:00Z' },
    { id: opAlwaysFail, targetId: 'alpha', kind: 'command', state: 'pending', command: 'uptime', createdAt: '2026-12-02T00:00:00Z' },
  ];
  const mutationCalls = [];

  let sessionForceChecks = 0;
  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    const sentCsrf = opts?.headers?.['X-CSRF-TOKEN'] ?? null;
    if (url === '/api/session') {
      sessionForceChecks += 1;
      return jsonResponse({ mode: 'oidc', authenticated: true, csrfToken: activeCsrf });
    }
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: remaining.length });
    if (url.startsWith('/api/pending')) return jsonResponse(remaining);
    if (method === 'POST') {
      mutationCalls.push({ url, sentCsrf });
      if (url === `/api/${opAlwaysFail}/approve`) {
        activeCsrf = 'fresh-csrf-always-fail';
        return jsonResponse({ code: 'CSRF_REJECTED' }, 403);
      }
      if (sentCsrf !== activeCsrf) {
        return jsonResponse({ code: 'CSRF_REJECTED' }, 403);
      }
      const targetId = url.split('/')[2];
      remaining = remaining.filter(item => item.id !== targetId);
      return jsonResponse({ id: targetId, state: url.endsWith('/deny') ? 'denied' : 'queued' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderWorkView(root, { registerCleanup: () => {}, isStale: () => false });

  // 1. Approve recovers from stale-csrf-1 -> fresh-csrf-2
  const approve1 = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  await approve1.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(remaining.length, 2);

  // 2. Deny recovers from fresh-csrf-2 -> fresh-csrf-3
  activeCsrf = 'fresh-csrf-3';
  const deny2 = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Deny')[0];
  await deny2.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(remaining.length, 1);

  // 3. Persistent 403 CSRF_REJECTED stops after 1 bounded retry and shows inline reload prompt
  toastRegion.replaceChildren();
  const approve3 = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  await approve3.click();
  await new Promise(r => setTimeout(r, 15));

  const alwaysFailCalls = mutationCalls.filter(c => c.url === `/api/${opAlwaysFail}/approve`);
  assert.equal(alwaysFailCalls.length, 2, 'Must retry CSRF recovery at most once');
  assert.equal(alwaysFailCalls[0].sentCsrf, 'fresh-csrf-3');
  assert.equal(alwaysFailCalls[1].sentCsrf, 'fresh-csrf-always-fail');
  assert.equal(sessionForceChecks, 3, 'Must perform exactly one CSRF refresh per mutation');

  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  const reloadBtn = cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Reload page')[0];
  assert.ok(reloadBtn, 'Expected inline Reload page CTA after bounded CSRF refusal');
  assert.ok(toastRegion.children.some(t => t.className.includes('error')), 'Expected error toast on CSRF refusal');
}));

test('403 CSRF_REJECTED on expired session converts to UNAUTHENTICATED and renders inline OIDC sign-in CTA', veridgerCase('SSH_PORTAL-TC-UI-0241', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('expired-csrf');
  const opId = '4'.repeat(48);
  const sessionUpdates = [];

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'oidc', authenticated: false });
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
    if (url.startsWith('/api/pending')) {
      return jsonResponse([{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'ls', createdAt: '2026-12-02T00:00:00Z' }]);
    }
    if (url === `/api/${opId}/deny` && method === 'POST') {
      return jsonResponse({ code: 'CSRF_REJECTED' }, 403);
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderWorkView(root, {
    session: { mode: 'oidc', authenticated: true },
    onSessionUpdated: updated => sessionUpdates.push(updated),
    registerCleanup: () => {},
    isStale: () => false,
  });

  const denyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Deny')[0];
  await denyBtn.click();
  await new Promise(r => setTimeout(r, 15));

  assert.equal(sessionUpdates.length, 1);
  assert.equal(sessionUpdates[0].authenticated, false);
  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  const signInLink = cardFeedback.queryAll(n => n.tagName === 'A' && n.textContent === 'Sign in again')[0];
  assert.ok(signInLink, 'Expected inline Sign in again CTA');
  assert.equal(signInLink.href, '/oauth2/authorization/oidc');
  assert.ok(cardFeedback.scrollCalls.length > 0);
  assert.ok(toastRegion.children.some(t => t.className.includes('error')));
}));

test('200 text/html proxy intercept on /approve triggers SESSION_RELOAD_REQUIRED and never shows success', veridgerCase('SSH_PORTAL-TC-UI-0242', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('live-csrf');
  const opId = '5'.repeat(48);

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
    if (url.startsWith('/api/pending')) {
      return jsonResponse([{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'uptime', createdAt: '2026-12-02T00:00:00Z' }]);
    }
    if (url === `/api/${opId}/approve` && method === 'POST') {
      return htmlResponse('<!doctype html><html lang="en"><body>Access Login</body></html>', 200);
    }
    return jsonResponse({}, 404);
  };

  const { root, approveBtn } = await mountWorkRoot();
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 15));

  assert.equal(toastRegion.children.some(t => t.className.includes('success')), false, 'Must never emit success toast on HTML intercept');
  assert.equal(toastRegion.children.some(t => t.className.includes('error')), true, 'Expected error toast on HTML intercept');
  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  const reloadBtn = cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Reload page')[0];
  assert.ok(reloadBtn, 'Expected inline Reload page button');
}));

test('pending Approve and Deny buttons mutually lock while a decision is in flight', veridgerCase('SSH_PORTAL-TC-UI-0243', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('lock-csrf');
  const opId = '6'.repeat(48);
  let resolveApprove;
  let approveCount = 0;
  let denyCount = 0;
  let done = false;

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: done ? 0 : 1 });
    if (url.startsWith('/api/pending')) {
      return jsonResponse(done ? [] : [{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'ls', createdAt: '2026-12-02T00:00:00Z' }]);
    }
    if (url === `/api/${opId}/approve` && method === 'POST') {
      approveCount++;
      return new Promise(resolve => {
        resolveApprove = () => {
          done = true;
          resolve(jsonResponse({ id: opId, state: 'queued' }));
        };
      });
    }
    if (url === `/api/${opId}/deny` && method === 'POST') {
      denyCount++;
      return jsonResponse({ id: opId, state: 'denied' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderWorkView(root, { registerCleanup: () => {}, isStale: () => false });
  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  const denyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Deny')[0];

  const firstClick = approveBtn.click();
  await new Promise(r => setTimeout(r, 5));
  assert.equal(approveBtn.disabled, true);
  assert.equal(denyBtn.disabled, true, 'Sibling Deny button must be locked while Approve is in flight');

  await denyBtn.click();
  assert.equal(denyCount, 0, 'Locked Deny button must not dispatch /deny while Approve is in flight');

  resolveApprove();
  await firstClick;
  await new Promise(r => setTimeout(r, 15));
  assert.equal(approveCount, 1);
  assert.equal(denyCount, 0);
}));

test('auto-refresh pauses while an inline card prompt is active so user input is preserved', veridgerCase('SSH_PORTAL-TC-UI-0244', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('auto-csrf');
  const opId = '7'.repeat(48);
  let pendingFetchCount = 0;
  let capturedIntervalFn = null;
  const origSetInterval = globalThis.setInterval;
  const origClearInterval = globalThis.clearInterval;
  globalThis.setInterval = fn => {
    capturedIntervalFn = fn;
    return 999;
  };
  globalThis.clearInterval = () => {
    capturedIntervalFn = null;
  };

  try {
    globalThis.fetch = async (url, opts) => {
      const method = opts?.method || 'GET';
      if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'auto-csrf' });
      if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
      if (url.startsWith('/api/pending')) {
        pendingFetchCount++;
        return jsonResponse([{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'rm -rf /tmp/x', createdAt: '2026-12-02T00:00:00Z' }]);
      }
      if (url === `/api/${opId}/approve` && method === 'POST') {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      }
      return jsonResponse({}, 404);
    };

    const { root, cleanup, approveBtn } = await mountAutoRefreshWork();
    assert.ok(capturedIntervalFn, 'Expected auto-refresh interval to be registered');

    const countBeforeError = pendingFetchCount;
    await approveBtn.click();
    await new Promise(r => setTimeout(r, 15));

    // Fire auto-refresh tick while step-up prompt is open -> must NOT reload and wipe prompt
    capturedIntervalFn();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(pendingFetchCount, countBeforeError, 'Auto-refresh must pause while inline prompt is open');
    const pwInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
    assert.ok(pwInput, 'Step-up password input must stay mounted across auto-refresh tick');

    // Clicking Cancel clears the inline prompt and resumes auto-refresh
    const cancelBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Cancel')[0];
    assert.ok(cancelBtn, 'Expected Cancel button inside inline step-up prompt');
    await cancelBtn.click();
    await new Promise(r => setTimeout(r, 10));
    capturedIntervalFn();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(pendingFetchCount, countBeforeError + 1, 'Auto-refresh must resume after cancelling inline prompt');
    cleanup?.();
  } finally {
    globalThis.setInterval = origSetInterval;
    globalThis.clearInterval = origClearInterval;
  }
}));

test('auto-refresh pauses while a non-step-up inline decision error is visible until manual refresh', veridgerCase('SSH_PORTAL-TC-UI-0245', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('err-pause-csrf');
  const opId = 'a'.repeat(48);
  let pendingFetchCount = 0;
  let capturedIntervalFn = null;
  const origSetInterval = globalThis.setInterval;
  const origClearInterval = globalThis.clearInterval;
  globalThis.setInterval = fn => {
    capturedIntervalFn = fn;
    return 1001;
  };
  globalThis.clearInterval = () => {
    capturedIntervalFn = null;
  };

  try {
    globalThis.fetch = async (url, opts) => {
      const method = opts?.method || 'GET';
      if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
      if (url.startsWith('/api/pending')) {
        pendingFetchCount++;
        return jsonResponse([{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'uptime', createdAt: '2026-12-02T00:00:00Z' }]);
      }
      if (url === `/api/${opId}/approve` && method === 'POST') {
        return jsonResponse({ code: 'CONFLICT_STATE', detail: 'state changed' }, 409);
      }
      return jsonResponse({}, 404);
    };

    const { root, cleanup, approveBtn } = await mountAutoRefreshWork();

    const countBefore = pendingFetchCount;
    await approveBtn.click();
    await new Promise(r => setTimeout(r, 15));

    capturedIntervalFn();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(pendingFetchCount, countBefore, 'Auto-refresh must not wipe inline decision error');

    const refreshBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh')[0];
    await refreshBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(pendingFetchCount, countBefore + 1, 'Manual refresh must reload after clearing error state');
    cleanup?.();
  } finally {
    globalThis.setInterval = origSetInterval;
    globalThis.clearInterval = origClearInterval;
  }
}));

test('step-up wrong token and 429 throttle preserve input/buttons, while expired 401 and SESSION_RELOAD_REQUIRED recover cleanly', veridgerCase('SSH_PORTAL-TC-UI-0246', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('stepup-err-csrf');
  const opId = '8'.repeat(48);
  let reauthMode = 'wrong-token';
  let sessionAlive = true;
  const sessionUpdates = [];

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/session') {
      return jsonResponse({ mode: 'token', authenticated: sessionAlive, csrfToken: sessionAlive ? 'stepup-err-csrf' : null });
    }
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
    if (url.startsWith('/api/pending')) {
      return jsonResponse([{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'whoami', createdAt: '2026-12-02T00:00:00Z' }]);
    }
    if (url === `/api/${opId}/approve` && method === 'POST') {
      return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      if (reauthMode === 'wrong-token') {
        return jsonResponse({ code: 'UNAUTHENTICATED', detail: 'Invalid admin token' }, 401);
      }
      if (reauthMode === 'throttle') {
        return jsonResponse({ code: 'TOO_MANY_REQUESTS', detail: 'Try again later' }, 429);
      }
      if (reauthMode === 'expired') {
        sessionAlive = false;
        return jsonResponse({ code: 'UNAUTHENTICATED', detail: 'Session expired' }, 401);
      }
      return htmlResponse('<!doctype html><html lang="en"><body>Proxy Login</body></html>', 200);
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderWorkView(root, {
    session: { mode: 'token', authenticated: true },
    onSessionUpdated: s => sessionUpdates.push(s),
    registerCleanup: () => {},
    isStale: () => false,
  });

  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 15));

  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  const pwInput = cardFeedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  const verifyBtn = cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn);

  // 1. Wrong token (401 with session still alive) preserves prompt controls and renders inline error + toast
  pwInput.value = 'wrong-token';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password').length, 1, 'Wrong token must preserve password input');
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry').length, 1, 'Wrong token must preserve Verify button');
  assert.ok(cardFeedback.queryAll(n => n.className.includes('step-up-error'))[0].children.length > 0);
  assert.ok(toastRegion.children.some(n => n.className.includes('error')));

  // 2. 429 throttle also preserves prompt controls
  toastRegion.replaceChildren();
  reauthMode = 'throttle';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password').length, 1, '429 throttle must preserve password input');
  assert.ok(toastRegion.children.some(n => n.className.includes('error')));

  // 3. 401 with expired session tears down prompt, syncs session chrome, and renders Sign-in CTA
  reauthMode = 'expired';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password').length, 0);
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'A' && n.textContent === 'Sign in again').length, 1);
  assert.equal(sessionUpdates.at(-1)?.authenticated, false);

  // 4. SESSION_RELOAD_REQUIRED during reauth tears down prompt and renders Reload page CTA
  sessionAlive = true;
  reauthMode = 'reload';
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 15));
  const verifyBtn2 = cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  await verifyBtn2.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Reload page').length, 1);
}));

test('work view step-up checks live session expiry before mounting prompt and mutually locks Approve/Deny during Verify', veridgerCase('SSH_PORTAL-TC-UI-0247', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('live-stepup-csrf');
  const opId = '9'.repeat(48);
  let sessionAuthenticated = false;
  let resolveReauth;
  const sessionUpdates = [];

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/session') {
      return jsonResponse({ mode: 'oidc', authenticated: sessionAuthenticated, csrfToken: sessionAuthenticated ? 'live-stepup-csrf' : null });
    }
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 1 });
    if (url.startsWith('/api/pending')) {
      return jsonResponse([{ id: opId, targetId: 'alpha', kind: 'command', state: 'pending', command: 'id', createdAt: '2026-12-02T00:00:00Z' }]);
    }
    if (url === `/api/${opId}/approve` && method === 'POST') {
      return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      return new Promise(resolve => {
        resolveReauth = () => resolve(jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'new-csrf' }));
      });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderWorkView(root, {
    session: { mode: 'token', authenticated: true },
    onSessionUpdated: s => sessionUpdates.push(s),
    registerCleanup: () => {},
    isStale: () => false,
  });

  // Case A: live probeSession reports authenticated=false -> skips Step-Up input and renders OIDC Sign-in CTA
  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  const denyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Deny')[0];
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 20));
  const cardFeedback = root.queryAll(n => n.className === 'card-feedback' && n.parentNode?.tagName === 'ARTICLE')[0];
  assert.equal(cardFeedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password').length, 0);
  const signInLink = cardFeedback.queryAll(n => n.tagName === 'A' && n.textContent === 'Sign in again')[0];
  assert.ok(signInLink && signInLink.href === '/oauth2/authorization/oidc');
  assert.equal(sessionUpdates.at(-1)?.authenticated, false);

  // Case B: live session alive (token mode) -> clicking Verify & Retry mutually disables Approve and Deny while in flight
  sessionAuthenticated = true;
  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'live-stepup-csrf' });
    if (url === `/api/${opId}/approve` && method === 'POST') return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
    if (url === '/api/session/reauth' && method === 'POST') {
      return new Promise(resolve => {
        resolveReauth = () => resolve(jsonResponse({ code: 'UNAUTHENTICATED' }, 401));
      });
    }
    return jsonResponse({}, 404);
  };
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 20));
  const verifyBtn = cardFeedback.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(verifyBtn);
  const clickPromise = verifyBtn.click();
  await new Promise(r => setTimeout(r, 5));
  assert.equal(approveBtn.disabled, true, 'Approve must be disabled while Verify & Retry is in flight');
  assert.equal(denyBtn.disabled, true, 'Deny must be disabled while Verify & Retry is in flight');
  resolveReauth();
  await clickPromise;
  await new Promise(r => setTimeout(r, 15));
  assert.equal(approveBtn.disabled, false);
  assert.equal(denyBtn.disabled, false);
}));

test('work view aborts prior in-flight load on superseded target change and aborts on route leave', veridgerCase('SSH_PORTAL-TC-UI-0248', async () => {
  toastRegion.replaceChildren();
  const pendingSignals = [];
  let loadCount = 0;

  globalThis.fetch = async (url, opts = {}) => {
    if (url.startsWith('/api/pending')) {
      pendingSignals.push(opts.signal);
      const current = loadCount++;
      if (current === 1) {
        return new Promise((_, reject) => {
          opts.signal.addEventListener('abort', () => {
            const err = new Error('aborted');
            err.name = 'AbortError';
            reject(err);
          });
        });
      }
      return jsonResponse([]);
    }
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 0 });
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }, { id: 'beta', os: 'linux' }] });
    return jsonResponse({}, 404);
  };

  let cleanupFn = null;
  const routeController = new AbortController();
  const root = new FakeElement('div');
  await renderWorkView(root, {
    registerCleanup: fn => { cleanupFn = fn; },
    isStale: () => routeController.signal.aborted,
    signal: routeController.signal,
  });
  assert.equal(pendingSignals.length, 1);

  const targetSelect = root.queryAll(n => n.tagName === 'SELECT')[0];
  targetSelect.value = 'alpha';
  targetSelect.dispatch('change');
  await new Promise(r => setTimeout(r, 5));
  assert.equal(pendingSignals.length, 2);
  assert.equal(pendingSignals[1].aborted, false);

  // Changing target again aborts superseded in-flight request cleanly
  targetSelect.value = 'beta';
  targetSelect.dispatch('change');
  await new Promise(r => setTimeout(r, 15));
  assert.equal(pendingSignals.length, 3);
  assert.equal(pendingSignals[1].aborted, true, 'Superseded target filter change must abort previous load');
  assert.equal(toastRegion.children.some(n => n.className.includes('error')), false);

  // Route leave aborts in-flight fetch cleanly
  const routeCtrl2 = new AbortController();
  let leaveSignal = null;
  globalThis.fetch = async (url, opts = {}) => {
    if (url.startsWith('/api/pending')) leaveSignal = opts.signal;
    return new Promise((_, reject) => {
      opts.signal.addEventListener('abort', () => {
        const err = new Error('aborted');
        err.name = 'AbortError';
        reject(err);
      });
    });
  };
  const root2 = new FakeElement('div');
  const pending2 = renderWorkView(root2, {
    registerCleanup: () => {},
    isStale: () => routeCtrl2.signal.aborted,
    signal: routeCtrl2.signal,
  });
  await new Promise(r => setTimeout(r, 5));
  assert.ok(leaveSignal && !leaveSignal.aborted);
  routeCtrl2.abort();
  await pending2;
  assert.equal(leaveSignal.aborted, true);
  cleanupFn?.();
}));

test('work view handles inspectSource success/error, refresh, unknown metric, generic errors, and 401 probe fallback', veridgerCase('SSH_PORTAL-TC-UI-0249', async () => {
  toastRegion.replaceChildren();
  const docListeners = new Map();
  globalThis.document.addEventListener = (t, fn) => {
    const set = docListeners.get(t) ?? new Set();
    set.add(fn);
    docListeners.set(t, set);
  };
  globalThis.document.removeEventListener = (t, fn) => {
    docListeners.get(t)?.delete(fn);
  };

  const opSrc = 'a'.repeat(48);
  const opFile = 'b'.repeat(48);
  let failSource = false;
  let failLoad = false;
  let denyErrorMode = 'conflict';
  let pendingItems = [
    { id: opSrc, targetId: 'alpha', kind: 'source', state: 'pending', remotePath: '/tmp/job.py', createdAt: '2026-12-02T00:00:00Z' },
    { id: opFile, targetId: 'beta', kind: 'download', state: 'pending', fileName: 'dump.tar', createdAt: '2026-12-02T00:00:00Z' },
  ];
  const countsSeen = [];

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/session') return jsonResponse({ detail: 'session probe failed' }, 500);
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', displayName: 'Alpha' }, { id: 'beta' }] });
    if (url.startsWith('/api/automation-metrics')) {
      if (failLoad) return jsonResponse({ detail: 'metrics unreachable' }, 503);
      return jsonResponse({ pending: pendingItems.length, queued: 1, running: 2, completed: 3, failed: 1, denied: 1, unknown: 2 });
    }
    if (url.startsWith('/api/pending')) {
      if (failLoad) return jsonResponse({ detail: 'pending unreachable' }, 503);
      return jsonResponse(pendingItems);
    }
    if (url === `/api/${opSrc}/source`) {
      if (failSource) return jsonResponse({ detail: 'source missing' }, 404);
      return jsonResponse({ launcher: 'python3', sourceBytes: 42, sourceSha256: 'abc123', source: 'print("hello")' });
    }
    if (url === `/api/${opFile}/deny` && method === 'POST') {
      if (denyErrorMode === 'conflict') return jsonResponse({ code: 'CONFLICT', detail: 'Already settled' }, 409);
      return jsonResponse({ code: 'UNAUTHENTICATED', detail: 'Expired' }, 401);
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  let cleanup;
  await renderWorkView(root, {
    session: { mode: 'token', authenticated: true },
    onPendingCountChange: n => countsSeen.push(n),
    registerCleanup: fn => { cleanup = fn; },
  });

  assert.equal(countsSeen.at(-1), 2);
  // Unknown metric box rendered when unknown > 0
  assert.equal(root.queryAll(n => n.className.includes('metric-box')).length, 7);

  // Inspect source opens inspector panel with code block
  const inspectBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Inspect source')[0];
  assert.ok(inspectBtn);
  await inspectBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.tagName === 'PRE' && n.textContent === 'print("hello")').length === 1);

  // Inspect source error shows alert and toast
  failSource = true;
  toastRegion.replaceChildren();
  await inspectBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.textContent.includes('source missing')).length > 0);
  assert.ok(toastRegion.children.some(n => n.className.includes('error')));
  failSource = false;

  // Generic 409 error on deny renders error feedback inline
  const denyBtns = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Deny');
  await denyBtns[1].click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.textContent.includes('Already settled')).length > 0);

  // 401 without payload.authenticated falls back to probeSession (which fails -> default unauthenticated login link)
  denyErrorMode = 'unauth';
  await denyBtns[1].click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.tagName === 'A' && n.href === '/login').length >= 1);

  // Refresh button reloads and handles load error cleanly
  const refreshBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh')[0];
  failLoad = true;
  await refreshBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.textContent.includes('unreachable')).length > 0);

  // Empty pending list renders empty state and reports 0
  failLoad = false;
  pendingItems = [];
  await refreshBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(countsSeen.at(-1), 0);
  cleanup?.();
}));

test('renderPendingList clears stale activePrompts when rebuilding cards so auto-refresh continues', veridgerCase('SSH_PORTAL-TC-UI-0260', async () => {
  const opA = 'c'.repeat(48);
  const opB = 'd'.repeat(48);
  let pendingItems = [
    { id: opA, targetId: 'alpha', kind: 'command', state: 'pending', command: 'echo A', createdAt: '2026-12-02T00:00:00Z' },
    { id: opB, targetId: 'beta', kind: 'command', state: 'pending', command: 'echo B', createdAt: '2026-12-02T00:00:00Z' },
  ];
  let pendingFetches = 0;
  let intervalCb = null;
  const origSetInterval = globalThis.setInterval;
  const origClearInterval = globalThis.clearInterval;
  globalThis.setInterval = fn => { intervalCb = fn; return 77; };
  globalThis.clearInterval = () => {};
  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha' }, { id: 'beta' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: pendingItems.length, queued: 0, running: 0, completed: 0, failed: 0, denied: 0, unknown: 0 });
    if (url.startsWith('/api/pending')) {
      pendingFetches += 1;
      return jsonResponse(pendingItems);
    }
    if (url === `/api/${opB}/approve` && method === 'POST') {
      return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', detail: 'reauth' }, 403);
    }
    if (url === `/api/${opA}/approve` && method === 'POST') {
      pendingItems = [pendingItems[1]];
      return jsonResponse({ ok: true });
    }
    return jsonResponse({});
  };
  try {
    const root = new FakeElement('div');
    let cleanup;
    await renderWorkView(root, {
      session: { mode: 'token', authenticated: true },
      onPendingCountChange: () => {},
      registerCleanup: fn => { cleanup = fn; },
    });
    const autoRefresh = root.queryAll(n => n.id === 'work-auto-refresh')[0];
    assert.ok(autoRefresh, 'work-auto-refresh checkbox must exist');
    autoRefresh.checked = true;
    autoRefresh.dispatch('change');
    assert.equal(typeof intervalCb, 'function', 'auto-refresh interval must register when enabled');

    const approveBtns = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve');
    await approveBtns[1].click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(root.queryAll(n => n.className.includes('step-up-prompt')).length, 1);

    const beforeRefresh = pendingFetches;
    await approveBtns[0].click();
    await new Promise(r => setTimeout(r, 15));
    assert.ok(pendingFetches > beforeRefresh);

    const beforeTick = pendingFetches;
    await intervalCb?.();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(pendingFetches, beforeTick + 1, 'auto-refresh tick must resume after pending list rebuild discarded stale prompt DOM');
    cleanup?.();
  } finally {
    globalThis.setInterval = origSetInterval;
    globalThis.clearInterval = origClearInterval;
  }
}));
