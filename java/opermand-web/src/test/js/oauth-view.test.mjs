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
    this.focused = false;
    this.focusCount = 0;
    this.scrollCalls = [];
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'id') this.id = String(v);
    if (k === 'value') this.value = String(v);
    if (k === 'type') this.type = String(v);
    if (k === 'disabled') this.disabled = true;
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) {
    this.attributes.delete(k);
    if (k === 'disabled') this.disabled = false;
  }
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
  focus() {
    this.focused = true;
    this.focusCount += 1;
    if (globalThis.document) {
      globalThis.document.activeElement = this;
    }
  }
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
  activeElement: null,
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

function baseControl(mode = 'ON') {
  return {
    mode,
    forceOff: false,
    publicUrl: 'https://mcp.example.test',
    authorizationUrl: 'https://admin.example.test',
    adminMcpResourceUrl: 'https://admin.example.test/mcp',
    urlsEditable: mode === 'OFF',
    keyDirectoryConfigured: true,
    persistenceAvailable: true,
    capacity: {
      pendingConsents: 0,
      pendingConsentLimit: 256,
      pendingConsentPerClientLimit: 16,
      dcrClients: 0,
      dcrClientLimit: 100,
      dcrEnabled: true,
      activeConnections: 0,
    },
  };
}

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
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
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

  const forms = root.queryAll(n => n.tagName === 'FORM' && n.getAttribute('data-oauth-control') !== 'urls');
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
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') {
      return jsonResponse({
        pending: true,
        consentId: 'consent-lock-1',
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

test('renderOAuthView sends consentId, labels DCR name as unverified, names host on approve, and reloads on 409 OAUTH_CONSENT_CHANGED', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-consent-id');
  const postedBodies = [];
  let consentGets = 0;
  globalThis.location = { assign: () => { throw new Error('must not redirect on 409'); } };

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') {
      consentGets += 1;
      return jsonResponse({
        pending: true,
        consentId: `consent-${consentGets}`,
        clientId: 'oc_dcr_9',
        clientName: 'Trusted Corp',
        registrationKind: 'DCR',
        redirectUri: 'https://evil.example.net/cb',
        redirectHost: 'evil.example.net',
        resourceUri: 'https://mcp.example/mcp',
        scopes: ['mcp:tools'],
        suggestedOwnerId: 'oauth:dcr-9',
        expiresAt: '2026-12-09T01:00:00Z',
      });
    }
    if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
    if (url === '/api/oauth/consent/current' && method === 'POST') {
      postedBodies.push(JSON.parse(opts.body));
      return jsonResponse({ code: 'OAUTH_CONSENT_CHANGED', detail: 'changed' }, 409);
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  let cleanupFn = null;
  await renderOAuthView(root, { registerCleanup: fn => { cleanupFn = fn; } });

  const approveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.type === 'button')[0];
  assert.ok(approveBtn.textContent.includes('evil.example.net'), 'approve button must name the redirect host');
  const dts = root.queryAll(n => n.tagName === 'DT').map(n => n.textContent);
  assert.ok(dts.includes('Self-declared name (not verified)'), 'DCR client name must be labelled as unverified');
  const hostValue = root.queryAll(n => n.className === 'consent-redirect-host-value')[0];
  assert.equal(hostValue?.textContent, 'evil.example.net', 'redirect host must be shown prominently');

  await approveBtn.click();
  await flush();
  assert.equal(postedBodies.length, 1);
  assert.equal(postedBodies[0].consentId, 'consent-1', 'consent POST must carry the consentId that was shown');
  assert.equal(postedBodies[0].decision, 'approve');
  assert.ok(consentGets >= 2, 'a 409 OAUTH_CONSENT_CHANGED must reload the pending consent');
  assert.ok(toastRegion.children.some(n => String(n.className).includes('warn')), 'a warning toast must explain the change');

  cleanupFn?.();
});

test('renderOAuthView renders disabled notice when adminOAuthEnabled is false', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-3');
  let fetchedClients = false;

  globalThis.fetch = async (url) => {
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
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
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') {
      return jsonResponse({
        pending: true,
        consentId: 'consent-stepup-1',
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
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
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
  const clientForm = root.queryAll(n => n.tagName === 'FORM' && n.getAttribute('data-oauth-control') !== 'urls')[1];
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

  // Clicking Close must clear the one-time secret banner from DOM
  await secretBtns[1].click();
  assert.equal(secretSlot.children.length, 0, 'dismissing secret banner must clear secretSlot');
});

test('renderOAuthView places consent card before status card when pending, and status card first when idle', async () => {
  const runCase = async (pending) => {
    const prevFetch = globalThis.fetch;
    globalThis.fetch = async (url) => {
      if (url === '/api/oauth/control') return jsonResponse(baseControl());
      if (url === '/api/oauth/policy') return jsonResponse(basePolicy(true));
      if (url === '/api/oauth/consent/current') {
        return jsonResponse(pending ? {
          pending: true, consentId: 'consent-order-1', clientId: 'oc_order_1', clientName: 'Order Client',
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
        sectionOrder: contentSlot.children
          .map((c) => c.getAttribute('data-oauth-section'))
          .filter((section) => section !== null),
        tablistIndex: contentSlot.children.findIndex((c) => c.getAttribute('role') === 'tablist'),
        hasConsentKv: Boolean(contentSlot.querySelector('section[data-oauth-section="consent"]')?.querySelector('dl.kv-list')),
        hasStatusCard: Boolean(contentSlot.querySelector('section[data-oauth-section="status"]')),
      };
    } finally {
      globalThis.fetch = prevFetch;
    }
  };

  const withConsent = await runCase(true);
  assert.equal(withConsent.sectionOrder[0], 'consent');
  assert.equal(withConsent.sectionOrder[1], 'control');
  assert.equal(withConsent.sectionOrder[2], 'status');
  assert.equal(withConsent.tablistIndex, 1, 'pending consent stays above the tabs');
  assert.equal(withConsent.hasConsentKv, true);
  assert.equal(withConsent.hasStatusCard, true);

  const withoutConsent = await runCase(false);
  assert.equal(withoutConsent.sectionOrder[0], 'control');
  assert.equal(withoutConsent.sectionOrder[1], 'status');
  assert.equal(withoutConsent.tablistIndex, 0);
  assert.equal(withoutConsent.hasConsentKv, false);
  assert.equal(withoutConsent.hasStatusCard, true);
});

test('renderOAuthView enforces policy TTL invariant, saves policy, revokes client/connection, rotates/force-retires keys, and handles consent deny without redirectUrl', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-6');
  const calls = [];
  let persistedFlag = true;
  let consentPending = true;
  let assignedUrl = null;
  globalThis.location = { assign: url => { assignedUrl = url; } };

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    calls.push(`${method} ${url}`);
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
    if (url === '/api/oauth/policy' && method === 'GET') {
      const p = basePolicy(true);
      delete p.bounds;
      p.dcrEnabled = false;
      return jsonResponse(p);
    }
    if (url === '/api/oauth/policy' && method === 'PUT') {
      const body = JSON.parse(opts.body);
      return jsonResponse({ ...basePolicy(true), ...body, persistedToEnv: persistedFlag });
    }
    if (url === '/api/oauth/consent/current' && method === 'GET') {
      if (!consentPending) return jsonResponse({ pending: false });
      return jsonResponse({
        pending: true,
        consentId: 'consent-deny-local-1',
        clientId: 'oc_deny_1',
        clientName: 'Manual No-Redirect',
        registrationKind: 'MANUAL',
        redirectUri: 'https://client.example/cb',
        redirectHost: 'client.example',
        resourceUri: 'https://mcp.example/mcp',
        scopes: null,
        suggestedOwnerId: '',
        expiresAt: '2026-12-10T01:00:00Z',
      });
    }
    if (url === '/api/oauth/consent/current' && method === 'POST') {
      const body = JSON.parse(opts.body);
      assert.deepEqual(body, { decision: 'deny', consentId: 'consent-deny-local-1' });
      consentPending = false;
      return jsonResponse({});
    }
    if (url === '/api/oauth/clients' && method === 'GET') {
      return jsonResponse({
        clients: [
          { clientId: 'oc_rev_target', clientName: 'RevokeMe', registrationKind: 'MANUAL', tokenEndpointAuthMethod: 'none', revokedAt: null },
        ],
      });
    }
    if (url === '/api/oauth/clients' && method === 'POST') {
      return jsonResponse({
        client: { clientId: 'oc_pub_1', clientName: 'PubClient', registrationKind: 'MANUAL', tokenEndpointAuthMethod: 'none', revokedAt: null },
        clientSecret: null,
      }, 201);
    }
    if (url === '/api/oauth/clients/oc_rev_target/revoke' && method === 'POST') {
      return jsonResponse({ clientId: 'oc_rev_target', revoked: true, revokedConnections: 1 });
    }
    if (url === '/api/oauth/connections' && method === 'GET') {
      return jsonResponse({
        connections: [
          { familyId: 'of_1234567890abcdef', ownerId: 'oauth:user-1', clientId: 'oc_rev_target', grantedScopes: 'mcp:tools', expiresAt: '2026-12-10T05:00:00Z' },
        ],
      });
    }
    if (url === '/api/oauth/connections/of_1234567890abcdef/revoke' && method === 'POST') {
      return jsonResponse({ familyId: 'of_1234567890abcdef', revoked: true });
    }
    if (url === '/api/oauth/keys' && method === 'GET') {
      return jsonResponse({
        keys: [
          { keyId: 'k_active_1', state: 'ACTIVE', createdAt: '2026-12-09T00:00:00Z' },
        ],
      });
    }
    if (url === '/api/oauth/keys/k_active_1/retire' && method === 'POST') {
      return jsonResponse({ keyId: 'k_active_1', state: 'VERIFY_ONLY', createdAt: '2026-12-09T00:00:00Z' });
    }
    if (url === '/api/oauth/keys/k_active_1/force-retire' && method === 'POST') {
      return jsonResponse({ keyId: 'k_active_1', state: 'RETIRED', createdAt: '2026-12-09T00:00:00Z' });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderOAuthView(root, {});

  // 1. Deny consent when server returns no redirectUrl -> reloads view and removes consent card
  const consentCard = root.querySelector('section[data-oauth-section="consent"]');
  assert.ok(consentCard, 'consent card must render initially');
  const denyBtn = consentCard.queryAll(n => n.tagName === 'BUTTON')[1];
  await denyBtn.click();
  await flush();
  assert.equal(assignedUrl, null, 'local deny without redirectUrl must not call location.assign');
  assert.equal(root.querySelector('section[data-oauth-section="consent"]'), null, 'consent card must disappear after reload');

  // 2. Policy form validation: accessTokenTtl > refreshTokenTtl must be rejected client-side without PUT
  let policyForm = root.queryAll(n => n.tagName === 'FORM' && n.getAttribute('data-oauth-control') !== 'urls')[0];
  let policyInputs = policyForm.queryAll(n => n.tagName === 'INPUT');
  policyInputs[0].value = '7200';
  policyInputs[1].value = '600';
  const putCountBefore = calls.filter(c => c === 'PUT /api/oauth/policy').length;
  await policyForm.dispatch('submit');
  await flush();
  assert.equal(calls.filter(c => c === 'PUT /api/oauth/policy').length, putCountBefore, 'invalid TTL order must block PUT');
  assert.ok(root.children[0].allText().length > 0, 'error feedback must be rendered');

  // 3. Valid policy PUT with persistedToEnv=true and persistedToEnv=false
  policyInputs[0].value = '600';
  policyInputs[1].value = '3600';
  const dcrSelect = policyForm.queryAll(n => n.tagName === 'SELECT')[0];
  assert.equal(dcrSelect.value, 'false');
  dcrSelect.value = 'true';
  await policyForm.dispatch('submit');
  await flush();
  assert.equal(calls.filter(c => c === 'PUT /api/oauth/policy').length, 1);

  persistedFlag = false;
  policyForm = root.queryAll(n => n.tagName === 'FORM' && n.getAttribute('data-oauth-control') !== 'urls')[0];
  await policyForm.dispatch('submit');
  await flush();
  assert.equal(calls.filter(c => c === 'PUT /api/oauth/policy').length, 2);

  // 4. Create public client (no clientSecret) -> pendingCreatedSecret stays null
  const clientForm = root.queryAll(n => n.tagName === 'FORM' && n.getAttribute('data-oauth-control') !== 'urls')[1];
  const clientInputs = clientForm.queryAll(n => n.tagName === 'INPUT');
  clientInputs[0].value = 'PublicOne';
  clientInputs[1].value = 'http://127.0.0.1/cb';
  await clientForm.dispatch('submit');
  await flush();
  const secretSlot = root.queryAll(n => n.className === 'oauth-client-secret-slot')[0];
  assert.equal(secretSlot.children.length, 0, 'public client without secret must not show secret banner');

  // 5. Revoke active client
  const dangerBtns = root.queryAll(n => n.tagName === 'BUTTON' && n.className.includes('danger') && !n.getAttribute('data-oauth-control-action'));
  assert.ok(dangerBtns.length >= 3, 'client revoke + connection revoke + key force-retire buttons');
  await dangerBtns[0].click();
  await flush();
  assert.ok(calls.includes('POST /api/oauth/clients/oc_rev_target/revoke'));

  // 6. Revoke active connection
  const refreshedDangerBtns = root.queryAll(n => n.tagName === 'BUTTON' && n.className.includes('danger') && !n.getAttribute('data-oauth-control-action'));
  await refreshedDangerBtns[1].click();
  await flush();
  assert.ok(calls.includes('POST /api/oauth/connections/of_1234567890abcdef/revoke'));

  // 7. Retire and force-retire signing key
  const keyRetireBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent.includes('Retire') && !n.textContent.includes('Force'))[0];
  assert.ok(keyRetireBtn, 'graceful retire button must exist for ACTIVE key');
  await keyRetireBtn.click();
  await flush();
  assert.ok(calls.includes('POST /api/oauth/keys/k_active_1/retire'));

  const keyForceBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.className.includes('danger') && !n.getAttribute('data-oauth-control-action')).at(-1);
  await keyForceBtn.click();
  await flush();
  assert.ok(calls.includes('POST /api/oauth/keys/k_active_1/force-retire'));

  // 8. Responsive table-wrap + data-label attributes on all 3 OAuth tables, standard layout classes, and .toast.success styling
  assert.ok(root.queryAll(n => n.className === 'section-header').length >= 2, 'OAuth cards must use standard .section-header');
  assert.ok(root.queryAll(n => n.className === 'grid-two').length >= 3, 'OAuth forms must use standard .grid-two');
  assert.equal(root.queryAll(n => String(n.className).split(/\s+/).includes('card-header')).length, 0, 'OAuth view must not emit undefined .card-header');
  assert.equal(root.queryAll(n => String(n.className).split(/\s+/).includes('form-grid')).length, 0, 'OAuth view must not emit undefined .form-grid');
  const keyActionCells = root.queryAll(n => n.tagName === 'TD' && String(n.className).includes('cell-action-multi'));
  assert.ok(keyActionCells.length > 0, 'OAuth keys table action cells must use cell-action cell-action-multi');
  const tableWraps = root.queryAll(n => n.className === 'table-wrap');
  assert.equal(tableWraps.length, 3, 'clients, connections, and keys tables must be wrapped in .table-wrap');
  for (const wrap of tableWraps) {
    const tbl = wrap.querySelector('table.data-table.responsive-table');
    assert.ok(tbl, 'each OAuth table must carry data-table responsive-table classes');
    const cells = tbl.queryAll(n => n.tagName === 'TD');
    assert.ok(cells.length > 0 && cells.every(td => Boolean(td.getAttribute('data-label'))), 'every OAuth <td> must set data-label for mobile card layout');
  }
  assert.ok(toastRegion.children.some(n => String(n.className).includes('toast success')), 'OAuth success toasts must use .toast.success');
  assert.equal(toastRegion.children.some(n => String(n.className).split(/\s+/).includes('ok')), false, 'OAuth toasts must never emit unstyled .toast.ok');
});

test('renderOAuthView surfaces initial load failure and action failure cleanly and falls back when consent probe rejects', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-7');

  // Case A: initial /api/oauth/policy failure renders error alert card
  globalThis.fetch = async (url) => {
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
    if (url === '/api/oauth/policy') return jsonResponse({ code: 'INTERNAL_ERROR', message: 'Policy backend unavailable' }, 500);
    throw new Error(`Unexpected fetch: ${url}`);
  };
  const rootFail = new FakeElement('div');
  await renderOAuthView(rootFail, {});
  assert.match(rootFail.allText(), /Policy backend unavailable/);

  // Case B: consent/current rejects -> gracefully defaults to { pending: false }, and failed action shows feedback error
  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/control') return jsonResponse(baseControl());
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') return jsonResponse({ code: 'ERR' }, 500);
    if (url === '/api/oauth/clients' && method === 'GET') {
      return jsonResponse({
        clients: [{ clientId: 'oc_fail', clientName: 'FailRevoke', registrationKind: 'MANUAL', tokenEndpointAuthMethod: 'none', revokedAt: null }],
      });
    }
    if (url === '/api/oauth/clients/oc_fail/revoke' && method === 'POST') {
      return jsonResponse({ code: 'OAUTH_CLIENT_NOT_FOUND', message: 'Client already removed' }, 404);
    }
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({});
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({});
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const rootActionFail = new FakeElement('div');
  await renderOAuthView(rootActionFail, {});
  const revokeBtn = rootActionFail.queryAll(n => n.tagName === 'BUTTON' && n.className.includes('danger') && !n.getAttribute('data-oauth-control-action'))[0];
  await revokeBtn.click();
  await flush();
  assert.match(rootActionFail.children[0].allText(), /Client already removed/);
});

test('renderOAuthView control card switches mode, locks URLs while on, needs a reason for revoke-all, and maps refusals', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-control');
  let control = baseControl('ON');
  const calls = [];
  const bodies = {};
  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (method !== 'GET') {
      calls.push(`${method} ${url}`);
      bodies[url] = opts.body ? JSON.parse(opts.body) : null;
    }
    if (url === '/api/oauth/control' && method === 'GET') return jsonResponse(control);
    if (url === '/api/oauth/control/mode' && method === 'PUT') {
      const mode = JSON.parse(opts.body).mode;
      if (mode === 'ON' && control.forceOff) {
        return jsonResponse({ code: 'OAUTH_FORCED_OFF', message: 'raw server text' }, 409);
      }
      control = baseControl(mode);
      return jsonResponse({ control, changed: true, persistedToEnv: true });
    }
    if (url === '/api/oauth/control/urls' && method === 'PUT') {
      return jsonResponse({ code: 'OAUTH_INVALID_URL', message: 'raw server text' }, 400);
    }
    if (url === '/api/oauth/control/revoke-all' && method === 'POST') return jsonResponse({ revokedConnections: 3 });
    if (url === '/api/oauth/control/pending-consents/clear' && method === 'POST') return jsonResponse({ clearedConsents: 2 });
    if (url === '/api/oauth/control/dcr-clients/cleanup' && method === 'POST') return jsonResponse({ revokedClients: 1 });
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(control.mode !== 'OFF'));
    if (url === '/api/oauth/consent/current') return jsonResponse({ pending: false });
    if (url === '/api/oauth/clients') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys') return jsonResponse({ keys: [] });
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderOAuthView(root, {});
  const card = () => root.querySelector('section[data-oauth-section="control"]');
  const action = name => card().queryAll(n => n.getAttribute('data-oauth-control-action') === name)[0];

  assert.ok(card(), 'control card must render');
  assert.match(card().allText(), /On/);
  assert.notEqual(action('mode-ON').getAttribute('disabled'), null, 'current mode button is disabled');
  const urlForm = card().queryAll(n => n.tagName === 'FORM')[0];
  assert.ok(urlForm.queryAll(n => n.tagName === 'INPUT').every(i => i.getAttribute('disabled') !== null), 'URLs locked while on');
  await urlForm.dispatch('submit');
  await flush();
  assert.ok(!calls.includes('PUT /api/oauth/control/urls'), 'locked URL form must not send');

  await action('mode-PAUSED').click();
  await flush();
  assert.deepEqual(bodies['/api/oauth/control/mode'], { mode: 'PAUSED' });
  assert.match(card().allText(), /paused/i);

  await action('mode-OFF').click();
  await flush();
  assert.equal(control.mode, 'OFF');
  const unlockedForm = card().queryAll(n => n.tagName === 'FORM')[0];
  const urlInputs = unlockedForm.queryAll(n => n.tagName === 'INPUT');
  assert.ok(urlInputs.every(i => i.getAttribute('disabled') === null), 'URLs editable while off');
  urlInputs[0].value = ' http://bad ';
  await unlockedForm.dispatch('submit');
  await flush();
  assert.equal(bodies['/api/oauth/control/urls'].publicUrl, 'http://bad');
  assert.match(root.children[0].allText(), /valid https URLs/, 'refusal code is shown in the user language');

  calls.length = 0;
  await action('revoke-all').click();
  await flush();
  assert.ok(!calls.includes('POST /api/oauth/control/revoke-all'), 'revoke-all needs a reason');
  const reasonInput = card().querySelector('div[data-oauth-control="revoke-all"]').queryAll(n => n.tagName === 'INPUT')[0];
  reasonInput.value = '  leak suspected ';
  await action('revoke-all').click();
  await flush();
  assert.deepEqual(bodies['/api/oauth/control/revoke-all'], { reason: 'leak suspected' });
  assert.match(toastRegion.allText(), /Disconnected 3 connections/);

  control = { ...baseControl('OFF'), forceOff: true };
  const forcedRoot = new FakeElement('div');
  await renderOAuthView(forcedRoot, {});
  const forcedCard = forcedRoot.querySelector('section[data-oauth-section="control"]');
  const forcedOn = forcedCard.queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-ON')[0];
  assert.notEqual(forcedOn.getAttribute('disabled'), null, 'force-off disables turning on');
  assert.match(forcedCard.allText(), /forced off/);
});

function tabFetch({ adminOAuthEnabled = true, onControl = null } = {}) {
  return async (url, init = {}) => {
    if (url === '/api/oauth/control' && (init.method || 'GET') === 'GET') {
      onControl?.();
      return jsonResponse(baseControl());
    }
    if (url === '/api/oauth/policy') return jsonResponse(basePolicy(adminOAuthEnabled));
    if (url === '/api/oauth/consent/current') return jsonResponse({ pending: false });
    if (url === '/api/oauth/clients') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys') return jsonResponse({ keys: [] });
    return jsonResponse({});
  };
}

function tabState(root) {
  const tabs = root.queryAll((n) => n.getAttribute('role') === 'tab');
  const panels = root.queryAll((n) => n.getAttribute('role') === 'tabpanel');
  return {
    tabs,
    keys: tabs.map((b) => b.id.replace('oauth-tab-', '')),
    selected: tabs.filter((b) => b.getAttribute('aria-selected') === 'true').map((b) => b.id),
    visiblePanels: panels.filter((p) => !p.hidden).map((p) => p.id),
    panels,
  };
}

test('renderOAuthView groups OAuth sections into pill tabs that reuse the shared tab styles', async () => {
  const prevFetch = globalThis.fetch;
  globalThis.fetch = tabFetch();
  try {
    const root = document.createElement('div');
    await renderOAuthView(root, { registerCleanup: () => {}, isStale: () => false });
    const tablist = root.querySelector('div[role="tablist"]');
    assert.ok(tablist, 'tablist rendered');
    assert.equal(tablist.className, 'servers-tablist');
    const state = tabState(root);
    assert.deepEqual(state.keys, ['control', 'policy', 'clients', 'connections', 'keys']);
    assert.ok(state.tabs.every((b) => b.className === 'tab-btn'));
    assert.deepEqual(state.selected, ['oauth-tab-control']);
    assert.deepEqual(state.visiblePanels, ['oauth-panel-control']);
    for (const panel of state.panels) {
      const key = panel.id.replace('oauth-panel-', '');
      assert.equal(panel.getAttribute('aria-labelledby'), `oauth-tab-${key}`);
      assert.equal(state.tabs.find((b) => b.id === `oauth-tab-${key}`).getAttribute('aria-controls'), panel.id);
    }

    await state.tabs[2].click();
    const after = tabState(root);
    assert.deepEqual(after.selected, ['oauth-tab-clients']);
    assert.deepEqual(after.visiblePanels, ['oauth-panel-clients']);
    assert.equal(after.tabs[2].tabIndex, 0);
    assert.equal(after.tabs[0].tabIndex, -1);
  } finally {
    globalThis.fetch = prevFetch;
  }
});

test('renderOAuthView opens the tab named by initialTab and ignores unknown names', async () => {
  const prevFetch = globalThis.fetch;
  globalThis.fetch = tabFetch();
  try {
    const root = document.createElement('div');
    await renderOAuthView(root, { registerCleanup: () => {}, isStale: () => false, initialTab: 'keys' });
    assert.deepEqual(tabState(root).visiblePanels, ['oauth-panel-keys']);

    const root2 = document.createElement('div');
    await renderOAuthView(root2, { registerCleanup: () => {}, isStale: () => false, initialTab: 'bogus' });
    assert.deepEqual(tabState(root2).visiblePanels, ['oauth-panel-control']);
  } finally {
    globalThis.fetch = prevFetch;
  }
});

test('renderOAuthView moves between OAuth tabs with arrow, Home and End keys and focuses the selected tab', async () => {
  const prevFetch = globalThis.fetch;
  globalThis.fetch = tabFetch();
  globalThis.document.activeElement = null;
  try {
    const root = document.createElement('div');
    await renderOAuthView(root, { registerCleanup: () => {}, isStale: () => false });
    let { tabs } = tabState(root);
    assert.equal(tabs[0].focusCount, 0, 'initial render does not steal focus');

    await tabs[0].dispatch('keydown', { key: 'ArrowLeft' });
    assert.deepEqual(tabState(root).selected, ['oauth-tab-keys']);
    assert.equal(globalThis.document.activeElement, tabs[4], 'ArrowLeft must move focus to wrapped last tab');
    assert.equal(tabs[4].focusCount, 1);

    await tabs[4].dispatch('keydown', { key: 'ArrowRight' });
    assert.deepEqual(tabState(root).selected, ['oauth-tab-control']);
    assert.equal(globalThis.document.activeElement, tabs[0], 'ArrowRight must move focus to wrapped first tab');
    assert.equal(tabs[0].focusCount, 1);

    await tabs[0].dispatch('keydown', { key: 'End' });
    assert.deepEqual(tabState(root).selected, ['oauth-tab-keys']);
    assert.equal(globalThis.document.activeElement, tabs[4], 'End must focus last tab');
    assert.equal(tabs[4].focusCount, 2);

    await tabs[4].dispatch('keydown', { key: 'Home' });
    assert.deepEqual(tabState(root).selected, ['oauth-tab-control']);
    assert.equal(globalThis.document.activeElement, tabs[0], 'Home must focus first tab');
    assert.equal(tabs[0].focusCount, 2);

    // Unrelated keydown must leave selection and focus unchanged
    await tabs[0].dispatch('keydown', { key: 'Enter' });
    assert.deepEqual(tabState(root).selected, ['oauth-tab-control']);
    assert.equal(tabs[0].focusCount, 2);
  } finally {
    globalThis.fetch = prevFetch;
  }
});

test('renderOAuthView keeps the open tab after an action reloads the page data', async () => {
  const prevFetch = globalThis.fetch;
  let controlLoads = 0;
  globalThis.fetch = tabFetch({ onControl: () => { controlLoads += 1; } });
  try {
    setCsrfToken('oauth-csrf-tabs');
    const root = document.createElement('div');
    await renderOAuthView(root, { registerCleanup: () => {}, isStale: () => false, initialTab: 'policy' });
    assert.equal(controlLoads, 1);
    const policyForm = root.querySelector('section[data-oauth-section="status"]').querySelector('form');
    assert.ok(policyForm, 'policy form rendered');
    await policyForm.dispatch('submit');
    await flush();
    assert.ok(controlLoads >= 2, 'saving the policy reloads the page data');
    assert.deepEqual(tabState(root).visiblePanels, ['oauth-panel-policy']);
  } finally {
    globalThis.fetch = prevFetch;
  }
});

test('renderOAuthView shows only control and policy tabs, with the notice above them, when admin OAuth is off', async () => {
  const prevFetch = globalThis.fetch;
  globalThis.fetch = tabFetch({ adminOAuthEnabled: false });
  try {
    const root = document.createElement('div');
    await renderOAuthView(root, { registerCleanup: () => {}, isStale: () => false, initialTab: 'clients' });
    const contentSlot = root.children[1];
    assert.equal(contentSlot.children[0].getAttribute('data-oauth-section'), 'disabled');
    assert.equal(contentSlot.children[1].getAttribute('role'), 'tablist');
    const state = tabState(root);
    assert.deepEqual(state.keys, ['control', 'policy']);
    assert.deepEqual(state.visiblePanels, ['oauth-panel-control'], 'falls back when the asked tab is not shown');
    assert.match(contentSlot.children[0].allText(), /below/i, 'disabled notice must accurately refer to the control tab below');
  } finally {
    globalThis.fetch = prevFetch;
  }
});

test('renderOAuthView covers capacity cleanup actions, control notices, unmapped control errors, and memory-only saves', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-cap');
  const calls = [];
  let controlState = {
    ...baseControl('MIXED'),
    urlsEditable: true,
    persistenceAvailable: false,
    keyDirectoryConfigured: false,
    capacity: {
      pendingConsents: 4,
      pendingConsentLimit: 256,
      pendingConsentPerClientLimit: 16,
      dcrClients: 2,
      dcrClientLimit: 100,
      dcrEnabled: true,
      activeConnections: 1,
    },
  };
  let failPendingClear = false;

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (method !== 'GET') calls.push(`${method} ${url}`);
    if (url === '/api/oauth/control' && method === 'GET') return jsonResponse(controlState);
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') return jsonResponse({ pending: false });
    if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
    if (url === '/api/oauth/control/pending-consents/clear' && method === 'POST') {
      if (failPendingClear) return jsonResponse({ code: 'INTERNAL_ERROR', message: 'unexpected backend error' }, 500);
      controlState = { ...controlState, capacity: { ...controlState.capacity, pendingConsents: 0 } };
      return jsonResponse({ clearedConsents: 4 });
    }
    if (url === '/api/oauth/control/dcr-clients/cleanup' && method === 'POST') {
      controlState = { ...controlState, capacity: { ...controlState.capacity, dcrClients: 0 } };
      return jsonResponse({ revokedClients: 2 });
    }
    if (url === '/api/oauth/control/urls' && method === 'PUT') {
      return jsonResponse({ control: controlState, changed: true, persistedToEnv: false });
    }
    if (url === '/api/oauth/control/mode' && method === 'PUT') {
      controlState = { ...controlState, mode: 'OFF' };
      return jsonResponse({ control: controlState, changed: true, persistedToEnv: false });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderOAuthView(root, {});
  const card = () => root.querySelector('section[data-oauth-section="control"]');
  const text = card().allText();
  assert.match(text, /Mixed/i);
  assert.match(text, /environment editor is off/i);
  assert.match(text, /BRIDGE_OAUTH_KEY_DIRECTORY/);

  // Clear pending consents (unmapped error path rethrows raw message)
  failPendingClear = true;
  const clearBtnErr = card().queryAll(n => n.getAttribute('data-oauth-control-action') === 'clear-pending')[0];
  await clearBtnErr.click();
  await flush();
  assert.match(root.children[0].allText(), /unexpected backend error/);

  // Clear pending consents succeeds
  failPendingClear = false;
  const clearBtn = card().queryAll(n => n.getAttribute('data-oauth-control-action') === 'clear-pending')[0];
  await clearBtn.click();
  await flush();
  assert.ok(calls.includes('POST /api/oauth/control/pending-consents/clear'));
  assert.match(toastRegion.allText(), /Cleared 4 pending consents/);

  // Cleanup unused DCR clients succeeds
  const cleanupBtn = card().queryAll(n => n.getAttribute('data-oauth-control-action') === 'cleanup-dcr')[0];
  await cleanupBtn.click();
  await flush();
  assert.ok(calls.includes('POST /api/oauth/control/dcr-clients/cleanup'));
  assert.match(toastRegion.allText(), /Removed 2 unused clients/);

  // Save URLs & switch mode with persistedToEnv=false (memory-only toast branches)
  const urlForm = card().querySelector('form[data-oauth-control="urls"]');
  await urlForm.dispatch('submit');
  await flush();
  assert.ok(calls.includes('PUT /api/oauth/control/urls'));
  assert.match(toastRegion.allText(), /next restart/i);

  const offBtn = card().queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-OFF')[0];
  await offBtn.click();
  await flush();
  assert.ok(calls.includes('PUT /api/oauth/control/mode'));
});

test('renderOAuthView preserves disabled mode buttons after error, resists prototype error codes, and surfaces consent fetch failures', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-preserve');
  const origWarn = console.warn;
  const warned = [];
  console.warn = (...args) => warned.push(args);
  try {
    globalThis.fetch = async (url, opts = {}) => {
      const method = opts.method || 'GET';
      if (url === '/api/oauth/control' && method === 'GET') {
        return jsonResponse({ ...baseControl('MIXED'), forceOff: true });
      }
      if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
      if (url === '/api/oauth/consent/current' && method === 'GET') {
        return jsonResponse({ code: 'CONSENT_STORE_DOWN', detail: 'Consent store unreachable' }, 500);
      }
      if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients: [] });
      if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
      if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
      if (url === '/api/oauth/control/mode' && method === 'PUT') {
        return jsonResponse({ code: 'toString', detail: 'forced failure' }, 500);
      }
      throw new Error(`Unexpected fetch: ${method} ${url}`);
    };

    const root = new FakeElement('div');
    await renderOAuthView(root, {});

    // Consent load error must log warning and surface an error alert card above the tabs
    assert.ok(warned.some(w => String(w[0]).includes('pending OAuth consent')));
    const consentErrSection = root.querySelector('section[data-oauth-section="consent-error"]');
    assert.ok(consentErrSection, 'Expected visible consent error section on /api/oauth/consent/current 500');
    assert.match(consentErrSection.allText(), /Consent store unreachable/);

    // forceOff=true, mode=MIXED -> ON and PAUSED start disabled, OFF is enabled
    const card = root.querySelector('section[data-oauth-section="control"]');
    const onBtn = card.queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-ON')[0];
    const pausedBtn = card.queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-PAUSED')[0];
    const offBtn = card.queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-OFF')[0];
    assert.equal(onBtn.disabled, true);
    assert.equal(pausedBtn.disabled, true);
    assert.equal(offBtn.disabled, false);

    // Clicking OFF when backend fails with code='toString' must NOT crash and MUST keep ON/PAUSED disabled
    await offBtn.click();
    await flush();
    assert.equal(onBtn.disabled, true, 'ON button must remain disabled when forceOff=true after OFF error');
    assert.equal(pausedBtn.disabled, true, 'PAUSED button must remain disabled when forceOff=true after OFF error');
    assert.equal(offBtn.disabled, false, 'OFF button should re-enable after its own failed click');
    assert.match(root.children[0].allText(), /forced failure/);
  } finally {
    console.warn = origWarn;
  }
});

test('renderOAuthView mode switch step-up Verify & Retry succeeds even when current mode button is disabled', async () => {
  toastRegion.replaceChildren();
  setCsrfToken('oauth-csrf-mode-stepup');
  let control = baseControl('ON');
  let modePutCalls = 0;
  let reauthCalls = 0;
  let failReauthOnce = true;

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/oauth/control' && method === 'GET') return jsonResponse(control);
    if (url === '/api/oauth/policy' && method === 'GET') return jsonResponse(basePolicy(true));
    if (url === '/api/oauth/consent/current' && method === 'GET') return jsonResponse({ pending: false });
    if (url === '/api/oauth/clients' && method === 'GET') return jsonResponse({ clients: [] });
    if (url === '/api/oauth/connections' && method === 'GET') return jsonResponse({ connections: [] });
    if (url === '/api/oauth/keys' && method === 'GET') return jsonResponse({ keys: [] });
    if (url === '/api/session' && method === 'GET') return jsonResponse({ authenticated: true, mode: 'token' });
    if (url === '/api/session/reauth' && method === 'POST') {
      reauthCalls += 1;
      if (failReauthOnce) {
        failReauthOnce = false;
        return jsonResponse({ code: 'INVALID_TOKEN', message: 'Invalid token' }, 403);
      }
      return jsonResponse({ authenticated: true, mode: 'token' });
    }
    if (url === '/api/oauth/control/mode' && method === 'PUT') {
      modePutCalls += 1;
      if (modePutCalls === 1) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', message: 'Step-up required' }, 403);
      }
      const mode = JSON.parse(opts.body).mode;
      control = baseControl(mode);
      return jsonResponse({ control, changed: true, persistedToEnv: true });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderOAuthView(root, { session: { authenticated: true, mode: 'token' } });

  const card = () => root.querySelector('section[data-oauth-section="control"]');
  const modeOnBtn = card().queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-ON')[0];
  const modePausedBtn = card().queryAll(n => n.getAttribute('data-oauth-control-action') === 'mode-PAUSED')[0];
  assert.equal(modeOnBtn.disabled, true, 'current mode button must start disabled');
  assert.equal(modePausedBtn.disabled, false);

  await modePausedBtn.click();
  await flush();
  await flush();

  const tokenInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  const verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(tokenInput && verifyBtn, 'step-up prompt must be rendered');

  // First verify fails -> mode-ON must remain disabled, mode-PAUSED remains enabled
  tokenInput.value = 'wrong-token';
  await verifyBtn.click();
  await flush();
  await flush();
  assert.equal(reauthCalls, 1);
  assert.equal(modePutCalls, 1);
  assert.equal(modeOnBtn.disabled, true, 'mode-ON must stay disabled after failed step-up');
  assert.equal(modePausedBtn.disabled, false);

  // Second verify succeeds -> retries PUT /api/oauth/control/mode and switches to PAUSED
  tokenInput.value = 'good-token';
  await verifyBtn.click();
  await flush();
  await flush();
  assert.equal(reauthCalls, 2);
  assert.equal(modePutCalls, 2);
  assert.equal(control.mode, 'PAUSED');
});
