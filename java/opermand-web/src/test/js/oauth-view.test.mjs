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
  allText() {
    const parts = [];
    const walk = node => {
      if (!node) return;
      if (node.textContent) parts.push(node.textContent);
      if (Array.isArray(node.children)) {
        for (const ch of node.children) walk(ch);
      }
    };
    walk(this);
    return parts.join(' ');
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
globalThis.location = { assign: () => {} };

const { setCsrfToken } = await import('../../main/resources/static/assets/api.js');
const { renderOAuthView } = await import('../../main/resources/static/assets/oauth-view.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

const flush = () => new Promise(resolve => setTimeout(resolve, 25));

function basePolicy(adminOAuthEnabled = true) {
  return {
    mcpOAuthEnabled: adminOAuthEnabled,
    adminOAuthEnabled,
    publicUrl: 'https://mcp.example/mcp',
    authorizationUrl: 'https://admin.example/oauth/authorize',
    adminMcpResourceUrl: 'https://mcp.example/mcp',
    accessTokenTtlSeconds: 900,
    refreshTokenTtlSeconds: 86400,
    authCodeTtlSeconds: 60,
    handoffTtlSeconds: 300,
    dcrEnabled: true,
    dcrMaxClients: 32,
    pruneRetentionSeconds: 86400,
    persistedToEnv: false,
    bounds: {
      minAccessTokenTtlSeconds: 60,
      maxAccessTokenTtlSeconds: 86400,
      minRefreshTokenTtlSeconds: 300,
      maxRefreshTokenTtlSeconds: 31536000,
      minAuthCodeTtlSeconds: 30,
      maxAuthCodeTtlSeconds: 600,
      minHandoffTtlSeconds: 60,
      maxHandoffTtlSeconds: 900,
      minDcrMaxClients: 1,
      maxDcrMaxClients: 10000,
      minPruneRetentionSeconds: 3600,
      maxPruneRetentionSeconds: 7776000,
    },
  };
}

test('renderOAuthView preserves one-time client_secret across reload and allows multi-URI text input', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-1');
  let clients = [];
  let createdBody = null;

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') return jsonResponse({ pending: false });
    if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients });
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
    if (url === '/api/oauth/clients' && method === 'POST') {
      createdBody = JSON.parse(opts.body);
      const item = {
        clientId: 'oc_new_1',
        clientName: createdBody.clientName,
        redirectUris: createdBody.redirectUris,
        registrationKind: 'MANUAL',
        tokenEndpointAuthMethod: createdBody.tokenEndpointAuthMethod,
        createdAt: '2026-12-09T00:00:00Z',
        createdBy: 'owner',
      };
      clients = [item];
      return jsonResponse({ client: item, clientSecret: 'ocs_one_time_secret_xyz' }, 201);
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  let cleanupFn = null;
  await renderOAuthView(root, { registerCleanup: fn => { cleanupFn = fn; } });

  const forms = root.queryAll(n => n.tagName === 'FORM');
  assert.equal(forms.length, 2, 'policy form + client form');
  const clientForm = forms[1];
  const inputs = clientForm.queryAll(n => n.tagName === 'INPUT');
  const nameInput = inputs[0];
  const redirectInput = inputs[1];
  const authSelect = clientForm.queryAll(n => n.tagName === 'SELECT')[0];

  assert.equal(redirectInput.type, 'text', 'redirect_uri input must be type=text to allow comma-separated URIs');

  nameInput.value = 'Confidential Remote Client';
  redirectInput.value = 'https://a.example/cb, http://127.0.0.1/cb';
  authSelect.value = 'client_secret_post';

  await clientForm.dispatch('submit');
  await flush();

  assert.deepEqual(createdBody.redirectUris, ['https://a.example/cb', 'http://127.0.0.1/cb']);
  const fullText = root.allText();
  assert.match(fullText, /ocs_one_time_secret_xyz/, 'one-time client_secret must survive reload after registration');
  assert.match(fullText, /oc_new_1/, 'newly created client must appear in reloaded table');

  cleanupFn?.();
});

test('renderOAuthView mutually locks approve/deny buttons during consent submission and awaits step-up prompt', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-2');
  let resolveConsentPost = null;
  let consentCalls = 0;
  let assignedUrl = null;
  globalThis.location = { assign: url => { assignedUrl = url; } };

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') {
      return jsonResponse({
        pending: true,
        clientId: 'oc_dcr_1',
        clientName: 'DCR Test Client',
        registrationKind: 'DCR',
        redirectUri: 'http://127.0.0.1:4567/cb',
        redirectHost: '127.0.0.1',
        resourceUri: 'https://mcp.example/mcp',
        scopes: ['mcp:tools', 'offline_access'],
        suggestedOwnerId: 'oauth:dcr-1',
        expiresAt: '2026-12-09T01:00:00Z',
      });
    }
    if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
    if (url === '/api/oauth/consent/current' && method === 'POST') {
      consentCalls += 1;
      return await new Promise(resolve => { resolveConsentPost = resolve; });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  const outerAbort = new AbortController();
  let cleanupFn = null;
  await renderOAuthView(root, { signal: outerAbort.signal, registerCleanup: fn => { cleanupFn = fn; } });

  const buttons = root.queryAll(n => n.tagName === 'BUTTON' && n.type === 'button');
  const approveBtn = buttons[0];
  const denyBtn = buttons[1];
  assert.ok(approveBtn && denyBtn, 'approve and deny buttons must render');

  // Trigger approve; while in-flight, deny button must also be disabled and clicking it must not fire a second POST.
  const clickPromise = approveBtn.click();
  await flush();
  assert.equal(approveBtn.disabled, true, 'approve button locked while in-flight');
  assert.equal(denyBtn.disabled, true, 'deny button mutually locked while approve is in-flight');
  await denyBtn.click();
  assert.equal(consentCalls, 1, 'second click while locked must not trigger duplicate consent POST');

  resolveConsentPost(jsonResponse({ redirectUrl: 'http://127.0.0.1:4567/cb?code=abc123' }));
  await clickPromise;
  await flush();
  assert.equal(assignedUrl, 'http://127.0.0.1:4567/cb?code=abc123');
  assert.equal(approveBtn.disabled, false);
  assert.equal(denyBtn.disabled, false);

  cleanupFn?.();
});

test('renderOAuthView renders disabled notice when adminOAuthEnabled is false', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-3');
  let fetchedClients = false;

  globalThis.fetch = async (url) => {
    if (url === '/api/oauth/policy') return jsonResponse(basePolicy(false));
    if (url === '/api/oauth/clients') {
      fetchedClients = true;
      return jsonResponse({ clients: [] });
    }
    throw new Error(`Unexpected fetch: ${url}`);
  };

  const root = new FakeElement('div');
  await renderOAuthView(root, {});
  assert.equal(fetchedClients, false, 'should not fetch clients when admin OAuth is disabled');
});
