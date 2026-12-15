import assert from 'node:assert/strict';
import test from 'node:test';

const rawSetTimeout = globalThis.setTimeout;
globalThis.setTimeout = (fn, ms, ...args) => {
  const handle = rawSetTimeout(fn, ms, ...args);
  if (typeof ms === 'number' && ms >= 1000) handle.unref?.();
  return handle;
};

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
    this.type = '';
    this.id = '';
    this.scrollCalls = [];
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'id') this.id = String(v);
    if (k === 'value') this.value = String(v);
    if (k === 'type') this.type = String(v);
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) { this.attributes.delete(k); }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  async click() {
    if (this.disabled) return;
    for (const fn of this.listeners.get('click') || []) {
      await fn({ preventDefault: () => {} });
    }
  }
  async dispatch(type, ev = {}) {
    for (const fn of this.listeners.get(type) || []) {
      await fn({ preventDefault: () => {}, ...ev });
    }
  }
  focus() {}
  scrollIntoView(opts) { this.scrollCalls.push(opts ?? {}); }
  remove() { this.isConnected = false; }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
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

const toastRegion = new FakeElement('div');
globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: id => (id === 'toast-region' ? toastRegion : null),
  addEventListener: () => {},
  removeEventListener: () => {},
};
globalThis.confirm = () => true;

const { setCsrfToken } = await import('../../main/resources/static/assets/api.js');
const { renderDevicesView } = await import('../../main/resources/static/assets/views.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

const flush = () => new Promise(resolve => setTimeout(resolve, 20));

test('renderDevicesView handles OWNER_REAUTH_REQUIRED on issue and revoke with step-up auto-retry', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('dev-csrf-1');
  let issueStepUpDone = false;
  let revokeStepUpDone = false;
  let devices = [];
  const posted = [];

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (method === 'POST') posted.push({ url, csrf: opts.headers?.['X-CSRF-TOKEN'] ?? null });
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'dev-csrf-1' });
    if (url === '/api/devices' && method === 'GET') return jsonResponse({ devices });
    if (url === '/api/devices' && method === 'POST') {
      if (!issueStepUpDone) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      }
      devices = [{ id: 'dev-1', name: 'laptop', createdAt: '2026-12-07T00:00:00Z', revokedAt: null }];
      return jsonResponse({ id: 'dev-1', name: 'laptop', token: 'dev-secret-token-123' });
    }
    if (url === '/api/devices/dev-1/revoke' && method === 'POST') {
      if (!revokeStepUpDone) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      }
      devices = [{ id: 'dev-1', name: 'laptop', createdAt: '2026-12-07T00:00:00Z', revokedAt: '2026-12-07T01:00:00Z' }];
      return jsonResponse({ revoked: true });
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      if (!issueStepUpDone) {
        issueStepUpDone = true;
        return jsonResponse({ authenticated: true, csrfToken: 'dev-csrf-2' });
      }
      revokeStepUpDone = true;
      return jsonResponse({ authenticated: true, csrfToken: 'dev-csrf-3' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderDevicesView(root, { session: { mode: 'token', authenticated: true } });

  // Issue device -> OWNER_REAUTH_REQUIRED -> step-up -> retries POST /api/devices
  const nameInput = root.queryAll(n => n.id === 'device-name-input')[0];
  nameInput.value = 'laptop';
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await flush();

  let pwInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  let verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn, 'Expected step-up prompt on device issue');
  pwInput.value = 'admin-secret';
  await verifyBtn.click();
  await flush();

  assert.ok(root.queryAll(n => n.id === 'issued-device-token').length === 1, 'Expected issued token reveal after step-up retry');
  assert.ok(root.queryAll(n => n.className.includes('status-pill ok')).length === 1, 'Expected active status pill for issued device');

  // Revoke device -> OWNER_REAUTH_REQUIRED -> step-up -> retries POST /api/devices/dev-1/revoke
  const revokeBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Revoke')[0];
  assert.ok(revokeBtn, 'Expected Revoke button for active device');
  await revokeBtn.click();
  await flush();

  pwInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn, 'Expected step-up prompt on device revoke');
  pwInput.value = 'admin-secret';
  await verifyBtn.click();
  await flush();

  assert.equal(
    root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Revoke').length,
    0,
    'Revoked device row must not render a Revoke button'
  );
  assert.equal(
    root.queryAll(n => n.className.includes('status-pill danger')).length,
    1,
    'Revoked device row must render a danger status pill'
  );
  assert.ok(
    root.queryAll(n => n.tagName === 'TD' && n.className.includes('cell-action'))
      .some(td => td.children.some(ch => ch.textContent === '—')),
    'Revoked device action cell must render em-dash placeholder'
  );

  assert.deepEqual(
    posted.map(p => p.url),
    [
      '/api/devices',
      '/api/session/reauth',
      '/api/devices',
      '/api/devices/dev-1/revoke',
      '/api/session/reauth',
      '/api/devices/dev-1/revoke',
    ]
  );
});

test('renderDevicesView scrolls feedback into view and emits error toast on issue and revoke failures', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('dev-csrf-err');
  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/devices' && method === 'GET') {
      return jsonResponse({ devices: [{ id: 'dev-9', name: 'phone', createdAt: '2026-12-07T00:00:00Z', revokedAt: null }] });
    }
    if (url === '/api/devices' && method === 'POST') {
      return jsonResponse({ code: 'DEVICE_LIMIT', detail: 'limit reached' }, 400);
    }
    if (url === '/api/devices/dev-9/revoke' && method === 'POST') {
      return jsonResponse({ code: 'REVOKE_FAILED', detail: 'db busy' }, 500);
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderDevicesView(root, { session: { mode: 'token', authenticated: true } });

  const feedbackSlot = root.queryAll(n => n.getAttribute('aria-live') === 'polite')[0];
  assert.ok(feedbackSlot);

  // Issue error -> scroll + error toast
  root.queryAll(n => n.id === 'device-name-input')[0].value = 'tablet';
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await flush();
  assert.equal(feedbackSlot.scrollCalls.length, 1);
  assert.ok(toastRegion.children.some(n => n.className.includes('error')));

  // Revoke error -> scroll + error toast
  toastRegion.replaceChildren();
  const revokeBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Revoke')[0];
  await revokeBtn.click();
  await flush();
  assert.equal(feedbackSlot.scrollCalls.length, 2);
  assert.ok(toastRegion.children.some(n => n.className.includes('error')));
});
