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
    this.href = '';
    this.type = '';
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'value') this.value = String(v);
    if (k === 'href') this.href = String(v);
    if (k === 'type') this.type = String(v);
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) { this.attributes.delete(k); }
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
};

const { renderWorkView } = await import('../../main/resources/static/assets/work-view.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

test('work view retries /deny after step-up reauth when Deny triggered OWNER_REAUTH_REQUIRED', async () => {
  const opId = 'c'.repeat(48);
  const postedPaths = [];
  let stepUpRefreshed = false;

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (method === 'POST') {
      postedPaths.push(url);
    }
    if (url === '/api/session') {
      return jsonResponse({ mode: 'token', authenticated: true });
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
      return jsonResponse({ mode: 'token', authenticated: true, stepUpFresh: true });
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
  await new Promise(r => setTimeout(r, 10));

  const pwInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  const verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn, 'Expected step-up prompt controls after 403 OWNER_REAUTH_REQUIRED');
  pwInput.value = 'admin-token-0123456789';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 10));

  assert.deepEqual(postedPaths, [
    `/api/${opId}/deny`,
    '/api/session/reauth',
    `/api/${opId}/deny`,
  ]);
});

test('work view step-up prompt uses ?stepUp=1 for OIDC mode', async () => {
  const opId = 'd'.repeat(48);
  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'oidc', authenticated: true });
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

  const root = new FakeElement('div');
  await renderWorkView(root, { registerCleanup: () => {}, isStale: () => false });
  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  await approveBtn.click();
  await new Promise(r => setTimeout(r, 10));

  const oidcLink = root.queryAll(n => n.tagName === 'A' && (n.href || '').includes('/oauth2/authorization/oidc'))[0];
  assert.ok(oidcLink, 'Expected OIDC step-up link');
  assert.equal(oidcLink.href, '/oauth2/authorization/oidc?stepUp=1');
});
