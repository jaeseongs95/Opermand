import assert from 'node:assert/strict';
import test from 'node:test';

class FakeElement {
  constructor(tag) {
    this.tagName = tag.toUpperCase();
    this.children = [];
    this.attributes = new Map();
    this.dataset = {};
    this.disabled = false;
    this.isConnected = true;
    this.listeners = new Map();
    this.value = '';
    this.textContent = '';
    this.className = '';
    this.hidden = false;
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'value') this.value = String(v);
    if (k === 'id') this.id = String(v);
    if (k === 'hidden') this.hidden = true;
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) {
    this.attributes.delete(k);
    if (k === 'hidden') this.hidden = false;
  }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  async click() {
    for (const fn of this.listeners.get('click') || []) {
      await fn({ preventDefault: () => {} });
    }
  }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  scrollIntoView() {}
  focus() {}
  queryAll(pred) {
    const out = [];
    const walk = node => {
      if (!(node instanceof FakeElement)) return;
      if (pred(node)) out.push(node);
      for (const ch of node.children) walk(ch);
    };
    walk(this);
    return out;
  }
}

globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: () => null,
  addEventListener: () => {},
  removeEventListener: () => {},
};

const { renderUpdatesView } = await import('../../main/resources/static/assets/updates-view.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

test('renderUpdatesView shows versions, supports two-step confirmation, step-up reauth, and refresh', async () => {
  const calls = [];
  let updateAttempt = 0;
  let notifiedVersion = null;
  let cleanupFn = null;

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    calls.push({ method, url, body: opts?.body ? JSON.parse(opts.body) : null });
    if (method === 'GET' && url.startsWith('/api/version')) {
      return jsonResponse({
        currentVersion: '4.3.4',
        latestVersion: '4.4.0',
        updateAvailable: true,
        status: 'update_available',
        releaseUrl: 'https://github.com/jaeseongs95/Opermand/releases/tag/v4.4.0',
        checkedAt: '2026-12-06T12:00:00Z',
        selfUpdateSupported: true,
        selfUpdateReason: null,
      });
    }
    if (method === 'POST' && url === '/api/version/update') {
      updateAttempt++;
      if (updateAttempt === 1) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', detail: 'Reauth required' }, 403);
      }
      return jsonResponse({ status: 'RESTARTING', fromVersion: '4.3.4', toVersion: '4.4.0', restartScheduled: true });
    }
    if (method === 'POST' && url === '/api/session/reauth') {
      return jsonResponse({ ok: true, csrfToken: 'fresh-csrf' });
    }
    if (method === 'GET' && url === '/api/session') {
      return jsonResponse({ authenticated: true, mode: 'token' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderUpdatesView(root, {
    registerCleanup: fn => { cleanupFn = fn; },
    session: { mode: 'token' },
    onVersionUpdated: ver => { notifiedVersion = ver; },
  });

  assert.equal(notifiedVersion?.latestVersion, '4.4.0');
  const applyBtn = root.queryAll(n => n.id === 'updates-apply-btn')[0];
  const cancelBtn = root.queryAll(n => n.id === 'updates-cancel-btn')[0];
  assert.ok(applyBtn);
  assert.equal(cancelBtn.hidden, true);

  // First click enters confirmation state without calling /api/version/update
  await applyBtn.click();
  assert.equal(cancelBtn.hidden, false);
  assert.equal(calls.some(c => c.url === '/api/version/update'), false);

  // Cancel resets confirmation state cleanly
  await cancelBtn.click();
  assert.equal(cancelBtn.hidden, true);
  assert.equal(applyBtn.textContent, 'Update now');

  // Two clicks trigger update -> step-up prompt -> token reauth -> retry succeeds
  await applyBtn.click();
  await applyBtn.click();
  await new Promise(r => setTimeout(r, 15));
  const tokenInput = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'password')[0];
  const verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(tokenInput && verifyBtn);
  tokenInput.value = 'admin-secret-token';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 15));

  assert.equal(calls.filter(c => c.url === '/api/version/update').length, 2);
  assert.equal(calls.some(c => c.url === '/api/session/reauth'), true);
  cleanupFn?.();

  // Manual check triggers ?refresh=1
  const checkBtn = root.queryAll(n => n.id === 'updates-check-btn')[0];
  await checkBtn.click();
  await new Promise(r => setTimeout(r, 10));
  assert.equal(calls.some(c => c.url === '/api/version?refresh=1'), true);
});

test('renderUpdatesView explains unsupported self-update environments, blocks unsafe release URLs, and handles fetch errors', async () => {
  globalThis.fetch = async () => jsonResponse({
    currentVersion: '4.3.4',
    latestVersion: '4.4.0',
    updateAvailable: true,
    status: 'update_available',
    releaseUrl: 'javascript:alert(1)',
    checkedAt: '2026-12-06T12:00:00Z',
    selfUpdateSupported: false,
    selfUpdateReason: 'WINDOWS_SERVICE_MANUAL_UPDATE',
  });

  const root = new FakeElement('div');
  await renderUpdatesView(root);
  assert.equal(root.queryAll(n => n.id === 'updates-apply-btn').length, 0);
  assert.equal(root.queryAll(n => n.id === 'updates-notes-link').length, 0);
  assert.equal(
    root.queryAll(n => (n.textContent || '').includes('Windows Service installations must be updated manually.')).length > 0,
    true
  );

  globalThis.fetch = async () => { throw new Error('network down'); };
  let errNotified = false;
  await renderUpdatesView(root, { onVersionUpdated: v => { errNotified = Boolean(v?.__error); } });
  assert.equal(errNotified, true);
  assert.equal(root.queryAll(n => (n.textContent || '').includes('Version unavailable')).length > 0, true);
});

test('renderUpdatesView ignores stale out-of-order version responses and errors after manual refresh', async () => {
  let resolveSlowInitial;
  const updates = [];
  globalThis.fetch = async url => {
    if (url === '/api/version') {
      return new Promise(resolve => {
        resolveSlowInitial = resolve;
      });
    }
    if (url === '/api/version?refresh=1') {
      return jsonResponse({
        currentVersion: '4.3.4',
        latestVersion: '4.5.0',
        updateAvailable: true,
        status: 'update_available',
        releaseUrl: 'https://github.com/jaeseongs95/Opermand/releases/tag/v4.5.0',
        checkedAt: '2026-12-07T12:00:00Z',
        selfUpdateSupported: true,
        selfUpdateReason: null,
      });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  const initialRender = renderUpdatesView(root, { onVersionUpdated: v => updates.push(v) });
  await new Promise(r => setTimeout(r, 5));

  // Trigger manual refresh before the slow initial cached fetch settles
  const checkBtn = root.queryAll(n => n.id === 'updates-check-btn')[0];
  assert.ok(checkBtn);
  await checkBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(updates.at(-1)?.latestVersion, '4.5.0');
  assert.equal(root.queryAll(n => n.id === 'updates-apply-btn').length, 1);

  // Now the stale initial response resolves with older "up_to_date" data -> must be ignored
  resolveSlowInitial(jsonResponse({
    currentVersion: '4.3.4',
    latestVersion: '4.3.4',
    updateAvailable: false,
    status: 'up_to_date',
    checkedAt: '2026-12-07T11:00:00Z',
    selfUpdateSupported: true,
  }));
  await initialRender;
  await new Promise(r => setTimeout(r, 15));

  assert.equal(updates.at(-1)?.latestVersion, '4.5.0', 'Stale initial response must not overwrite newer onVersionUpdated');
  assert.equal(root.queryAll(n => n.id === 'updates-apply-btn').length, 1, 'Stale initial response must not remove apply button');
});

test('renderUpdatesView detects version rollback after restart downtime and surfaces rollback error instead of success', async () => {
  let versionCalls = 0;
  let sessionCalls = 0;
  let cleanupFn = null;
  const origSetInterval = globalThis.setInterval;
  const scheduled = [];
  globalThis.setInterval = fn => {
    scheduled.push(fn);
    return scheduled.length;
  };
  try {
    globalThis.fetch = async (url, opts = {}) => {
      if (url.startsWith('/api/version') && (opts.method || 'GET') === 'GET') {
        versionCalls += 1;
        return jsonResponse({
          currentVersion: '4.3.4',
          latestVersion: '4.4.0',
          updateAvailable: true,
          status: 'update_available',
          checkedAt: '2026-12-07T12:00:00Z',
          selfUpdateSupported: true,
        });
      }
      if (url === '/api/version/update') {
        return jsonResponse({ status: 'RESTARTING', fromVersion: '4.3.4', toVersion: '4.4.0', restartScheduled: true });
      }
      if (url === '/api/session') {
        sessionCalls += 1;
        if (sessionCalls === 1) throw new Error('Connection refused while restarting');
        return jsonResponse({ mode: 'token', authenticated: true });
      }
      return jsonResponse({}, 404);
    };

    const root = new FakeElement('div');
    await renderUpdatesView(root, { registerCleanup: fn => { cleanupFn = fn; }, isStale: () => false });
    const applyBtn = root.queryAll(n => n.id === 'updates-apply-btn')[0];
    await applyBtn.click();
    await applyBtn.click();
    await new Promise(r => setTimeout(r, 10));

    assert.equal(scheduled.length, 1);
    await scheduled[0](); // Poll 1: downtime error
    await scheduled[0](); // Poll 2: comes back up still on 4.3.4 -> rollback error

    const alerts = root.queryAll(n => n.getAttribute('role') === 'alert').map(n => n.textContent);
    assert.ok(alerts.some(t => t.includes('4.3.4') && t.includes('4.4.0')));
    assert.equal(alerts.some(t => t.includes('restarted cleanly')), false);
    assert.ok(versionCalls >= 2);
  } finally {
    cleanupFn?.();
    globalThis.setInterval = origSetInterval;
  }
});

test('renderUpdatesView propagates route AbortSignal and cancels in-flight version fetch on route leave', async () => {
  let capturedSignal = null;
  const routeController = new AbortController();
  globalThis.fetch = async (url, opts = {}) => {
    capturedSignal = opts.signal;
    return new Promise((_, reject) => {
      opts.signal.addEventListener('abort', () => {
        const err = new Error('aborted');
        err.name = 'AbortError';
        reject(err);
      });
    });
  };
  const root = new FakeElement('div');
  const pending = renderUpdatesView(root, {
    registerCleanup: () => {},
    isStale: () => routeController.signal.aborted,
    signal: routeController.signal,
  });
  await new Promise(r => setTimeout(r, 5));
  assert.ok(capturedSignal && !capturedSignal.aborted);
  routeController.abort();
  await pending;
  assert.equal(capturedSignal.aborted, true);
  assert.equal(root.queryAll(n => n.getAttribute('role') === 'alert').length, 0);
});
