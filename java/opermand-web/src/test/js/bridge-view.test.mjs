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
