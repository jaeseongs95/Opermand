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
  matchesSelector(selector) {
    const attrMatch = selector.match(/^([a-z0-9-]*)\[([^=\]]+)(?:="([^"]*)")?\]$/i);
    if (attrMatch) {
      const [, tag, attr, val] = attrMatch;
      if (tag && this.tagName !== tag.toUpperCase()) return false;
      const actual = this.getAttribute(attr);
      return val === undefined ? actual !== null : actual === val;
    }
    const parts = selector.split('.');
    const tag = parts[0];
    const classes = parts.slice(1).filter(Boolean);
    if (tag && this.tagName !== tag.toUpperCase()) return false;
    const myClasses = String(this.className || '').split(/\s+/).filter(Boolean);
    return classes.every((c) => myClasses.includes(c));
  }

  querySelector(selector) {
    for (const child of this.children) {
      if (!(child instanceof FakeElement)) continue;
      if (child.matchesSelector(selector)) return child;
      const nested = child.querySelector(selector);
      if (nested) return nested;
    }
    return null;
  }

  querySelectorAll(selector) {
    const out = [];
    for (const child of this.children) {
      if (!(child instanceof FakeElement)) continue;
      if (child.matchesSelector(selector)) out.push(child);
      out.push(...child.querySelectorAll(selector));
    }
    return out;
  }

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

test('renderOAuthView step-up reauth automatically retries consent POST without lock deadlock', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-4');
  let consentPostCount = 0;
  let reauthCount = 0;
  let assignedUrl = null;
  globalThis.location = { assign: url => { assignedUrl = url; } };

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') {
      return jsonResponse({
        pending: true,
        clientId: 'oc_stepup_1',
        clientName: 'StepUp Client',
        registrationKind: 'MANUAL',
        redirectUri: 'http://127.0.0.1:4567/cb',
        redirectHost: '127.0.0.1',
        resourceUri: 'https://mcp.example/mcp',
        scopes: ['mcp:tools'],
        suggestedOwnerId: 'oauth:stepup-1',
        expiresAt: '2026-12-09T01:00:00Z',
      });
    }
    if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
    if (url === '/api/session' && method === 'GET') return jsonResponse({ authenticated: true, mode: 'token' });
    if (url === '/api/session/reauth' && method === 'POST') {
      reauthCount += 1;
      return jsonResponse({ authenticated: true, mode: 'token' });
    }
    if (url === '/api/oauth/consent/current' && method === 'POST') {
      consentPostCount += 1;
      if (consentPostCount === 1) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', message: 'Step-up required' }, 403);
      }
      return jsonResponse({ redirectUrl: 'http://127.0.0.1:4567/cb?code=after_stepup' });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  let cleanupFn = null;
  await renderOAuthView(root, { registerCleanup: fn => { cleanupFn = fn; }, session: { authenticated: true, mode: 'token' } });

  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.type === 'button')[0];
  await approveBtn.click();
  await flush();
  await flush();

  // Step-up prompt must be mounted with password input and verify button
  const tokenInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  assert.ok(tokenInput, 'step-up token input must be rendered');
  const stepUpBtns = root.queryAll(n => n.tagName === 'BUTTON' && n.className.includes('small'));
  const verifyBtn = stepUpBtns[0];
  assert.ok(verifyBtn, 'step-up verify button must be rendered');

  tokenInput.value = 'admin-secret-token';
  await verifyBtn.click();
  await flush();
  await flush();

  assert.equal(reauthCount, 1, 'reauth endpoint must be called once');
  assert.equal(consentPostCount, 2, 'consent POST must be automatically retried after step-up reauth');
  assert.equal(assignedUrl, 'http://127.0.0.1:4567/cb?code=after_stepup');

  cleanupFn?.();
});

test('renderOAuthView follows dom.js contracts for createEmptyState, makeCopyButton, closePanel, and makeStatusPill', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-5');

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') return jsonResponse({ pending: false });
    if (url === '/api/oauth/clients' && method === 'GET') {
      return jsonResponse({
        clients: [
          { clientId: 'oc_act', clientName: 'Active', registrationKind: 'MANUAL', tokenEndpointAuthMethod: 'none', revokedAt: null },
          { clientId: 'oc_rev', clientName: 'Revoked', registrationKind: 'MANUAL', tokenEndpointAuthMethod: 'none', revokedAt: '2026-12-09T00:00:00Z' },
        ],
      });
    }
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') {
      return jsonResponse({
        keys: [
          { keyId: 'ok_1', state: 'ACTIVE', createdAt: '2026-12-09T00:00:00Z' },
          { keyId: 'ok_2', state: 'VERIFY_ONLY', createdAt: '2026-12-09T00:00:00Z' },
          { keyId: 'ok_3', state: 'RETIRED', createdAt: '2026-12-09T00:00:00Z' },
        ],
      });
    }
    if (url === '/api/oauth/clients' && method === 'POST') {
      return jsonResponse({
        client: { clientId: 'oc_c', clientName: 'C', registrationKind: 'MANUAL', tokenEndpointAuthMethod: 'client_secret_post', revokedAt: null },
        clientSecret: 'ocs_copy_me',
      }, 201);
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderOAuthView(root, {});

  // Empty state for connections must pass { title } so <strong> renders inside .empty-state
  const emptyStates = root.queryAll(n => n.className === 'empty-state');
  assert.equal(emptyStates.length, 1);
  const strongInEmpty = emptyStates[0].queryAll(n => n.tagName === 'STRONG');
  assert.equal(strongInEmpty.length, 1, 'createEmptyState must receive { title } object');
  assert.ok(strongInEmpty[0].textContent.length > 0);

  // Status pills must map to ok / warn / danger / neutral classes
  const pills = root.queryAll(n => n.className.includes('status-pill'));
  assert.ok(pills.some(p => p.className.includes('status-pill ok')), 'active pill must have ok class');
  assert.ok(pills.some(p => p.className.includes('status-pill danger')), 'revoked pill must have danger class');
  assert.ok(pills.some(p => p.className.includes('status-pill warn')), 'VERIFY_ONLY pill must have warn class');

  // Submit client to check secret banner makeCopyButton + t('closePanel')
  const clientForm = root.queryAll(n => n.tagName === 'FORM')[1];
  const inputs = clientForm.queryAll(n => n.tagName === 'INPUT');
  inputs[0].value = 'CopyCheck';
  inputs[1].value = 'https://a.example/cb';
  await clientForm.dispatch('submit');
  await flush();

  const secretSlot = root.queryAll(n => n.className === 'oauth-client-secret-slot')[0];
  const secretBtns = secretSlot.queryAll(n => n.tagName === 'BUTTON');
  assert.equal(secretBtns.length, 2, 'copy + close buttons must render');
  assert.equal(secretBtns[0].className, 'btn secondary small', 'makeCopyButton must preserve default button class');
  assert.equal(secretBtns[1].textContent, 'Close', 'dismiss button must use t(closePanel)');
});

test('renderOAuthView places consent card before status card when pending, and status card first when idle', async () => {
  const { renderOAuthView } = await import('../../main/resources/static/assets/oauth-view.js');
  const runCase = async (pending) => {
    const prevFetch = globalThis.fetch;
    globalThis.fetch = async (url) => {
      if (url === '/api/oauth/policy') return jsonResponse(basePolicy(true));
      if (url === '/api/oauth/consent/current') {
        return jsonResponse(pending ? {
          pending: true, clientId: 'oc_order_1', clientName: 'Order Client',
          redirectUri: 'http://127.0.0.1:4321/cb', redirectHost: '127.0.0.1',
          registrationKind: 'DCR', scopes: ['mcp:tools'],
          suggestedOwnerId: 'oauth:order-client', expiresAt: '2026-12-10T01:00:00Z',
        } : { pending: false });
      }
      if (url === '/api/oauth/clients') return jsonResponse({ clients: [] });
      if (url === '/api/oauth/connections') return jsonResponse({ connections: [] });
      if (url === '/api/oauth/keys') return jsonResponse({ keys: [] });
      return jsonResponse({});
    };
    try {
      const root = document.createElement('div');
      await renderOAuthView(root, { registerCleanup: () => {}, isStale: () => false });
      const contentSlot = root.children[1];
      return {
        sectionOrder: contentSlot.children.map((c) => c.getAttribute('data-oauth-section')),
        hasConsentKv: Boolean(contentSlot.querySelector('section[data-oauth-section="consent"]')?.querySelector('dl.kv-list')),
        hasStatusCard: Boolean(contentSlot.querySelector('section[data-oauth-section="status"]')),
      };
    } finally {
      globalThis.fetch = prevFetch;
    }
  };

  const withConsent = await runCase(true);
  assert.equal(withConsent.sectionOrder[0], 'consent');
  assert.equal(withConsent.sectionOrder[1], 'status');
  assert.equal(withConsent.hasConsentKv, true);
  assert.equal(withConsent.hasStatusCard, true);

  const withoutConsent = await runCase(false);
  assert.equal(withoutConsent.sectionOrder[0], 'status');
  assert.equal(withoutConsent.hasConsentKv, false);
  assert.equal(withoutConsent.hasStatusCard, true);
});
