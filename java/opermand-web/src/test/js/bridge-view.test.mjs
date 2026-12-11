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
    this.checked = false;
    this.textContent = '';
    this.className = '';
    this.hidden = false;
    this.classList = {
      toggle: () => {},
    };
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'value') this.value = String(v);
    if (k === 'id') this.id = String(v);
    if (k === 'hidden') this.hidden = true;
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) { this.attributes.delete(k); }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  async dispatch(type, ev = {}) {
    const evt = { preventDefault: () => {}, currentTarget: this, ...ev };
    for (const fn of this.listeners.get(type) || []) {
      await fn(evt);
    }
  }
  async click() {
    await this.dispatch('click');
  }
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

const { renderBridgeView } = await import('../../main/resources/static/assets/bridge-view.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

test('renderBridgeView omits release/update UI, hides duplicate BRIDGE_ADMIN_SESSION_MAX_SECONDS, and honors initialTab', async () => {
  const requestedUrls = [];
  globalThis.fetch = async url => {
    requestedUrls.push(url);
    if (url === '/api/environment') {
      return jsonResponse({
        revision: 'abcdef1234567890',
        entries: [
          { key: 'BRIDGE_DISPLAY_NAME', value: 'Opermand', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_HOST_KEY_MODE', value: 'strict', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_ADMIN_SESSION_IDLE_SECONDS', value: '1800', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_ADMIN_SESSION_MAX_SECONDS', value: '86400', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_REQUEST_CAPACITY', value: '100', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_QUEUE_CAPACITY', value: '20', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_MAX_CONCURRENCY', value: '2', editable: true, secret: false, configured: true },
        ],
      });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderBridgeView(root, { initialTab: 'capacity' });

  // Bridge view must not fetch /api/version or render update buttons (moved to /updates)
  assert.equal(requestedUrls.includes('/api/version'), false);
  assert.equal(root.queryAll(n => n.id === 'bridge-update-btn').length, 0);

  // Duplicate session max lifetime key must not render as an editable field in /bridge
  const renderedKeys = root.queryAll(n => n.className === 'env-field-key').map(n => n.textContent);
  assert.equal(renderedKeys.includes('BRIDGE_ADMIN_SESSION_MAX_SECONDS'), false);
  assert.equal(renderedKeys.includes('BRIDGE_ADMIN_SESSION_IDLE_SECONDS'), true);
  assert.equal(renderedKeys.includes('BRIDGE_QUEUE_CAPACITY'), true);

  // Scope links connect cleanly to /sessions and /servers?tab=capacity
  const navLinks = root.queryAll(n => n.tagName === 'A' && n.getAttribute('data-nav-path')).map(n => n.getAttribute('data-nav-path'));
  assert.equal(navLinks.includes('/sessions'), true);
  assert.equal(navLinks.includes('/servers?tab=capacity'), true);

  // initialTab='capacity' selects the Capacity tab panel
  const capTab = root.queryAll(n => n.id === 'env-tab-capacity')[0];
  const capPanel = root.queryAll(n => n.id === 'env-panel-capacity')[0];
  assert.equal(capTab.getAttribute('aria-selected'), 'true');
  assert.equal(capPanel.hidden, false);
});

test('renderBridgeView submits edited settings with revision, sends acknowledged true/false accurately, handles step-up, and aborts on route leave', async () => {
  const saves = [];
  const restarts = [];
  let needStepUp = true;
  let forceSaveError = false;
  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'bridge-csrf' });
    if (url === '/api/environment' && method === 'GET') {
      return jsonResponse({
        revision: 'rev-1234567890ab',
        entries: [{ key: 'BRIDGE_DISPLAY_NAME', value: 'Opermand', editable: true, secret: false, configured: true }],
      });
    }
    if (url === '/api/environment' && method === 'POST') {
      saves.push(JSON.parse(opts.body));
      if (forceSaveError) return jsonResponse({ code: 'ENV_SAVE_FAILED', detail: 'bad setting' }, 400);
      if (needStepUp) return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      return jsonResponse({ message: 'Saved environment cleanly.' });
    }
    if (url === '/api/environment/restart' && method === 'POST') {
      restarts.push(JSON.parse(opts.body));
      return jsonResponse({ restartRequested: false, message: 'No restart needed' });
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      needStepUp = false;
      return jsonResponse({ authenticated: true, csrfToken: 'bridge-csrf-2' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderBridgeView(root, { session: { mode: 'token', authenticated: true }, isStale: () => false });
  const input = root.queryAll(n => n.tagName === 'INPUT' && n.className === 'env-control')[0];
  assert.ok(input);
  input.value = 'Opermand-Prod';
  await input.dispatch('input');

  const form = root.queryAll(n => n.tagName === 'FORM')[0];
  await form.dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(saves.length, 1, 'Expected first /api/environment POST');

  const pwInput = root.queryAll(n => n.tagName === 'INPUT' && (n.type === 'password' || n.attributes.get('type') === 'password'))[0];
  const verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn, 'Expected Step-Up prompt on /api/environment');
  pwInput.value = 'admin-secret';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 20));

  assert.equal(saves.length, 2);
  assert.deepEqual(saves[1], {
    expectedRevision: 'rev-1234567890ab',
    changes: { BRIDGE_DISPLAY_NAME: 'Opermand-Prod' },
    acknowledged: false,
  });

  // Checking the restart-acknowledgement checkbox must transmit acknowledged: true on save and restart
  const ackCheck = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0];
  assert.ok(ackCheck, 'Expected acknowledgement checkbox');
  ackCheck.checked = true;
  await ackCheck.dispatch('change');
  const inputAck = root.queryAll(n => n.tagName === 'INPUT' && n.className === 'env-control')[0];
  inputAck.value = 'Opermand-Acked';
  await inputAck.dispatch('input');
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(saves.length, 3);
  assert.deepEqual(saves[2], {
    expectedRevision: 'rev-1234567890ab',
    changes: { BRIDGE_DISPLAY_NAME: 'Opermand-Acked' },
    acknowledged: true,
  });

  const ackCheck2 = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0];
  ackCheck2.checked = true;
  const restartBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Restart service')[0];
  assert.ok(restartBtn);
  await restartBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(restarts.length, 1);
  assert.equal(restarts[0].acknowledged, true);

  // Error path renders alert feedback
  forceSaveError = true;
  const input2 = root.queryAll(n => n.tagName === 'INPUT' && n.className === 'env-control')[0];
  input2.value = 'Opermand-Err';
  await input2.dispatch('input');
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.ok(root.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('ENV_SAVE_FAILED')));

  // Route-leave AbortController aborts in-flight /api/environment load cleanly without rendering error alert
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
  const abortRoot = new FakeElement('div');
  const pending = renderBridgeView(abortRoot, { isStale: () => routeController.signal.aborted, signal: routeController.signal });
  await new Promise(r => setTimeout(r, 5));
  assert.ok(capturedSignal && !capturedSignal.aborted);
  routeController.abort();
  await pending;
  assert.equal(capturedSignal.aborted, true);
  assert.equal(abortRoot.queryAll(n => n.getAttribute('role') === 'alert').length, 0);
});
