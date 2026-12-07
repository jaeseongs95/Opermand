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
    if (k === 'type') this.type = String(v);
    if (k === 'href') this.href = String(v);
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
  async dispatch(type, ev = {}) {
    for (const fn of this.listeners.get(type) || []) {
      await fn({ preventDefault: () => {}, ...ev });
    }
  }
  append(...nodes) {
    this.children.push(...nodes);
    if (this.tagName === 'SELECT' && !this.value) {
      const opt = this.children.find(c => c?.tagName === 'OPTION');
      if (opt) this.value = opt.value;
    }
  }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  get lastElementChild() { return this.children.at(-1) ?? null; }
  focus() {}
  scrollIntoView() {}
  fullText() {
    let out = this.textContent || '';
    for (const ch of this.children) {
      if (ch instanceof FakeElement) out += ' ' + ch.fullText();
      else if (ch && typeof ch.textContent === 'string') out += ' ' + ch.textContent;
    }
    return out.trim();
  }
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
globalThis.sessionStorage = { getItem: () => null, removeItem: () => {}, setItem: () => {} };

const { renderServersView } = await import('../../main/resources/static/assets/servers-panels.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

test('desktop authentication sends credential and sas actions cleanly and rejects unlock or empty credentials', async () => {
  const authCalls = [];
  const requestedUrls = [];
  const frameDetail = JSON.stringify({ frameId: 'f1', width: 800, height: 600, geometryRevision: 1, nextInputSequence: 1, data: '' });

  globalThis.fetch = async (url, opts) => {
    requestedUrls.push(url);
    if (url === '/api/targets') {
      return jsonResponse({ targets: [{ id: 'alpha', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
    }
    if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
    if (url === '/api/capacity') return jsonResponse({});
    if (url === '/api/desktop/open') return jsonResponse({ sessionId: 's1', epoch: 1, state: 'active', detail: frameDetail });
    if (url === '/api/desktop/observe') return jsonResponse({ sessionId: 's1', epoch: 1, state: 'active', detail: frameDetail });
    if (url === '/api/desktop/authenticate') {
      authCalls.push(JSON.parse(opts.body));
      return jsonResponse({ sessionId: 's1', epoch: 1, state: 'active', detail: frameDetail });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderServersView(root, { isStale: () => false });

  const tabs = root.queryAll(n => n.getAttribute('role') === 'tab');
  assert.equal(tabs.length, 4);
  assert.equal(tabs.some(t => t.getAttribute('id') === 'servers-tab-agent-cli'), false);
  assert.equal(requestedUrls.some(u => u.startsWith('/api/agent-cli')), false);

  const openBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
  await openBtn.click();
  await new Promise(r => setTimeout(r, 10));

  const authBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Send credential')[0];
  const sasBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Send Ctrl+Alt+Del')[0];
  const authInput = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'password')[0];

  // Empty credential blocked without HTTP call
  await authBtn.click();
  assert.equal(authCalls.length, 0);

  // Non-empty credential sends action: 'credential'
  authInput.value = 'my-unlock-secret';
  await authBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(authCalls.length, 1);
  assert.equal(authCalls[0].action, 'credential');
  assert.equal(authCalls[0].value, 'my-unlock-secret');

  // SAS sends action: 'sas' with null value
  await sasBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(authCalls.length, 2);
  assert.equal(authCalls[1].action, 'sas');
  assert.equal(authCalls[1].value, null);
});

test('renderServersView supports initialTab=capacity deep link and SPA link to /bridge?tab=capacity', async () => {
  globalThis.fetch = async url => {
    if (url === '/api/targets') {
      return jsonResponse({ targets: [{ id: 'alpha', os: 'linux', revision: 'r'.repeat(64) }] });
    }
    if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
    if (url === '/api/capacity') return jsonResponse({ version: 2, queueCapacity: 20, maxConcurrency: 2, targets: [] });
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderServersView(root, { isStale: () => false, initialTab: 'capacity' });

  const capTab = root.queryAll(n => n.getAttribute('id') === 'servers-tab-capacity')[0];
  const capPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-capacity')[0];
  assert.equal(capTab.getAttribute('aria-selected'), 'true');
  assert.equal(capPanel.hidden, false);

  const globalLink = root.queryAll(n => n.tagName === 'A' && n.getAttribute('href') === '/bridge?tab=capacity')[0];
  assert.ok(globalLink);
  assert.equal(globalLink.getAttribute('data-nav-path'), '/bridge?tab=capacity');
});

test('capacity panel displays live per-target queued/running metrics and updates on Refresh', async () => {
  let metricsRound = 0;
  const metricUrls = [];
  globalThis.fetch = async url => {
    if (url === '/api/targets') {
      return jsonResponse({ targets: [{ id: 'alpha', os: 'linux', revision: 'r'.repeat(64) }] });
    }
    if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
    if (url === '/api/capacity') {
      return jsonResponse({
        version: 2,
        queueCapacity: 20,
        maxConcurrency: 2,
        targets: [{ targetId: 'alpha', queueCapacity: 10, maxConcurrency: 1 }],
      });
    }
    if (url.startsWith('/api/automation-metrics')) {
      metricUrls.push(url);
      metricsRound += 1;
      return jsonResponse(metricsRound === 1 ? { queued: 3, running: 1 } : { queued: 5, running: 2 });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderServersView(root, { isStale: () => false, initialTab: 'capacity' });
  await new Promise(r => setTimeout(r, 20));

  assert.equal(metricUrls[0], '/api/automation-metrics?target=alpha');
  const capPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-capacity')[0];
  assert.match(capPanel.fullText(), /Queued 3\/10 · Running 1\/1/);

  const refreshBtn = capPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh live counts')[0];
  assert.ok(refreshBtn, 'Expected Refresh live counts button in Capacity panel');
  await refreshBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.match(capPanel.fullText(), /Queued 5\/10 · Running 2\/1/);
});

test('desktop panel handles OWNER_REAUTH_REQUIRED on open and authenticate without session shadowing', async () => {
  const frameDetail = JSON.stringify({ frameId: 'f1', width: 800, height: 600, geometryRevision: 1, nextInputSequence: 1, data: '' });
  let openNeedsStepUp = true;
  let authNeedsStepUp = true;
  const postedUrls = [];

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (method === 'POST') postedUrls.push(url);
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'desktop-csrf' });
    if (url === '/api/targets') {
      return jsonResponse({ targets: [{ id: 'alpha', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
    }
    if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
    if (url === '/api/capacity') return jsonResponse({ targets: [] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
    if (url === '/api/desktop/open' && method === 'POST') {
      if (openNeedsStepUp) return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      return jsonResponse({ sessionId: 'desk-1', epoch: 1, state: 'active', detail: frameDetail });
    }
    if (url === '/api/desktop/observe') {
      return jsonResponse({ sessionId: 'desk-1', epoch: 1, state: 'active', detail: frameDetail });
    }
    if (url === '/api/desktop/authenticate' && method === 'POST') {
      if (authNeedsStepUp) return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      return jsonResponse({ sessionId: 'desk-1', epoch: 1, state: 'active', detail: frameDetail });
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      if (openNeedsStepUp) openNeedsStepUp = false;
      else authNeedsStepUp = false;
      return jsonResponse({ authenticated: true, csrfToken: 'desktop-stepup-csrf' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  await renderServersView(root, { isStale: () => false, session: { mode: 'token', authenticated: true } });

  // Open desktop -> 403 OWNER_REAUTH_REQUIRED -> Step-Up -> retries /api/desktop/open
  const openBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
  await openBtn.click();
  await new Promise(r => setTimeout(r, 20));
  const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
  let stepUpBox = deskPanel.queryAll(n => n.className.includes('step-up-prompt'))[0];
  assert.ok(stepUpBox, 'Expected Step-Up prompt on desktop open');
  stepUpBox.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0].value = 'admin-secret';
  await stepUpBox.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0].click();
  await new Promise(r => setTimeout(r, 20));

  // Send SAS -> 403 OWNER_REAUTH_REQUIRED -> Step-Up -> retries /api/desktop/authenticate
  const sasBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Send Ctrl+Alt+Del')[0];
  await sasBtn.click();
  await new Promise(r => setTimeout(r, 20));
  stepUpBox = deskPanel.queryAll(n => n.className.includes('step-up-prompt'))[0];
  assert.ok(stepUpBox, 'Expected Step-Up prompt on desktop authenticate');
  stepUpBox.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0].value = 'admin-secret';
  await stepUpBox.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0].click();
  await new Promise(r => setTimeout(r, 20));

  assert.equal(postedUrls.filter(u => u === '/api/desktop/open').length, 2);
  assert.equal(postedUrls.filter(u => u === '/api/desktop/authenticate').length, 2);
  assert.equal(postedUrls.filter(u => u === '/api/session/reauth').length, 2);
});

test('desktop viewer supports /api/desktop/status, canvas keydown/shortcuts, and active-session target/open/language locks', async () => {
  const topbarLang = new FakeElement('select');
  topbarLang.setAttribute('id', 'topbar-lang');
  const prevGetById = globalThis.document.getElementById;
  globalThis.document.getElementById = id => (id === 'topbar-lang' ? topbarLang : null);

  let statusCount = 0;
  const inputPayloads = [];
  let cleanupFn = null;
  const frameDetail = JSON.stringify({
    frameId: 'f1',
    width: 1280,
    height: 720,
    geometryRevision: 2,
    nextInputSequence: 1,
    mimeType: 'image/png',
    data: 'AAAA',
  });

  try {
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/targets') {
        return jsonResponse({ targets: [{ id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
      }
      if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
      if (url === '/api/capacity') return jsonResponse({ targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
      if (url === '/api/desktop/open') {
        return jsonResponse({ sessionId: 's-live', epoch: 3, state: 'active', detail: 'ready' });
      }
      if (url === '/api/desktop/status') {
        statusCount += 1;
        if (statusCount === 1) {
          return jsonResponse({ sessionId: 's-live', epoch: 3, state: 'active', detail: 'ready' });
        }
        return jsonResponse({ sessionId: 's-live', epoch: 3, state: 'expired', detail: 'expired' });
      }
      if (url === '/api/desktop/observe') {
        return jsonResponse({ sessionId: 's-live', epoch: 3, state: 'active', detail: frameDetail });
      }
      if (url === '/api/desktop/input') {
        inputPayloads.push(JSON.parse(opts.body));
        return jsonResponse({ sessionId: 's-live', epoch: 3, state: 'active', detail: '{"sequence":1,"state":"accepted"}' });
      }
      if (url === '/api/desktop/close') {
        return jsonResponse({ sessionId: 's-live', epoch: 3, state: 'closed', detail: '{}' });
      }
      return jsonResponse({}, 404);
    };

    const root = new FakeElement('div');
    await renderServersView(root, {
      registerCleanup: fn => { cleanupFn = fn; },
      isStale: () => false,
      initialTab: 'desktop',
    });

    const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
    const targetSelect = deskPanel.queryAll(n => n.tagName === 'SELECT')[0];
    const openBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
    const statusBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Check status')[0];
    const observeBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh frame')[0];
    const closeBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Close session')[0];
    const escBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Esc')[0];
    const canvasWrap = deskPanel.queryAll(n => n.className.includes('desktop-canvas-wrap'))[0];

    // Before open: unlocked, status disabled
    assert.equal(targetSelect.disabled, false);
    assert.equal(openBtn.disabled, false);
    assert.equal(statusBtn.disabled, true);
    assert.equal(topbarLang.disabled, false);

    // Open session -> locks target, openBtn, and #topbar-lang
    await openBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(targetSelect.disabled, true);
    assert.equal(openBtn.disabled, true);
    assert.equal(statusBtn.disabled, false);
    assert.equal(topbarLang.disabled, true);
    assert.equal(topbarLang.getAttribute('aria-disabled'), 'true');

    // Observe to obtain frame
    await observeBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(canvasWrap.hidden, false);

    // Check status -> calls /api/desktop/status and preserves active frame + locks
    await statusBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(statusCount, 1);
    assert.equal(canvasWrap.hidden, false);
    assert.equal(topbarLang.disabled, true);
    assert.match(deskPanel.fullText(), /ready/);

    // IME composing keydown is ignored
    await canvasWrap.dispatch('keydown', { key: 'a', isComposing: true });
    await new Promise(r => setTimeout(r, 10));
    assert.equal(inputPayloads.length, 0);

    // Modifier-only keydown is ignored
    await canvasWrap.dispatch('keydown', { key: 'Control', ctrlKey: true });
    await new Promise(r => setTimeout(r, 10));
    assert.equal(inputPayloads.length, 0);

    // Ctrl+C shortcut via canvas keydown sends modifier + key press/release actions
    let prevented = false;
    await canvasWrap.dispatch('keydown', { key: 'c', ctrlKey: true, preventDefault: () => { prevented = true; } });
    await new Promise(r => setTimeout(r, 20));
    assert.equal(prevented, true);
    assert.equal(inputPayloads.length, 1);
    assert.deepEqual(inputPayloads[0].actions, [
      { type: 'key', keysym: 0xffe3, down: true },
      { type: 'key', keysym: 0x0063, down: true },
      { type: 'key', keysym: 0x0063, down: false },
      { type: 'key', keysym: 0xffe3, down: false },
    ]);

    // Quick shortcut button (Esc) sends Escape keysym
    await escBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(inputPayloads.length, 2);
    assert.deepEqual(inputPayloads[1].actions, [
      { type: 'key', keysym: 0xff1b, down: true },
      { type: 'key', keysym: 0xff1b, down: false },
    ]);

    // Expired status response automatically clears session and unlocks target/open/language
    await statusBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(statusCount, 2);
    assert.equal(targetSelect.disabled, false);
    assert.equal(openBtn.disabled, false);
    assert.equal(statusBtn.disabled, true);
    assert.equal(topbarLang.disabled, false);
    assert.equal(topbarLang.getAttribute('aria-disabled'), null);

    // Re-open then verify route cleanup unlocks #topbar-lang even without close click
    await openBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(topbarLang.disabled, true);
    assert.equal(typeof cleanupFn, 'function');
    cleanupFn();
    assert.equal(topbarLang.disabled, false);

    // Close also keeps controls unlocked cleanly
    await closeBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(targetSelect.disabled, false);
    assert.equal(openBtn.disabled, false);
  } finally {
    globalThis.document.getElementById = prevGetById;
  }
});
