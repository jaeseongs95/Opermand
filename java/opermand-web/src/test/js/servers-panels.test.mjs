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
  focus() { this.focusCalls = (this.focusCalls || 0) + 1; }
  blur() { this.blurCalls = (this.blurCalls || 0) + 1; }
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
  let closeCalls = 0;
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
        closeCalls += 1;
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

    // Quick shortcut button (Tab) sends Tab keysym
    const tabBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Tab')[0];
    await tabBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(inputPayloads.length, 3);
    assert.deepEqual(inputPayloads[2].actions, [
      { type: 'key', keysym: 0xff09, down: true },
      { type: 'key', keysym: 0xff09, down: false },
    ]);

    // WCAG 2.1.2 keyboard exit: Tab, Shift+Tab, and Escape are never trapped by canvasWrap; Escape moves focus to Close session
    assert.equal(canvasWrap.getAttribute('aria-describedby'), 'desktop-canvas-hint');
    assert.ok(deskPanel.queryAll(n => n.getAttribute('id') === 'desktop-canvas-hint').length === 1);
    const preventedFlags = {};
    await canvasWrap.dispatch('keydown', { key: 'Tab', preventDefault: () => { preventedFlags.Tab = true; } });
    await canvasWrap.dispatch('keydown', { key: 'Tab', shiftKey: true, preventDefault: () => { preventedFlags.ShiftTab = true; } });
    const prevCloseFocus = closeBtn.focusCalls || 0;
    await canvasWrap.dispatch('keydown', { key: 'Escape', preventDefault: () => { preventedFlags.Escape = true; } });
    await new Promise(r => setTimeout(r, 10));
    assert.equal(Boolean(preventedFlags.Tab), false);
    assert.equal(Boolean(preventedFlags.ShiftTab), false);
    assert.equal(Boolean(preventedFlags.Escape), false);
    assert.equal(closeBtn.focusCalls, prevCloseFocus + 1);
    assert.equal(inputPayloads.length, 3);

    // X11 KeySym mapping: ASCII, Latin-1 Supplement (U+00A0 to U+00FF), and Unicode > U+00FF all transmit cleanly
    const sentBefore = inputPayloads.length;
    for (const key of ['a', 'é', 'ü', '가']) {
      await canvasWrap.dispatch('keydown', { key, preventDefault: () => {} });
      await new Promise(r => setTimeout(r, 20));
    }
    // Control char in C1 range must be ignored
    await canvasWrap.dispatch('keydown', { key: '\u0085', preventDefault: () => {} });
    await new Promise(r => setTimeout(r, 15));
    assert.equal(inputPayloads.length - sentBefore, 4);
    assert.equal(inputPayloads[sentBefore].actions[0].keysym, 0x0061);
    assert.equal(inputPayloads[sentBefore + 1].actions[0].keysym, 0x00e9);
    assert.equal(inputPayloads[sentBefore + 2].actions[0].keysym, 0x00fc);
    assert.equal(inputPayloads[sentBefore + 3].actions[0].keysym, 0x0100ac00);

    // Expired status response automatically clears session and unlocks target/open/language
    await statusBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(statusCount, 2);
    assert.equal(targetSelect.disabled, false);
    assert.equal(openBtn.disabled, false);
    assert.equal(statusBtn.disabled, true);
    assert.equal(topbarLang.disabled, false);
    assert.equal(topbarLang.getAttribute('aria-disabled'), null);

    // Re-open then verify route cleanup automatically calls /api/desktop/close and unlocks all controls
    await openBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(topbarLang.disabled, true);
    assert.equal(typeof cleanupFn, 'function');
    cleanupFn();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(closeCalls, 1, 'Route leave cleanup must call /api/desktop/close');
    assert.equal(topbarLang.disabled, false);
    assert.equal(targetSelect.disabled, false);
    assert.equal(openBtn.disabled, false);
    assert.equal(closeBtn.disabled, true);
  } finally {
    globalThis.document.getElementById = prevGetById;
  }
});

test('desktop input/authenticate advances nextInputSequence even if subsequent observe fails', async () => {
  const frameDetail = JSON.stringify({
    frameId: 'f1', width: 800, height: 600, geometryRevision: 1, nextInputSequence: 1, mimeType: 'image/png', data: 'AAAA',
  });
  const sequences = [];
  globalThis.fetch = async (url, opts = {}) => {
    if (url === '/api/targets') {
      return jsonResponse({ targets: [{ id: 'alpha', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
    }
    if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
    if (url === '/api/capacity') return jsonResponse({ targets: [] });
    if (url === '/api/desktop/open') return jsonResponse({ sessionId: 's1', epoch: 1, state: 'open', detail: 'ready' });
    if (url === '/api/desktop/observe') {
      if (sequences.length === 1) return jsonResponse({ code: 'DESKTOP_TEMPORARY_ERROR' }, 500);
      return jsonResponse({ sessionId: 's1', epoch: 1, state: 'open', detail: frameDetail });
    }
    if (url === '/api/desktop/input') {
      const body = JSON.parse(opts.body);
      sequences.push(body.sequence);
      return jsonResponse({ sessionId: 's1', epoch: 1, state: 'open', detail: JSON.stringify({ sequence: body.sequence, state: 'sent' }) });
    }
    return jsonResponse({}, 404);
  };
  const root = new FakeElement('div');
  await renderServersView(root, { isStale: () => false, initialTab: 'desktop' });
  const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
  await deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0].click();
  await new Promise(r => setTimeout(r, 10));
  await deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh frame')[0].click();
  await new Promise(r => setTimeout(r, 10));

  const escBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Esc')[0];
  await escBtn.click();
  await new Promise(r => setTimeout(r, 15));
  await escBtn.click();
  await new Promise(r => setTimeout(r, 15));

  assert.deepEqual(sequences, [1, 2], 'Sequence must advance to 2 even when intermediate observe failed');
});

test('desktop viewer unlocks controls and preserves panel on real HTTP 410/409/404/500 terminal errors, showing unavailable only on unregistered 404', async () => {
  const topbarLang = new FakeElement('select');
  topbarLang.setAttribute('id', 'topbar-lang');
  const prevGetById = globalThis.document.getElementById;
  globalThis.document.getElementById = id => (id === 'topbar-lang' ? topbarLang : null);

  const terminalResponses = [
    { status: 410, body: { status: 410, code: 'DESKTOP_EXPIRED', title: 'DESKTOP_EXPIRED' } },
    { status: 410, body: { status: 410, code: 'DESKTOP_CLOSED', title: 'DESKTOP_CLOSED' } },
    { status: 409, body: { status: 409, code: 'DESKTOP_STALE_LEASE', title: 'DESKTOP_STALE_LEASE' } },
    { status: 404, body: { status: 404, code: 'DESKTOP_NOT_FOUND', title: 'DESKTOP_NOT_FOUND' } },
    { status: 500, body: { status: 500, code: 'DESKTOP_TRANSPORT_CLOSED', title: 'DESKTOP_TRANSPORT_CLOSED' } },
  ];
  let statusIdx = 0;
  let openMode = 'ok';

  try {
    globalThis.fetch = async url => {
      if (url === '/api/targets') {
        return jsonResponse({ targets: [{ id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
      }
      if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
      if (url === '/api/capacity') return jsonResponse({ targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
      if (url === '/api/desktop/open') {
        if (openMode === 'unregistered') {
          return jsonResponse({ status: 404, title: 'Not Found' }, 404);
        }
        return jsonResponse({ sessionId: `s-${statusIdx}`, epoch: 1, state: 'active', targetId: 'desk-1', detail: 'ready' });
      }
      if (url === '/api/desktop/status') {
        const next = terminalResponses[statusIdx++];
        return jsonResponse(next.body, next.status);
      }
      return jsonResponse({}, 404);
    };

    const root = new FakeElement('div');
    await renderServersView(root, { isStale: () => false, initialTab: 'desktop' });
    const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
    const targetSelect = deskPanel.queryAll(n => n.tagName === 'SELECT')[0];
    const openBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
    const statusBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Check status')[0];

    for (const expected of terminalResponses) {
      await openBtn.click();
      await new Promise(r => setTimeout(r, 15));
      assert.equal(targetSelect.disabled, true, expected.body.code);
      assert.equal(openBtn.disabled, true, expected.body.code);
      assert.equal(topbarLang.disabled, true, expected.body.code);

      await statusBtn.click();
      await new Promise(r => setTimeout(r, 15));
      assert.equal(targetSelect.disabled, false, `target unlocked after ${expected.body.code}`);
      assert.equal(openBtn.disabled, false, `open unlocked after ${expected.body.code}`);
      assert.equal(statusBtn.disabled, true, `status disabled after ${expected.body.code}`);
      assert.equal(topbarLang.disabled, false, `lang unlocked after ${expected.body.code}`);
      assert.equal(
        deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session').length,
        1,
        `panel preserved after ${expected.body.code}`
      );
    }

    // Genuine unregistered 404 (no DESKTOP_* code) transitions panel to desktopUnavailable
    openMode = 'unregistered';
    await openBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(topbarLang.disabled, false);
    assert.equal(deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session').length, 0);
    assert.match(deskPanel.fullText(), /Remote desktop control is not enabled on this server/);
  } finally {
    globalThis.document.getElementById = prevGetById;
  }
});

test('in-flight desktop request settling after route navigation never re-locks global #topbar-lang', async () => {
  const topbarLang = new FakeElement('select');
  topbarLang.setAttribute('id', 'topbar-lang');
  const prevGetById = globalThis.document.getElementById;
  globalThis.document.getElementById = id => (id === 'topbar-lang' ? topbarLang : null);

  let stale = false;
  let cleanupFn = null;
  let resolvePendingStatus = null;

  try {
    globalThis.fetch = async url => {
      if (url === '/api/targets') {
        return jsonResponse({ targets: [{ id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
      }
      if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
      if (url === '/api/capacity') return jsonResponse({ targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
      if (url === '/api/desktop/open') {
        return jsonResponse({ sessionId: 's-race', epoch: 1, state: 'active', targetId: 'desk-1', detail: 'ready' });
      }
      if (url === '/api/desktop/status') {
        return new Promise(resolve => {
          resolvePendingStatus = () => resolve(jsonResponse({ sessionId: 's-race', epoch: 1, state: 'active', detail: 'ready' }));
        });
      }
      return jsonResponse({}, 404);
    };

    const root = new FakeElement('div');
    await renderServersView(root, {
      registerCleanup: fn => { cleanupFn = fn; },
      isStale: () => stale,
      initialTab: 'desktop',
    });

    const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
    const openBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
    const statusBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Check status')[0];

    await openBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(topbarLang.disabled, true);

    // Start in-flight /api/desktop/status, then navigate away before it resolves
    void statusBtn.click();
    await new Promise(r => setTimeout(r, 10));
    assert.equal(typeof resolvePendingStatus, 'function');

    stale = true;
    cleanupFn();
    assert.equal(topbarLang.disabled, false);

    // Pending response resolves after route leave: #topbar-lang must remain unlocked
    resolvePendingStatus();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(topbarLang.disabled, false);
    assert.equal(topbarLang.getAttribute('aria-disabled'), null);

    // Also verify rejected in-flight request settling after route leave keeps #topbar-lang unlocked
    stale = false;
    let rejectPendingStatus = null;
    globalThis.fetch = async url => {
      if (url === '/api/targets') {
        return jsonResponse({ targets: [{ id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
      }
      if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
      if (url === '/api/capacity') return jsonResponse({ targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
      if (url === '/api/desktop/open') {
        return jsonResponse({ sessionId: 's-race-err', epoch: 1, state: 'active', targetId: 'desk-1', detail: 'ready' });
      }
      if (url === '/api/desktop/status') {
        return new Promise((_resolve, reject) => {
          rejectPendingStatus = () => reject(new Error('network drop'));
        });
      }
      return jsonResponse({}, 404);
    };
    const root2 = new FakeElement('div');
    let cleanupFn2 = null;
    await renderServersView(root2, {
      registerCleanup: fn => { cleanupFn2 = fn; },
      isStale: () => stale,
      initialTab: 'desktop',
    });
    const deskPanel2 = root2.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
    await deskPanel2.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0].click();
    await new Promise(r => setTimeout(r, 15));
    assert.equal(topbarLang.disabled, true);
    void deskPanel2.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Check status')[0].click();
    await new Promise(r => setTimeout(r, 10));
    stale = true;
    cleanupFn2();
    assert.equal(topbarLang.disabled, false);
    rejectPendingStatus();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(topbarLang.disabled, false);
    assert.equal(topbarLang.getAttribute('aria-disabled'), null);
  } finally {
    globalThis.document.getElementById = prevGetById;
  }
});

test('refreshing sibling panels after a target change preserves active desktop session handle and allows clean close', async () => {
  const topbarLang = new FakeElement('select');
  topbarLang.setAttribute('id', 'topbar-lang');
  const prevGetById = globalThis.document.getElementById;
  globalThis.document.getElementById = id => (id === 'topbar-lang' ? topbarLang : null);

  let targetToggleDone = false;
  let closeCalls = 0;
  const frameDetail = JSON.stringify({
    frameId: 'f1',
    width: 800,
    height: 600,
    geometryRevision: 1,
    nextInputSequence: 1,
    mimeType: 'image/png',
    data: 'AAAA',
  });

  try {
    globalThis.fetch = async (url, opts = {}) => {
      const method = opts.method || 'GET';
      if (url === '/api/targets') {
        const targets = targetToggleDone
          ? [
            { id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), enabled: true, capabilities: { desktop: true } },
            { id: 'desk-2', os: 'linux', revision: 'b'.repeat(64), enabled: true, capabilities: { desktop: true } },
          ]
          : [{ id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), enabled: true, capabilities: { desktop: true } }];
        return jsonResponse({ targets });
      }
      if (url === '/api/targets/manage' && method === 'GET') {
        return jsonResponse({
          targets: [{
            id: 'desk-1',
            displayName: 'Desk 1',
            os: 'linux',
            enabled: !targetToggleDone,
            origin: 'managed',
            readProfile: 'r1',
            writeProfile: 'w1',
            revision: 'r'.repeat(64),
          }],
          profiles: ['r1', 'w1'],
        });
      }
      if (url === '/api/targets/manage/desk-1' && method === 'PUT') {
        targetToggleDone = true;
        return jsonResponse({ ok: true });
      }
      if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
      if (url === '/api/capacity') return jsonResponse({ version: 1, queueCapacity: 10, maxConcurrency: 2, targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
      if (url === '/api/desktop/open') {
        return jsonResponse({ sessionId: 's-keep', epoch: 7, state: 'active', targetId: 'desk-1', detail: frameDetail });
      }
      if (url === '/api/desktop/close') {
        closeCalls += 1;
        return jsonResponse({ sessionId: 's-keep', epoch: 7, state: 'closed', detail: '{}' });
      }
      return jsonResponse({}, 404);
    };

    const root = new FakeElement('div');
    await renderServersView(root, { isStale: () => false, initialTab: 'desktop' });
    await new Promise(r => setTimeout(r, 20));

    const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
    const targetSelect = deskPanel.queryAll(n => n.tagName === 'SELECT')[0];
    const openBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
    const closeBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Close session')[0];
    const canvasWrap = deskPanel.queryAll(n => n.className.includes('desktop-canvas-wrap'))[0];

    await openBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(closeBtn.disabled, false);
    assert.equal(openBtn.disabled, true);
    assert.equal(topbarLang.disabled, true);
    assert.equal(canvasWrap.hidden, false);

    // Toggle target in Targets tab -> triggers onTargetsChanged -> refreshSiblingPanels()
    const targetsPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-targets')[0];
    const disableBtn = targetsPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Disable')[0];
    assert.ok(disableBtn, 'Expected Disable button in managed targets panel');
    await disableBtn.click();
    await new Promise(r => setTimeout(r, 30));

    // Active desktop session handle and controls must stay intact (not wiped or orphaned)
    assert.equal(targetToggleDone, true);
    assert.equal(closeBtn.disabled, false);
    assert.equal(openBtn.disabled, true);
    assert.equal(targetSelect.disabled, true);
    assert.equal(topbarLang.disabled, true);
    assert.equal(canvasWrap.hidden, false);
    assert.equal(targetSelect.children.length, 2);

    // Closing now sends /api/desktop/close cleanly and releases locks
    await closeBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(closeCalls, 1);
    assert.equal(closeBtn.disabled, true);
    assert.equal(openBtn.disabled, false);
    assert.equal(targetSelect.disabled, false);
    assert.equal(topbarLang.disabled, false);
  } finally {
    globalThis.document.getElementById = prevGetById;
  }
});

test('in-flight /api/desktop/open resolving after route leave closes the newly created session with keepalive', async () => {
  const topbarLang = new FakeElement('select');
  topbarLang.setAttribute('id', 'topbar-lang');
  const prevGetById = globalThis.document.getElementById;
  globalThis.document.getElementById = id => (id === 'topbar-lang' ? topbarLang : null);

  let stale = false;
  let cleanupFn = null;
  let resolveOpen = null;
  const closeRequests = [];

  try {
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/targets') {
        return jsonResponse({ targets: [{ id: 'desk-1', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }] });
      }
      if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
      if (url === '/api/capacity') return jsonResponse({ version: 1, queueCapacity: 10, maxConcurrency: 2, targets: [] });
      if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 0, running: 0 });
      if (url === '/api/desktop/open') {
        return new Promise(resolve => {
          resolveOpen = () => resolve(jsonResponse({ sessionId: 's-orphan', epoch: 3, state: 'active', targetId: 'desk-1', detail: 'ready' }));
        });
      }
      if (url === '/api/desktop/close') {
        closeRequests.push({ body: JSON.parse(opts.body), keepalive: Boolean(opts.keepalive) });
        return jsonResponse({ sessionId: 's-orphan', epoch: 3, state: 'closed', detail: '{}' });
      }
      return jsonResponse({}, 404);
    };

    const root = new FakeElement('div');
    await renderServersView(root, {
      registerCleanup: fn => { cleanupFn = fn; },
      isStale: () => stale,
      initialTab: 'desktop',
    });

    const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
    const openBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];

    const openPromise = openBtn.click();
    await new Promise(r => setTimeout(r, 10));
    assert.ok(typeof resolveOpen === 'function', 'Expected /api/desktop/open to be in flight');

    // User leaves the route while /api/desktop/open is still pending
    stale = true;
    cleanupFn();
    assert.equal(closeRequests.length, 0);

    // Delayed /api/desktop/open response arrives after route leave -> must immediately close s-orphan
    resolveOpen();
    await openPromise;
    await new Promise(r => setTimeout(r, 15));

    assert.equal(closeRequests.length, 1, 'Expected immediate best-effort /api/desktop/close for orphaned session');
    assert.deepEqual(closeRequests[0], { body: { sessionId: 's-orphan', epoch: 3 }, keepalive: true });
    assert.equal(topbarLang.disabled, false);
  } finally {
    globalThis.document.getElementById = prevGetById;
  }
});

test('renderServersView propagates route AbortSignal to initial panel loads and aborts superseded metrics refreshes', async () => {
  const seenSignals = new Map();
  const routeController = new AbortController();
  globalThis.fetch = async (url, opts = {}) => {
    seenSignals.set(url, opts.signal);
    return new Promise((_, reject) => {
      opts.signal.addEventListener('abort', () => {
        const err = new Error('aborted');
        err.name = 'AbortError';
        reject(err);
      });
    });
  };
  const abortRoot = new FakeElement('div');
  const pendingRender = renderServersView(abortRoot, {
    isStale: () => routeController.signal.aborted,
    signal: routeController.signal,
  });
  await new Promise(r => setTimeout(r, 10));
  assert.ok(seenSignals.get('/api/targets') && !seenSignals.get('/api/targets').aborted);
  assert.ok(seenSignals.get('/api/capacity') && !seenSignals.get('/api/capacity').aborted);
  assert.ok(seenSignals.get('/api/command-policy') && !seenSignals.get('/api/command-policy').aborted);
  routeController.abort();
  await pendingRender;
  assert.equal(seenSignals.get('/api/targets').aborted, true);
  assert.equal(seenSignals.get('/api/capacity').aborted, true);
  assert.equal(seenSignals.get('/api/command-policy').aborted, true);
});

test('renderServersView covers tab keyboard nav, capacity save & error, desktop pointer click/sendText/Shift+key, and panel load errors', async () => {
  const postedCapacity = [];
  const desktopInputs = [];
  let failCapacitySave = false;
  let targetsList = [{ id: 'desk-1', displayName: 'Desk One', os: 'linux', revision: 'r'.repeat(64), capabilities: { desktop: true } }];

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/targets') return jsonResponse({ targets: targetsList });
    if (url === '/api/targets/manage') return jsonResponse({ version: 1, targets: [], profiles: [] });
    if (url === '/api/command-policy') return jsonResponse({ revision: 1, policy: { targets: [] } });
    if (url === '/api/capacity' && method === 'GET') {
      return jsonResponse({ version: 2, queueCapacity: 20, maxConcurrency: 4, targets: [{ targetId: 'desk-1', queueCapacity: 5, maxConcurrency: 1 }] });
    }
    if (url === '/api/capacity' && method === 'POST') {
      postedCapacity.push(JSON.parse(opts.body));
      if (failCapacitySave) return jsonResponse({ detail: 'capacity conflict' }, 409);
      return jsonResponse({ version: 3, queueCapacity: 20, maxConcurrency: 4, targets: [] });
    }
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ queued: 1, running: 2 });
    if (url === '/api/desktop/open') {
      return jsonResponse({ sessionId: 's-ui', epoch: 1, state: 'active', targetId: 'desk-1', detail: 'ok' });
    }
    if (url === '/api/desktop/observe') {
      return jsonResponse({
        sessionId: 's-ui', epoch: 1, state: 'active', targetId: 'desk-1',
        detail: JSON.stringify({
          frameId: 'f1', geometryRevision: 1, width: 1000, height: 500, nextInputSequence: 1,
          imageDataUrl: 'data:image/png;base64,AA==',
        }),
      });
    }
    if (url === '/api/desktop/input') {
      desktopInputs.push(JSON.parse(opts.body));
      return jsonResponse({ sessionId: 's-ui', epoch: 1, state: 'active', targetId: 'desk-1', detail: 'ok' });
    }
    if (url === '/api/desktop/close') {
      return jsonResponse({ sessionId: 's-ui', epoch: 1, state: 'closed', detail: '{}' });
    }
    return jsonResponse({}, 404);
  };

  let cleanupFn = null;
  const root = new FakeElement('div');
  await renderServersView(root, { registerCleanup: fn => { cleanupFn = fn; } });

  // Tab keyboard navigation: ArrowRight, ArrowLeft, End, Home
  const tabs = root.queryAll(n => n.getAttribute('role') === 'tab');
  assert.equal(tabs.length, 4);
  await tabs[0].dispatch('keydown', { key: 'ArrowRight' });
  assert.equal(tabs[1].getAttribute('aria-selected'), 'true');
  assert.ok(tabs[1].focusCalls >= 1);
  await tabs[1].dispatch('keydown', { key: 'ArrowLeft' });
  assert.equal(tabs[0].getAttribute('aria-selected'), 'true');
  await tabs[0].dispatch('keydown', { key: 'End' });
  assert.equal(tabs[3].getAttribute('aria-selected'), 'true');
  await tabs[3].dispatch('keydown', { key: 'Home' });
  assert.equal(tabs[0].getAttribute('aria-selected'), 'true');

  // Capacity form submission (success + error)
  const capPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-capacity')[0];
  const capForm = capPanel.queryAll(n => n.tagName === 'FORM')[0];
  const capInputs = capPanel.queryAll(n => n.tagName === 'INPUT');
  capInputs[0].value = '8';
  capInputs[1].value = '2';
  await capForm.dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(postedCapacity.length, 1);
  assert.deepEqual(postedCapacity[0].targets, [{ targetId: 'desk-1', queueCapacity: 8, maxConcurrency: 2 }]);
  assert.equal(postedCapacity[0].expectedVersion, 2);

  failCapacitySave = true;
  await capForm.dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.ok(capPanel.fullText().includes('capacity conflict'));
  failCapacitySave = false;

  // Desktop panel: open -> observe -> frameImg click -> sendText -> Shift+Tab -> Escape with closeBtn disabled
  const deskPanel = root.queryAll(n => n.getAttribute('id') === 'servers-panel-desktop')[0];
  const openBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Open session')[0];
  await openBtn.click();
  await new Promise(r => setTimeout(r, 20));
  const observeBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh frame')[0];
  await observeBtn.click();
  await new Promise(r => setTimeout(r, 20));

  const frameImg = deskPanel.queryAll(n => n.tagName === 'IMG')[0];
  frameImg.clientWidth = 500;
  frameImg.clientHeight = 250;
  frameImg.getBoundingClientRect = () => ({ left: 10, top: 20, width: 500, height: 250 });
  await frameImg.dispatch('click', { clientX: 260, clientY: 145 });
  await new Promise(r => setTimeout(r, 25));
  assert.ok(desktopInputs.some(req => req.actions?.[0]?.type === 'pointer' && req.actions[0].x === 500 && req.actions[0].y === 250));

  const textInput = deskPanel.queryAll(n => n.tagName === 'INPUT' && n.type === 'text')[0];
  const sendTextBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Send text')[0];
  textInput.value = 'hello world';
  await sendTextBtn.click();
  await new Promise(r => setTimeout(r, 25));
  assert.ok(desktopInputs.some(req => req.actions?.[0]?.type === 'text' && req.actions[0].text === 'hello world'));
  assert.equal(textInput.value, '');

  const canvasWrap = deskPanel.queryAll(n => n.className.includes('desktop-canvas-wrap'))[0];
  await canvasWrap.dispatch('keydown', { key: 'Enter', shiftKey: true });
  await new Promise(r => setTimeout(r, 20));
  assert.ok(desktopInputs.some(req => req.actions?.some(a => a.keysym === 0xffe1)));

  // Escape when closeBtn is disabled focuses desktop tab button
  const closeBtn = deskPanel.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Close session')[0];
  closeBtn.disabled = true;
  await canvasWrap.dispatch('keydown', { key: 'Escape', shiftKey: true });
  assert.ok(tabs[3].focusCalls >= 1);
  closeBtn.disabled = false;

  cleanupFn?.();

  // Panel load errors (capacity 500, policy 500, empty read-only targets fallback when /api/targets/manage returns 404)
  globalThis.fetch = async url => {
    if (url === '/api/targets') return jsonResponse({ targets: [] });
    if (url === '/api/targets/manage') return jsonResponse({ detail: 'disabled' }, 404);
    if (url === '/api/capacity') return jsonResponse({ detail: 'cap err' }, 500);
    if (url === '/api/command-policy') return jsonResponse({ detail: 'pol err' }, 500);
    return jsonResponse({}, 404);
  };
  const errRoot = new FakeElement('div');
  await renderServersView(errRoot, {});
  assert.ok(errRoot.fullText().includes('cap err'));
  assert.ok(errRoot.fullText().includes('pol err'));
});
