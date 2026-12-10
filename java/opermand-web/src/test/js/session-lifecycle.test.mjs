import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const STATIC_ROOT = path.resolve(__dirname, '../../main/resources/static');

class FakeClassList {
  constructor() {
    this.set = new Set();
  }
  add(c) { this.set.add(c); }
  remove(c) { this.set.delete(c); }
  toggle(c, force) {
    if (force === undefined) {
      if (this.set.has(c)) this.set.delete(c);
      else this.set.add(c);
      return;
    }
    if (force) this.set.add(c);
    else this.set.delete(c);
  }
  contains(c) { return this.set.has(c); }
}

class FakeElement {
  constructor(tag) {
    this.tagName = tag.toUpperCase();
    this.children = [];
    this.attributes = new Map();
    this.dataset = {};
    this.classList = new FakeClassList();
    this.disabled = false;
    this.hidden = false;
    this.isConnected = true;
    this.listeners = new Map();
    this.value = '';
    this.textContent = '';
    this.className = '';
    this.href = '';
    this.type = '';
    this.id = '';
  }

  get childElementCount() { return this.children.length; }
  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'id') this.id = String(v);
    if (k === 'value') this.value = String(v);
    if (k === 'href') this.href = String(v);
    if (k === 'type') this.type = String(v);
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
    if (this.disabled) return;
    for (const fn of this.listeners.get('click') || []) {
      await fn({ preventDefault: () => {} });
    }
  }
  focus() {}
  scrollIntoView() {}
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

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

function htmlResponse(html, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'text/html; charset=utf-8' : null) },
    async json() { throw new SyntaxError('Unexpected token <'); },
    async text() { return html; },
  };
}

const rawSetTimeout = globalThis.setTimeout;
globalThis.setTimeout = (fn, ms, ...args) => {
  const handle = rawSetTimeout(fn, ms, ...args);
  if (typeof ms === 'number' && ms >= 1000) handle.unref?.();
  return handle;
};
const flush = (ms = 20) => new Promise(resolve => setTimeout(resolve, ms));

const elementsById = new Map();
for (const id of [
  'view-root', 'main-content', 'route-announcer', 'sidebar',
  'brand-name', 'brand-target', 'connection-status', 'topbar-lang',
  'logout-btn', 'logout-btn-mobile', 'source-offer-link', 'version-badge',
  'nav-update-badge', 'reconciliation-banner', 'reconciliation-banner-text',
  'nav-pending-badge', 'nav-reconciliation-link', 'nav-unknown-badge', 'toast-region',
]) {
  const el = new FakeElement(id.includes('btn') ? 'button' : 'div');
  el.id = id;
  elementsById.set(id, el);
}

const docListeners = new Map();
const winListeners = new Map();
const bodyEl = new FakeElement('body');
const htmlEl = new FakeElement('html');

globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.sessionStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  hidden: false,
  title: '',
  body: bodyEl,
  documentElement: htmlEl,
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: id => elementsById.get(id) ?? null,
  querySelector: () => null,
  querySelectorAll: () => [],
  addEventListener: (type, fn) => {
    if (!docListeners.has(type)) docListeners.set(type, []);
    docListeners.get(type).push(fn);
  },
  removeEventListener: () => {},
};
globalThis.addEventListener = (type, fn) => {
  if (!winListeners.has(type)) winListeners.set(type, []);
  winListeners.get(type).push(fn);
};
globalThis.location = {
  pathname: '/',
  search: '',
  reload: () => {},
  assign: () => {},
};
globalThis.history = {
  pushState: (_state, _title, url) => {
    const parsed = new URL(url, 'https://example.test');
    globalThis.location.pathname = parsed.pathname;
    globalThis.location.search = parsed.search;
  },
  replaceState: (_state, _title, url) => {
    const parsed = new URL(url, 'https://example.test');
    globalThis.location.pathname = parsed.pathname;
    globalThis.location.search = parsed.search;
  },
};

function dispatchDoc(type, ev = {}) {
  for (const fn of docListeners.get(type) || []) fn(ev);
}
function dispatchWin(type, ev = {}) {
  for (const fn of winListeners.get(type) || []) fn(ev);
}

const api = await import('../../main/resources/static/assets/api.js');

test('probeSession deduplicates concurrent callers and signOut invalidates in-flight probes against ABA', async () => {
  let resolveFirst;
  let sessionCalls = 0;
  globalThis.fetch = async url => {
    if (url === '/api/session') {
      sessionCalls += 1;
      if (sessionCalls === 1) {
        return new Promise(resolve => {
          resolveFirst = () => resolve(jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'stale-csrf-from-before-signout' }));
        });
      }
      return jsonResponse({ mode: 'token', authenticated: false, csrfToken: null });
    }
    if (url === '/logout') {
      return jsonResponse({ ok: true });
    }
    return jsonResponse({}, 404);
  };

  api.invalidateSessionState();
  const seqBefore = api.getSessionSeq();

  // Two simultaneous probeSession calls coalesce into a single GET /api/session
  const p1 = api.probeSession();
  const p2 = api.probeSession();
  assert.equal(p1, p2, 'Concurrent probeSession calls must share one in-flight request');
  assert.equal(sessionCalls, 1);

  // User signs out while p1/p2 is still in flight
  await api.signOut();
  assert.ok(api.getSessionSeq() > seqBefore, 'signOut must increment session generation');
  assert.equal(api.getCsrfToken(), null);

  // Now the stale pre-signout probe resolves -> must NOT restore wiped CSRF token
  resolveFirst();
  await p1;
  assert.equal(api.getCsrfToken(), null, 'Stale in-flight probe resolving after signOut must never restore CSRF token');

  // Force probe starts a fresh request
  const fresh = await api.probeSession({ force: true });
  assert.equal(fresh.authenticated, false);
  assert.equal(sessionCalls, 2);
});

test('app lifecycle coalesces pageshow+visibilitychange, blocks stale probe after signOut, and preserves OIDC/reload recovery', async () => {
  api.invalidateSessionState();
  let sessionFetchCount = 0;
  let sessionResponder = () => jsonResponse({ mode: 'oidc', authenticated: true, csrfToken: 'oidc-csrf-1' });
  globalThis.fetch = async url => {
    if (url === '/api/session') {
      sessionFetchCount += 1;
      return sessionResponder();
    }
    if (url === '/api/source-offer') return jsonResponse({ url: 'https://github.com/jaeseongs95/Opermand' });
    if (url === '/api/version') return jsonResponse({ currentVersion: '4.3.4', status: 'up_to_date' });
    if (url === '/api/targets') return jsonResponse({ targets: [] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 0 });
    if (url.startsWith('/api/pending')) return jsonResponse([]);
    if (url === '/api/operations/reconciliation') return jsonResponse({ unknownCount: 0, budget: 32 });
    if (url === '/logout') return jsonResponse({ ok: true });
    return jsonResponse({}, 404);
  };

  // Boot app.js as authenticated OIDC session
  await import('../../main/resources/static/app.js');
  await flush(30);
  assert.equal(bodyEl.dataset.authMode, 'oidc');
  assert.equal(bodyEl.classList.contains('is-unauthenticated'), false);

  // 1. bfcache pageshow(persisted) + visibilitychange firing together after >30s hidden must issue only ONE /api/session
  const origDateNow = Date.now;
  let now = 1_000_000;
  Date.now = () => now;
  try {
    globalThis.document.hidden = true;
    dispatchDoc('visibilitychange');
    now += 60_000;
    const beforeWake = sessionFetchCount;
    globalThis.document.hidden = false;
    dispatchWin('pageshow', { persisted: true });
    dispatchDoc('visibilitychange');
    await flush(30);
    assert.equal(sessionFetchCount - beforeWake, 1, 'pageshow(persisted) + visibilitychange must coalesce to 1 /api/session');

    // 2. Stale visibility probe resolving AFTER signOut must NOT restore authenticated chrome on /signed-out
    globalThis.document.hidden = true;
    dispatchDoc('visibilitychange');
    now += 60_000;
    let resolveStaleProbe;
    sessionResponder = () => new Promise(resolve => {
      resolveStaleProbe = () => resolve(jsonResponse({ mode: 'oidc', authenticated: true, csrfToken: 'revived-stale-csrf' }));
    });
    globalThis.document.hidden = false;
    dispatchDoc('visibilitychange');
    await flush(5);

    // Now switch responder to unauthenticated for post-logout probe and click Sign Out
    sessionResponder = () => jsonResponse({ mode: 'oidc', authenticated: false });
    await elementsById.get('logout-btn').click();
    await flush(30);
    assert.equal(globalThis.location.pathname, '/signed-out');
    assert.equal(bodyEl.classList.contains('is-unauthenticated'), true);

    // Resolve the pre-signout probe now -> chrome & CSRF must stay signed out!
    resolveStaleProbe();
    await flush(20);
    assert.equal(globalThis.location.pathname, '/signed-out');
    assert.equal(bodyEl.classList.contains('is-unauthenticated'), true, 'Stale probe must not re-authenticate signed-out chrome');
    assert.equal(api.getCsrfToken(), null);

    // 3. bootstrap() receiving 200 text/html (SESSION_RELOAD_REQUIRED) renders Reload page CTA, never Token password login
    globalThis.location.pathname = '/';
    sessionResponder = () => htmlResponse('<!doctype html><html><body>Access Login</body></html>', 200);
    dispatchWin('pageshow', { persisted: true });
    await flush(30);
    const viewRoot = elementsById.get('view-root');
    const reloadBtns = viewRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Reload page');
    const tokenInputs = viewRoot.queryAll(n => n.id === 'login-token-input');
    assert.equal(reloadBtns.length, 1, 'Expected explicit Reload page button on SESSION_RELOAD_REQUIRED');
    assert.equal(tokenInputs.length, 0, 'Must never fall back to token login input on SESSION_RELOAD_REQUIRED');

    // 4. bootstrap() network failure after OIDC preserves OIDC login button (never falls back to Token login)
    sessionResponder = () => Promise.reject(new Error('network down'));
    dispatchWin('pageshow', { persisted: true });
    await flush(30);
    const oidcLinks = viewRoot.queryAll(n => n.tagName === 'A' && (n.href || '').includes('/oauth2/authorization/oidc'));
    const tokenInputsAfterNetErr = viewRoot.queryAll(n => n.id === 'login-token-input');
    assert.equal(oidcLinks.length, 1, 'Expected OIDC sign-in mode preserved on bootstrap network error');
    assert.equal(tokenInputsAfterNetErr.length, 0, 'Must not degrade OIDC server to token login on network error');
  } finally {
    Date.now = origDateNow;
  }
});

test('styles.css mobile breakpoint enforces >= 44px touch targets for inline card-feedback and step-up controls', () => {
  const css = fs.readFileSync(path.join(STATIC_ROOT, 'assets', 'styles.css'), 'utf8');
  const mediaIdx = css.indexOf('@media (max-width: 780px)');
  assert.ok(mediaIdx >= 0, 'Expected @media (max-width: 780px) rule in styles.css');
  const mobileBlock = css.slice(mediaIdx);
  for (const selector of [
    '.card-feedback .btn',
    '.card-feedback input',
    '.step-up-prompt .btn',
    '.step-up-prompt input',
    '.sidebar nav a',
    '.tab-btn',
    '#topbar-lang',
    '.btn.small',
  ]) {
    assert.ok(mobileBlock.includes(selector), `Expected mobile 44px touch target selector ${selector} in styles.css`);
  }
  assert.match(mobileBlock, /min-height:\s*44px/);

  // Every var(--token) referenced in styles.css must be defined in styles.css
  const declared = new Set([...css.matchAll(/(--[A-Za-z0-9_-]+)\s*:/g)].map(m => m[1]));
  const referenced = [...css.matchAll(/var\(\s*(--[A-Za-z0-9_-]+)\s*[,)]/g)].map(m => m[1]);
  const undefinedVars = referenced.filter(v => !declared.has(v));
  assert.deepEqual(undefinedVars, [], 'styles.css must not reference undefined CSS variables');
});

test('reconciliation view replaces blocking confirm() with inline confirmation and mutually locks row buttons', async () => {
  const { renderReconciliationView } = await import('../../main/resources/static/assets/views.js');
  const origConfirm = globalThis.confirm;
  let nativeConfirmCalled = false;
  globalThis.confirm = () => {
    nativeConfirmCalled = true;
    return true;
  };
  const posted = [];
  let ops = [{ id: 'f'.repeat(48), kind: 'command', target: 'alpha', finishedAt: '2026-12-07T00:00:00Z' }];
  try {
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/operations/reconciliation') {
        return jsonResponse({ unknownCount: ops.length, budget: 32, saturated: false, operations: ops });
      }
      if (url.endsWith('/reconcile') && opts.method === 'POST') {
        posted.push(JSON.parse(opts.body));
        ops = [];
        return jsonResponse({ ok: true });
      }
      return jsonResponse({}, 404);
    };
    const root = new FakeElement('div');
    await renderReconciliationView(root, { isStale: () => false });
    const btnCompleted = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Confirm completed')[0];
    const btnFailed = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Mark failed')[0];
    const btnNever = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Mark never ran')[0];
    assert.ok(btnCompleted && btnFailed && btnNever);

    await btnCompleted.click();
    assert.equal(nativeConfirmCalled, false, 'Reconcile must not call blocking globalThis.confirm()');
    assert.equal(btnCompleted.disabled, true);
    assert.equal(btnFailed.disabled, true);
    assert.equal(btnNever.disabled, true);

    const confirmBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Confirm')[0];
    assert.ok(confirmBtn);
    await confirmBtn.click();
    await flush(20);
    assert.deepEqual(posted, [{ outcome: 'completed' }]);
  } finally {
    globalThis.confirm = origConfirm;
  }
});

test('handleSignOut failure restores logout button and renders error toast cleanly', async () => {
  const logoutBtn = elementsById.get('logout-btn');
  const toastRegion = elementsById.get('toast-region');
  toastRegion.replaceChildren();
  globalThis.fetch = async url => {
    if (url === '/logout') throw new Error('network outage');
    return jsonResponse({}, 404);
  };
  await logoutBtn.click();
  await flush(15);
  assert.equal(logoutBtn.disabled, false);
  assert.ok(toastRegion.children.some(n => (n.className || '').includes('error')));
});

test('devices, sessions, and reconciliation views propagate route AbortSignal and abort cleanly on navigation', async () => {
  const { renderDevicesView, renderReconciliationView, renderSessionsView } = await import('../../main/resources/static/assets/views.js');

  for (const [label, renderFn] of [
    ['devices', renderDevicesView],
    ['sessions', renderSessionsView],
    ['reconciliation', renderReconciliationView],
  ]) {
    let capturedSignal = null;
    const ctrl = new AbortController();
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
    const pending = renderFn(root, { isStale: () => ctrl.signal.aborted, signal: ctrl.signal });
    await flush(5);
    assert.ok(capturedSignal && !capturedSignal.aborted, `Expected active signal for ${label}`);
    ctrl.abort();
    await pending;
    assert.equal(capturedSignal.aborted, true, `Expected aborted signal on route leave for ${label}`);
    assert.equal(root.queryAll(n => n.getAttribute('role') === 'alert').length, 0, `No error alert after abort in ${label}`);
  }
});

test('app routes directly to /oauth and post-login onAuthenticated redirects to /oauth when hasPendingOAuthConsent is true', async () => {
  for (const [pendingConsent, expectedPath] of [[true, '/oauth'], [false, '/']]) {
    api.invalidateSessionState();
    let authenticated = false;
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/session') {
        return jsonResponse(authenticated
          ? { mode: 'token', authenticated: true, csrfToken: 'tok-csrf-oauth', adminOAuthEnabled: true, hasPendingOAuthConsent: pendingConsent }
          : { mode: 'token', authenticated: false, csrfToken: 'pre-login-csrf' });
      }
      if (url === '/api/source-offer') return jsonResponse({ url: 'https://github.com/jaeseongs95/Opermand' });
      if ((url === '/login/token' || url === '/api/login') && opts.method === 'POST') {
        authenticated = true;
        return jsonResponse({ ok: true });
      }
      if (url === '/api/version') return jsonResponse({ currentVersion: '4.3.5', status: 'up_to_date' });
      if (url === '/api/targets') return jsonResponse({ targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 0 });
      if (url.startsWith('/api/pending')) return jsonResponse([]);
      if (url === '/api/operations/reconciliation') return jsonResponse({ unknownCount: 0, budget: 32 });
      if (url === '/api/oauth/consent/current') return jsonResponse({ pending: false });
      if (url === '/api/oauth/policy') {
        return jsonResponse({
          oauthEnabled: true, adminOAuthEnabled: true,
          issuer: 'https://mcp.example', authorizationEndpoint: 'https://admin.example/oauth/authorize',
          mcpResourceUrl: 'https://mcp.example/mcp',
          accessTokenTtlSeconds: 900, refreshTokenTtlSeconds: 604800, authCodeTtlSeconds: 60,
          handoffTtlSeconds: 300, dcrEnabled: false, dcrMaxClients: 32, pruneRetentionSeconds: 604800,
        });
      }
      if (url === '/api/oauth/clients') return jsonResponse({ clients: [] });
      if (url === '/api/oauth/connections') return jsonResponse({ connections: [] });
      if (url === '/api/oauth/keys') return jsonResponse({ keys: [] });
      return jsonResponse({}, 404);
    };

    globalThis.location.pathname = '/';
    dispatchWin('pageshow', { persisted: true });
    await flush(35);

    const viewRoot = elementsById.get('view-root');
    const tokenInput = viewRoot.queryAll(n => n.id === 'login-token-input')[0];
    const loginForm = viewRoot.queryAll(n => n.tagName === 'FORM')[0];
    assert.ok(tokenInput && loginForm, 'Expected token login form when unauthenticated');
    tokenInput.value = 'valid-admin-token';
    for (const fn of loginForm.listeners.get('submit') || []) {
      await fn({ preventDefault: () => {} });
    }
    await flush(45);
    assert.equal(globalThis.location.pathname, expectedPath);
    if (pendingConsent) {
      assert.ok(globalThis.document.title.includes('OAuth'), 'Route title for /oauth must include OAuth');
    }
  }
});
