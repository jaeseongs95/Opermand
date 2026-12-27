import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { FakeElement as BaseFakeElement, installUnrefSetTimeout } from './helpers/fake-dom.mjs';
import { assertAbortsOnRouteLeave } from './helpers/test-fixtures.mjs';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UI');


function commonAppGetResponse(url, version = '4.5.2') {
  if (url === '/api/version') return jsonResponse({ currentVersion: version, status: 'up_to_date' });
  if (url === '/api/targets') return jsonResponse({ targets: [] });
  if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 0 });
  if (url.startsWith('/api/pending')) return jsonResponse([]);
  if (url === '/api/operations/reconciliation') return jsonResponse({ unknownCount: 0, budget: 32 });
  return null;
}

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

class FakeElement extends BaseFakeElement {
  constructor(tag) {
    super(tag);
    this.classList = new FakeClassList();
  }
  get childElementCount() {
    return this.children.length;
  }
  removeAttribute(k) {
    super.removeAttribute(k);
    if (k === 'hidden') this.hidden = false;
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

installUnrefSetTimeout(test);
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
};

function dispatchDoc(type, ev = {}) {
  for (const fn of docListeners.get(type) || []) fn(ev);
}
function dispatchWin(type, ev = {}) {
  for (const fn of winListeners.get(type) || []) fn(ev);
}

const api = await import('../../main/resources/static/assets/api.js');

test('probeSession deduplicates concurrent callers and signOut invalidates in-flight probes against ABA', veridgerCase('SSH_PORTAL-TC-UI-0210', async () => {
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
  api.setCsrfToken('active-csrf');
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
}));

test('app lifecycle coalesces pageshow+visibilitychange, blocks stale probe after signOut, and preserves OIDC/reload recovery', veridgerCase('SSH_PORTAL-TC-UI-0211', async () => {
  api.invalidateSessionState();
  let sessionFetchCount = 0;
  /** @type {() => any} */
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

    // 2. Stale visibility probe resolving AFTER signOut must NOT restore authenticated chrome when signed out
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
    assert.equal(bodyEl.classList.contains('is-unauthenticated'), true, 'Stale probe must not re-authenticate signed out chrome');
    assert.equal(api.getCsrfToken(), null);

    // 3. bootstrap() receiving 200 text/html (SESSION_RELOAD_REQUIRED) renders Reload page CTA, never Token password login
    globalThis.location.pathname = '/';
    sessionResponder = () => htmlResponse('<!doctype html><html lang="en"><body>Access Login</body></html>', 200);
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
}));

test('styles.css mobile breakpoint enforces >= 44px touch targets for inline card-feedback and step-up controls', veridgerCase('SSH_PORTAL-TC-UI-0212', () => {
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
  assert.match(mobileBlock, /\.toast-region\s*\{[^}]*position:\s*static[^}]*width:\s*100%/);
  assert.match(mobileBlock, /\.toast-region:empty\s*\{[^}]*display:\s*none/);
  assert.match(css, /\.toast-region\s*\{[^}]*position:\s*static/);
  assert.match(css, /\.toast-dismiss\s*\{/);
  assert.match(mobileBlock, /\.toast-dismiss\s*\{[^}]*min-width:\s*44px[^}]*min-height:\s*44px/);
  assert.match(css, /\.toast\s*\{[^}]*overflow-wrap:\s*anywhere/);
  assert.match(css, /\.input-with-action\s+\.btn\s*\{[^}]*white-space:\s*nowrap/);

  // Every var(--token) referenced in styles.css must be defined in styles.css
  const declared = new Set([...css.matchAll(/(--[A-Za-z0-9_-]+)\s*:/g)].map(m => m[1]));
  const referenced = [...css.matchAll(/var\(\s*(--[A-Za-z0-9_-]+)\s*[,)]/g)].map(m => m[1]);
  const undefinedVars = referenced.filter(v => !declared.has(v));
  assert.deepEqual(undefinedVars, [], 'styles.css must not reference undefined CSS variables');
}));

test('reconciliation view replaces blocking confirm() with inline confirmation and mutually locks row buttons', veridgerCase('SSH_PORTAL-TC-UI-0213', async () => {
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

    // Destructive FAILED outcome must focus Cancel initially rather than Confirm
    const origFocus = FakeElement.prototype.focus;
    const focusedLabels = [];
    FakeElement.prototype.focus = function () {
      focusedLabels.push(/** @type {any} */ (this).textContent);
      return origFocus?.call(this);
    };
    try {
      await btnFailed.click();
      assert.equal(focusedLabels.at(-1), 'Cancel', 'Destructive FAILED reconcile prompt must initially focus Cancel');
      const cancelBtnForFailed = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Cancel')[0];
      assert.ok(cancelBtnForFailed);
      await cancelBtnForFailed.click();
    } finally {
      FakeElement.prototype.focus = origFocus;
    }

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
}));

test('handleSignOut failure restores logout button and renders error toast cleanly', veridgerCase('SSH_PORTAL-TC-UI-0214', async () => {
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
}));

test('devices, sessions, and reconciliation views propagate route AbortSignal and abort cleanly on navigation', veridgerCase('SSH_PORTAL-TC-UI-0215', async () => {
  const { renderDevicesView, renderReconciliationView, renderSessionsView } = await import('../../main/resources/static/assets/views.js');

  for (const [label, renderFn] of [
    ['devices', renderDevicesView],
    ['sessions', renderSessionsView],
    ['reconciliation', renderReconciliationView],
  ]) {
    await assertAbortsOnRouteLeave(label, renderFn);
  }
}));

test('app routes directly to /oauth and post-login onAuthenticated redirects to /oauth when hasPendingOAuthConsent is true', veridgerCase('SSH_PORTAL-TC-UI-0216', async () => {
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
          mcpOAuthEnabled: true, adminOAuthEnabled: true,
          publicUrl: 'https://mcp.example/mcp', authorizationUrl: 'https://admin.example/oauth/authorize',
          adminMcpResourceUrl: 'https://mcp.example/mcp',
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
}));

test('token login preserves ?tab=keys query string on /oauth and redirects /login?error=1 cleanly to /', veridgerCase('SSH_PORTAL-TC-UI-0217', async () => {
  const oauthControlStub = {
    mode: 'ON', forceOff: false, publicUrl: 'https://mcp.example/mcp',
    authorizationUrl: 'https://admin.example/oauth/authorize', adminMcpResourceUrl: 'https://mcp.example/mcp',
    urlsEditable: false, keyDirectoryConfigured: true, persistenceAvailable: true,
    capacity: { pendingConsents: 0, pendingConsentLimit: 256, pendingConsentPerClientLimit: 16, dcrClients: 0, dcrClientLimit: 100, dcrEnabled: true, activeConnections: 0 },
  };
  const oauthPolicyStub = {
    mcpOAuthEnabled: true, adminOAuthEnabled: true,
    publicUrl: 'https://mcp.example/mcp', authorizationUrl: 'https://admin.example/oauth/authorize',
    adminMcpResourceUrl: 'https://mcp.example/mcp',
    accessTokenTtlSeconds: 900, refreshTokenTtlSeconds: 604800, authCodeTtlSeconds: 60,
    handoffTtlSeconds: 300, dcrEnabled: false, dcrMaxClients: 32, pruneRetentionSeconds: 604800,
    dcrRedirectHosts: [], persistedToEnv: false, bounds: {},
  };

  for (const [startPath, startSearch, expectedPath, expectedSearch] of [
    ['/oauth', '?tab=keys', '/oauth', '?tab=keys'],
    ['/login', '?error=1', '/', ''],
    ['/unknown', '?tab=x', '/', ''],
  ]) {
    api.invalidateSessionState();
    let authenticated = false;
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/session') {
        return jsonResponse(authenticated
          ? { mode: 'token', authenticated: true, csrfToken: 'tok-csrf-q', hasPendingOAuthConsent: false }
          : { mode: 'token', authenticated: false, csrfToken: 'pre-login-csrf' });
      }
      if (url === '/api/source-offer') return jsonResponse({ url: 'https://github.com/jaeseongs95/Opermand' });
      if ((url === '/login/token' || url === '/api/login') && opts.method === 'POST') {
        authenticated = true;
        return jsonResponse({ ok: true });
      }
      const common = commonAppGetResponse(url, '4.5.2');
      if (common) return common;
      if (url === '/api/oauth/control') return jsonResponse(oauthControlStub);
      if (url === '/api/oauth/policy') return jsonResponse(oauthPolicyStub);
      if (url === '/api/oauth/consent/current') return jsonResponse({ pending: false });
      if (url === '/api/oauth/clients') return jsonResponse({ clients: [] });
      if (url === '/api/oauth/connections') return jsonResponse({ connections: [] });
      if (url === '/api/oauth/keys') return jsonResponse({ keys: [] });
      return jsonResponse({}, 404);
    };

    globalThis.location.pathname = startPath;
    globalThis.location.search = startSearch;
    dispatchWin('pageshow', { persisted: true });
    await flush(35);

    const viewRoot = elementsById.get('view-root');
    const tokenInput = viewRoot.queryAll(n => n.id === 'login-token-input')[0];
    const loginForm = viewRoot.queryAll(n => n.tagName === 'FORM')[0];
    assert.ok(tokenInput && loginForm);
    tokenInput.value = 'valid-admin-token';
    for (const fn of loginForm.listeners.get('submit') || []) {
      await fn({ preventDefault: () => {} });
    }
    await flush(50);

    assert.equal(globalThis.location.pathname, expectedPath);
    assert.equal(globalThis.location.search, expectedSearch);
    if (expectedPath === '/oauth') {
      const keysPanel = viewRoot.queryAll(n => n.id === 'oauth-panel-keys')[0];
      assert.ok(keysPanel, 'Expected keys tab panel rendered on /oauth?tab=keys');
      assert.equal(keysPanel.hidden, false, 'Expected keys tab panel active after token login');
    }
  }
}));

test('app chrome routes all SPA pages, updates badges/banners/language/theme, and handles nav clicks and popstate', veridgerCase('SSH_PORTAL-TC-UI-0218', async () => {
  api.invalidateSessionState();
  const storage = new Map([['opermand.lang', 'auto'], ['opermand.theme', 'dark']]);
  const prevLocalStorage = globalThis.localStorage;
  globalThis.localStorage = {
    getItem: k => storage.get(k) ?? null,
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: k => storage.delete(k),
  };

  const navLinks = ['/', '/history', '/servers', '/devices', '/sessions', '/oauth', '/reconciliation', '/bridge', '/updates', '/preferences'].map(p => {
    const a = new FakeElement('a');
    a.setAttribute('data-nav-path', p);
    return a;
  });
  const i18nNode = new FakeElement('span');
  i18nNode.setAttribute('data-i18n', 'navWork');
  const ariaNode = new FakeElement('button');
  ariaNode.setAttribute('data-i18n-aria-label', 'signOut');
  const prevQS = globalThis.document.querySelector;
  const prevQSA = globalThis.document.querySelectorAll;
  globalThis.document.querySelector = sel => {
    if (sel.includes('/updates')) return navLinks.find(a => a.getAttribute('data-nav-path') === '/updates') ?? null;
    if (sel.includes('data-nav-path="/"')) return navLinks.find(a => a.getAttribute('data-nav-path') === '/') ?? null;
    return null;
  };
  /** @type {any} */ (globalThis.document).querySelectorAll = sel => {
    if (sel.includes('data-nav-path')) return navLinks;
    if (sel === '[data-i18n]') return [i18nNode];
    if (sel === '[data-i18n-aria-label]') return [ariaNode];
    return [];
  };

  let versionMode = 'available';
  let recMode = 'saturated';
  globalThis.fetch = async url => {
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'route-csrf', bridgeDisplayName: 'Ops', targetDisplayName: 'Prod' });
    if (url === '/api/source-offer') return jsonResponse({ url: 'https://github.com/jaeseongs95/Opermand' });
    if (url.startsWith('/api/version')) {
      if (versionMode === 'available') return jsonResponse({ currentVersion: '4.5.2', latestVersion: '4.5.3', updateAvailable: true, status: 'ok' });
      if (versionMode === 'unavailable') return jsonResponse({ currentVersion: '4.5.2', status: 'unavailable' });
      if (versionMode === 'error') return Promise.reject(new Error('version error'));
      return jsonResponse({ currentVersion: '4.5.2', status: 'up_to_date' });
    }
    if (url === '/api/operations/reconciliation') {
      if (recMode === 'saturated') return jsonResponse({ unknownCount: 32, budget: 32, saturated: true, operations: [] });
      if (recMode === 'warn') return jsonResponse({ unknownCount: 27, budget: 32, saturated: false, operations: [] });
      if (recMode === 'error') return Promise.reject(new Error('rec down'));
      return jsonResponse({ unknownCount: 0, budget: 32, saturated: false, operations: [] });
    }
    if (url === '/api/targets') return jsonResponse({ targets: [] });
    if (url === '/api/targets/manage') return jsonResponse({ version: 1, profiles: [], targets: [] });
    if (url === '/api/capacity') return jsonResponse({ version: 1, maxConcurrency: 4, queueCapacity: 20, targets: [] });
    if (url === '/api/command-policy') return jsonResponse({ version: 1, policy: { targets: [] } });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ pending: 3 });
    if (url.startsWith('/api/pending')) return jsonResponse([{ id: 'a'.repeat(48), kind: 'command', command: 'ls', targetId: 't1', state: 'pending', createdAt: '2026-12-01T00:00:00Z' }]);
    if (url.startsWith('/api/history')) return jsonResponse({ entries: [], nextCursor: null });
    if (url === '/api/devices') return jsonResponse({ devices: [] });
    if (url === '/api/session/policy') return jsonResponse({ ttlMinutes: 1440, minTtlMinutes: 60, maxTtlMinutes: 43200, defaultTtlMinutes: 1440, activeSessions: [] });
    if (url === '/api/environment') return jsonResponse({ revision: 'rev1', entries: [] });
    return jsonResponse({});
  };

  try {
    // 1. Saturated reconciliation banner + updateAvailable badge + dark theme
    globalThis.location.pathname = '/';
    globalThis.location.search = '';
    dispatchWin('pageshow', { persisted: true });
    await flush(45);
    assert.equal(htmlEl.dataset.theme, 'dark');
    assert.equal(elementsById.get('nav-update-badge').hidden, false);
    assert.equal(elementsById.get('reconciliation-banner').className, 'banner saturated');
    assert.equal(elementsById.get('nav-unknown-badge').hidden, false);
    assert.equal(elementsById.get('nav-pending-badge').hidden, false);

    // 2. Navigate via delegated click to every route, exercising high-warning and error states
    versionMode = 'unavailable';
    recMode = 'warn';
    for (const targetPath of ['/history', '/devices', '/sessions', '/reconciliation', '/servers', '/settings', '/bridge', '/updates', '/preferences']) {
      const anchor = new FakeElement('a');
      anchor.setAttribute('data-nav-path', targetPath);
      const fakeTarget = { closest: () => anchor };
      dispatchDoc('click', { button: 0, target: fakeTarget, preventDefault: () => {} });
      await flush(30);
      assert.equal(globalThis.location.pathname, targetPath);
    }

    // 3. Authenticated visit to /login redirects to /; rec error hides banner; version error shows fallback
    versionMode = 'error';
    recMode = 'error';
    globalThis.location.pathname = '/login';
    dispatchWin('popstate');
    await flush(40);
    assert.equal(globalThis.location.pathname, '/');
    assert.equal(elementsById.get('reconciliation-banner').hidden, true);

    // 4. Language select change & browser languagechange event
    const topbarLang = elementsById.get('topbar-lang');
    topbarLang.value = 'ko';
    for (const fn of topbarLang.listeners.get('change') || []) {
      await fn({});
    }
    await flush(30);
    assert.equal(htmlEl.lang, 'ko');

    storage.set('opermand.lang', 'auto');
    dispatchWin('languagechange');
    await flush(25);
  } finally {
    globalThis.localStorage = prevLocalStorage;
    globalThis.document.querySelector = prevQS;
    globalThis.document.querySelectorAll = prevQSA;
  }
}));

test('views.js covers login toggle/error/IME, signed-out navigation, preferences controls, devices edges, and reconciliation cancel/error', veridgerCase('SSH_PORTAL-TC-UI-0219', async () => {
  const views = await import('../../main/resources/static/assets/views.js');
  const storage = new Map([['opermand.lang', 'en'], ['opermand.theme', 'light']]);
  const prevLocalStorage = globalThis.localStorage;
  globalThis.localStorage = {
    getItem: k => storage.get(k) ?? null,
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: k => storage.delete(k),
  };

  try {
    // 1. Login view: hasError, toggle visibility, IME enter prevented, failed login alert
    const loginRoot = new FakeElement('div');
    globalThis.fetch = async url => {
      if (url === '/login/token') return jsonResponse({ code: 'INVALID_TOKEN', detail: 'bad token' }, 401);
      return jsonResponse({});
    };
    views.renderLoginView(loginRoot, { mode: 'token' }, { hasError: true, onAuthenticated: async () => {} });
    assert.ok(loginRoot.queryAll(n => n.getAttribute('role') === 'alert').length >= 1, 'hasError renders alert');
    const tokenInput = loginRoot.queryAll(n => n.id === 'login-token-input')[0];
    const toggleBtn = loginRoot.queryAll(n => n.tagName === 'BUTTON' && n.type === 'button')[0];
    assert.equal(tokenInput.type, 'password');
    await toggleBtn.click();
    assert.equal(tokenInput.type, 'text');
    assert.equal(toggleBtn.getAttribute('aria-pressed'), 'true');
    await toggleBtn.click();
    assert.equal(tokenInput.type, 'password');

    let imePrevented = false;
    for (const fn of tokenInput.listeners.get('keydown') || []) {
      fn({ key: 'Enter', isComposing: true, preventDefault: () => { imePrevented = true; } });
    }
    assert.equal(imePrevented, true);

    tokenInput.value = 'wrong-token';
    const form = loginRoot.queryAll(n => n.tagName === 'FORM')[0];
    for (const fn of form.listeners.get('submit') || []) {
      await fn({ preventDefault: () => {} });
    }
    await flush(20);
    assert.ok(loginRoot.queryAll(n => n.getAttribute('role') === 'alert').length >= 2);

    // 2. Signed-out view link navigates to /login
    let navigatedTo = null;
    const signedOutRoot = new FakeElement('div');
    views.renderSignedOutView(signedOutRoot, p => { navigatedTo = p; });
    const signInLink = signedOutRoot.queryAll(n => n.tagName === 'A')[0];
    await signInLink.click();
    assert.equal(navigatedTo, '/login');

    // 3. Preferences view changes language and theme across light/dark/system
    let prefChanges = 0;
    const prefsRoot = new FakeElement('div');
    await views.renderPreferencesView(prefsRoot, { onPreferenceChange: () => { prefChanges += 1; } });
    const langSel = prefsRoot.queryAll(n => n.id === 'pref-lang')[0];
    const themeSel = prefsRoot.queryAll(n => n.id === 'pref-theme')[0];
    langSel.value = 'ko';
    for (const fn of langSel.listeners.get('change') || []) fn({});
    themeSel.value = 'dark';
    for (const fn of themeSel.listeners.get('change') || []) fn({});
    assert.equal(storage.get('opermand.theme'), 'dark');
    assert.equal(prefChanges, 2);
    // Re-render with dark + auto language to exercise those hint branches
    storage.set('opermand.lang', 'auto');
    await views.renderPreferencesView(prefsRoot, {});
    storage.set('opermand.theme', 'system');
    await views.renderPreferencesView(prefsRoot, {});
    storage.set('opermand.lang', 'en');

    // Preferences view degrades cleanly when localStorage throws SecurityError
    const savedStorage = globalThis.localStorage;
    globalThis.localStorage = {
      getItem: () => { throw new Error('SecurityError: storage blocked'); },
      setItem: () => { throw new Error('SecurityError: storage blocked'); },
      removeItem: () => { throw new Error('SecurityError: storage blocked'); },
    };
    try {
      const blockedPrefsRoot = new FakeElement('div');
      await assert.doesNotReject(() => views.renderPreferencesView(blockedPrefsRoot, {}));
      const blockedThemeSel = blockedPrefsRoot.queryAll(n => n.id === 'pref-theme')[0];
      assert.equal(blockedThemeSel.value, 'system');
      blockedThemeSel.value = 'dark';
      assert.doesNotThrow(() => {
        for (const fn of blockedThemeSel.listeners.get('change') || []) fn({});
      });
    } finally {
      globalThis.localStorage = savedStorage;
    }

    // 4. Devices view: empty name validation, empty table, revoked row, and load error
    const devRoot = new FakeElement('div');
    let devPosts = 0;
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/devices' && (opts.method || 'GET') === 'POST') { devPosts += 1; return jsonResponse({}); }
      if (url === '/api/devices') {
        return jsonResponse({
          devices: [{ id: 'dev-1', name: 'OldLaptop', createdAt: '2026-12-01T00:00:00Z', revokedAt: '2026-12-02T00:00:00Z' }],
        });
      }
      return jsonResponse({});
    };
    await views.renderDevicesView(devRoot, {});
    const devForm = devRoot.queryAll(n => n.tagName === 'FORM')[0];
    const devInput = devRoot.queryAll(n => n.id === 'device-name-input')[0];
    devInput.value = '   ';
    for (const fn of devForm.listeners.get('submit') || []) await fn({ preventDefault: () => {} });
    assert.equal(devPosts, 0, 'blank device name must not POST');
    assert.ok(devRoot.queryAll(n => n.className.includes('status-pill danger')).length === 1, 'revoked device danger pill rendered');
    assert.equal(devRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Revoke').length, 0, 'revoked device must not render Revoke button');
    assert.ok(
      devRoot.queryAll(n => n.tagName === 'TD' && n.className.includes('cell-action'))
        .some(td => td.children.some(ch => ch.textContent === '—')),
      'revoked device action cell shows em-dash'
    );

    globalThis.fetch = async () => jsonResponse({ code: 'ERR', detail: 'device list failed' }, 500);
    await views.renderDevicesView(devRoot, {});
    assert.ok(devRoot.queryAll(n => n.getAttribute('role') === 'alert').length >= 1);

    // 5. Reconciliation view: cancel restores row buttons, failed/never_ran error path, and load error
    const recRoot = new FakeElement('div');
    let ops = [{ id: 'e'.repeat(48), kind: 'command', target: 'beta', finishedAt: '2026-12-07T00:00:00Z' }];
    let failReconcile = true;
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/operations/reconciliation') return jsonResponse({ unknownCount: ops.length, budget: 32, saturated: true, operations: ops });
      if (url.endsWith('/reconcile') && opts.method === 'POST') {
        if (failReconcile) return jsonResponse({ code: 'ERR', detail: 'reconcile failed' }, 500);
        ops = [];
        return jsonResponse({ ok: true });
      }
      return jsonResponse({});
    };
    await views.renderReconciliationView(recRoot, {});
    const btnFailed = recRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Mark failed')[0];
    const btnNever = recRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Mark never ran')[0];
    await btnFailed.click();
    assert.equal(btnFailed.disabled, true);
    const cancelBtn = recRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Cancel')[0];
    await cancelBtn.click();
    assert.equal(btnFailed.disabled, false, 'cancel must re-enable row buttons');

    await btnNever.click();
    const confirmBtn = recRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Confirm')[0];
    await confirmBtn.click();
    await flush(20);
    assert.ok(recRoot.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('reconcile failed')));

    // Refresh button & load error
    globalThis.fetch = async () => jsonResponse({ code: 'ERR', detail: 'rec load error' }, 500);
    const refreshBtn = recRoot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh')[0];
    await refreshBtn.click();
    await flush(20);
    assert.ok(recRoot.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('rec load error')));
  } finally {
    globalThis.localStorage = prevLocalStorage;
  }
}));

test('visibilitychange session refresh probe logs a warning instead of silently swallowing errors', veridgerCase('SSH_PORTAL-TC-UI-0220', async () => {
  api.invalidateSessionState();
  const prevWarn = console.warn;
  const origDateNow = Date.now;
  const warnings = [];
  console.warn = (...args) => warnings.push(args);
  let now = 2_000_000;
  Date.now = () => now;
  try {
    let failProbe = false;
    globalThis.fetch = async url => {
      if (url === '/api/session') {
        if (failProbe) throw new Error('transient visibility probe failure');
        return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'vis-csrf' });
      }
      if (url === '/api/source-offer') return jsonResponse({ url: 'https://github.com/jaeseongs95/Opermand' });
      const common = commonAppGetResponse(url, '4.5.2');
      if (common) return common;
      return jsonResponse({});
    };

    globalThis.location.pathname = '/';
    dispatchWin('pageshow', { persisted: true });
    await flush(30);

    globalThis.document.hidden = true;
    dispatchDoc('visibilitychange');
    now += 60_000;
    failProbe = true;
    globalThis.document.hidden = false;
    dispatchDoc('visibilitychange');
    await flush(30);

    assert.equal(warnings.length, 1);
    assert.match(String(warnings[0][0]), /Session refresh probe failed/);
  } finally {
    console.warn = prevWarn;
    Date.now = origDateNow;
    globalThis.document.hidden = false;
  }
}));

test('signOut preserves CSRF on network failure, retries once on 403, refuses false sign-out on 403/500, and styles meet WCAG 1.4.11 border contrast', veridgerCase('SSH_PORTAL-TC-UI-0262', async () => {
  api.invalidateSessionState();
  api.setCsrfToken('live-csrf-1');
  const seenCsrf = [];
  let logoutAttempts = 0;
  globalThis.fetch = async (url, opts = {}) => {
    if (url === '/logout') {
      logoutAttempts += 1;
      seenCsrf.push(opts.headers?.['X-CSRF-TOKEN'] ?? null);
      if (logoutAttempts === 1) throw new Error('network blip');
      if (logoutAttempts === 2) return jsonResponse({ code: 'CSRF' }, 403);
      return { ok: true, status: 200, type: 'basic', json: async () => ({}) };
    }
    if (url === '/api/session') {
      return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'refreshed-csrf-2' });
    }
    return jsonResponse({});
  };

  await assert.rejects(() => api.signOut(), /network blip/);
  assert.equal(seenCsrf[0], 'live-csrf-1');
  // Retry after network error still carries original CSRF, then 403 triggers probe + retry with refreshed CSRF
  const okRes = await api.signOut();
  assert.equal(okRes.status, 200);
  assert.deepEqual(seenCsrf, ['live-csrf-1', 'live-csrf-1', 'refreshed-csrf-2']);

  // Persistent 403 throws and preserves CSRF
  api.setCsrfToken('sticky-csrf');
  globalThis.fetch = async url => {
    if (url === '/logout') return jsonResponse({ code: 'FORBIDDEN' }, 403);
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'sticky-csrf' });
    return jsonResponse({});
  };
  await assert.rejects(() => api.signOut(), err => err.status === 403 && err.code === 'FORBIDDEN');

  // Persistent 500 throws
  api.setCsrfToken('csrf-500');
  globalThis.fetch = async url => {
    if (url === '/logout') return jsonResponse({ code: 'ERR' }, 500);
    return jsonResponse({});
  };
  await assert.rejects(() => api.signOut(), err => err.status === 500);

  // Admin UI styles.css WCAG 2.2 SC 1.4.11 non-text border contrast >= 3.0:1
  const fs = await import('node:fs');
  const css = fs.readFileSync(new URL('../../main/resources/static/assets/styles.css', import.meta.url), 'utf8');
  const m = css.match(/--line-strong:\s*light-dark\((#[0-9a-fA-F]{6}),\s*(#[0-9a-fA-F]{6})\)/);
  assert.ok(m, '--line-strong light-dark token must exist');
  const lum = hex => {
    const rgb = [1, 3, 5].map(i => Number.parseInt(hex.slice(i, i + 2), 16) / 255)
      .map(c => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
    return 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
  };
  const ratio = (a, b) => {
    const [hi, lo] = [lum(a), lum(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };
  assert.ok(ratio(m[1], '#ffffff') >= 3.0);
  assert.ok(ratio(m[1], '#f8fafc') >= 3.0);
  assert.ok(ratio(m[2], '#131c2b') >= 3.0);
  assert.ok(ratio(m[2], '#192437') >= 3.0);
}));
