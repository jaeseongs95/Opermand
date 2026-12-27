import assert from 'node:assert/strict';
import test from 'node:test';
import { FakeElement } from './helpers/fake-dom.mjs';
import { assertAbortsOnRouteLeave } from './helpers/test-fixtures.mjs';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UI');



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

test('renderBridgeView omits release/update UI, hides duplicate BRIDGE_ADMIN_SESSION_MAX_SECONDS, and honors initialTab', veridgerCase('SSH_PORTAL-TC-UI-0146', async () => {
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
}));

test('renderBridgeView requires ack before save/restart, handles step-up, localizes env errors, allows resetting select overrides to empty, and aborts on route leave', veridgerCase('SSH_PORTAL-TC-UI-0147', async () => {
  const saves = [];
  const restarts = [];
  let needStepUp = true;
  let forceSaveError = null;
  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'bridge-csrf' });
    if (url === '/api/environment' && method === 'GET') {
      return jsonResponse({
        revision: 'rev-1234567890ab',
        entries: [
          { key: 'BRIDGE_DISPLAY_NAME', value: 'Opermand', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_UI_ENABLED', value: 'true', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_HOST_KEY_MODE', value: 'tofu', editable: true, secret: false, configured: true },
        ],
      });
    }
    if (url === '/api/environment' && method === 'POST') {
      saves.push(JSON.parse(opts.body));
      if (forceSaveError) return jsonResponse({ code: forceSaveError, detail: 'bad setting' }, 400);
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

  const saveBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Save')[0];
  const restartBtnInit = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Restart service')[0];
  const ackHint = root.queryAll(n => n.className.includes('env-ack-hint'))[0];
  assert.equal(saveBtn.disabled, true, 'Save must remain disabled until acknowledgement is checked');
  assert.equal(restartBtnInit.disabled, true, 'Restart must remain disabled until acknowledgement is checked');
  assert.equal(ackHint.hidden, false, 'Acknowledgement hint must be visible while unchecked');

  // Direct form submit while unchecked must block the request locally and display a localized error.
  const form = root.queryAll(n => n.tagName === 'FORM')[0];
  await form.dispatch('submit');
  assert.equal(saves.length, 0);
  assert.ok(root.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('Check the confirmation box')));

  // Checking acknowledgement enables Save & Restart and triggers step-up retry with acknowledged: true.
  const ackCheck = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0];
  assert.ok(ackCheck, 'Expected acknowledgement checkbox');
  ackCheck.checked = true;
  await ackCheck.dispatch('change');
  assert.equal(saveBtn.disabled, false);
  assert.equal(restartBtnInit.disabled, false);
  assert.equal(ackHint.hidden, true);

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
    acknowledged: true,
  });

  // Resetting boolean and host-key selects back to Default sends empty strings cleanly.
  const selects = root.queryAll(n => n.tagName === 'SELECT' && n.className === 'env-control');
  assert.equal(selects.length, 2);
  selects[0].value = '';
  await selects[0].dispatch('change');
  selects[1].value = '';
  await selects[1].dispatch('change');
  const ackCheckReset = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0];
  ackCheckReset.checked = true;
  await ackCheckReset.dispatch('change');
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(saves.length, 3);
  assert.deepEqual(saves[2], {
    expectedRevision: 'rev-1234567890ab',
    changes: { BRIDGE_UI_ENABLED: '', BRIDGE_HOST_KEY_MODE: '' },
    acknowledged: true,
  });

  const ackCheck2 = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0];
  ackCheck2.checked = true;
  await ackCheck2.dispatch('change');
  const restartBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Restart service')[0];
  assert.ok(restartBtn);
  await restartBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(restarts.length, 1);
  assert.equal(restarts[0].acknowledged, true);

  // Known backend error codes render localized messages; unknown codes fall back to raw message.
  forceSaveError = 'ENV_REVISION_CONFLICT';
  const input2 = root.queryAll(n => n.tagName === 'INPUT' && n.className === 'env-control')[0];
  input2.value = 'Opermand-Err';
  await input2.dispatch('input');
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.ok(root.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('Settings changed on disk')));

  forceSaveError = 'ENV_SAVE_FAILED';
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.ok(root.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('ENV_SAVE_FAILED')));

  // Route-leave AbortController aborts in-flight /api/environment load cleanly without rendering error alert
  await assertAbortsOnRouteLeave('bridge', renderBridgeView);
}));

test('renderBridgeView renders unit hints, bool/url/secret/custom controls, readonly tab, search filter, keyboard tabs, discard, and 404/500/restart states', veridgerCase('SSH_PORTAL-TC-UI-0148', async () => {
  const origSetTimeout = globalThis.setTimeout;
  globalThis.setTimeout = (fn, ms, ...args) => {
    const h = origSetTimeout(fn, ms, ...args);
    if (typeof ms === 'number' && ms >= 1000) h.unref?.();
    return h;
  };
  let restartMode = 'stepup';
  let reauthDone = false;
  let saveCalls = 0;

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'bv-csrf' });
    if (url === '/api/session/reauth' && method === 'POST') {
      reauthDone = true;
      return jsonResponse({ authenticated: true, csrfToken: 'bv-csrf-2' });
    }
    if (url === '/api/environment' && method === 'GET') {
      return jsonResponse({
        revision: '1234567890abcdef',
        entries: [
          { key: 'BRIDGE_UI_ENABLED', value: 'true', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_SOURCE_URL', value: 'https://src.example', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_STEP_UP_WINDOW_SECONDS', value: '45', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_ADMIN_SESSION_IDLE_SECONDS', value: '1830', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS', value: '3600', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_OAUTH_HANDOFF_TTL_SECONDS', value: '3720', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS', value: '86400', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS', value: '90000', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS', value: '-5', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_TRANSFER_MAX_BYTES', value: '1536', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_TRANSFER_BUDGET_BYTES', value: '512', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_CUSTOM_TEXT', value: 'custom', editable: true, secret: false, configured: true },
          { key: 'BRIDGE_CUSTOM_SECRET', value: '', editable: true, secret: true, configured: true },
          { key: 'BRIDGE_ADMIN_TOKEN', value: '', editable: false, secret: true, configured: true },
          { key: 'BRIDGE_VIEWER_TOKEN', value: '', editable: false, secret: true, configured: false },
          { key: 'BRIDGE_ADMIN_PORT', value: '', editable: false, secret: false, configured: true },
        ],
      });
    }
    if (url === '/api/environment' && method === 'POST') {
      saveCalls += 1;
      return jsonResponse({ message: 'Saved.' });
    }
    if (url === '/api/environment/restart' && method === 'POST') {
      if (restartMode === 'stepup' && !reauthDone) return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      if (restartMode === 'error') return jsonResponse({ code: 'RESTART_ERR', detail: 'restart refused' }, 500);
      return jsonResponse({ restartRequested: true, message: 'Restarting' });
    }
    return jsonResponse({}, 404);
  };

  try {
    const root = new FakeElement('div');
    let cleanup = null;
    await renderBridgeView(root, { registerCleanup: fn => { cleanup = fn; }, initialTab: 'nonexistent' });

    // 1. Readonly tab renders secretConfigured, secretUnset, and terminalOnly pills
    const readonlyPanel = root.queryAll(n => n.id === 'env-panel-readonly')[0];
    assert.ok(readonlyPanel, 'readonly panel must render');
    const readonlyText = readonlyPanel.queryAll(n => Boolean(n.textContent)).map(n => n.textContent).join(' ');
    assert.match(readonlyText, /BRIDGE_ADMIN_TOKEN/);
    assert.match(readonlyText, /BRIDGE_VIEWER_TOKEN/);
    assert.match(readonlyText, /BRIDGE_ADMIN_PORT/);

    // 2. Unit hints render for seconds (sec/min/hour/day) and bytes (KiB/B)
    const liveHints = root.queryAll(n => n.className === 'env-live-hint' && !n.hidden).map(n => n.textContent);
    assert.ok(liveHints.some(h => h.includes('45')), 'seconds hint');
    assert.ok(liveHints.some(h => h.includes('1.5 KiB')), 'decimal KiB bytes hint');
    assert.ok(liveHints.some(h => h.includes('512 B')), 'raw bytes hint');

    // 3. Submitting with ack checked and no edits shows noChangesToSave info alert without POST
    const ackCheckbox = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'checkbox')[0];
    assert.ok(ackCheckbox);
    ackCheckbox.checked = true;
    await ackCheckbox.dispatch('change');
    const form = root.queryAll(n => n.tagName === 'FORM')[0];
    await form.dispatch('submit');
    assert.equal(saveCalls, 0);
    assert.ok(root.queryAll(n => n.getAttribute('role') === 'status').some(s => s.textContent.includes('Modify at least one field')));

    // 4. Editing a select and secret field marks dirty, and Discard changes resets both
    const boolSelect = root.queryAll(n => n.tagName === 'SELECT' && n.className === 'env-control')[0];
    boolSelect.value = 'false';
    await boolSelect.dispatch('change');
    const secretInput = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'password')[0];
    assert.ok(secretInput);
    secretInput.value = 'new-secret-value';
    await secretInput.dispatch('input');
    const discardBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Discard changes')[0];
    assert.equal(discardBtn.hidden, false);
    await discardBtn.click();
    assert.equal(boolSelect.value, 'true');
    assert.equal(secretInput.value, '');
    assert.equal(discardBtn.hidden, true);

    // 5. Search filter: matching query hides non-matching panels; empty match shows Clear button
    const filterInput = root.queryAll(n => n.className === 'env-filter-input')[0];
    filterInput.value = 'transfer';
    await filterInput.dispatch('input');
    assert.equal(readonlyPanel.hidden, true);

    filterInput.value = 'zzzz_no_such_setting';
    await filterInput.dispatch('input');
    const clearBtn = root.queryAll(n => n.className === 'env-filter-empty')[0].queryAll(n => n.tagName === 'BUTTON')[0];
    assert.ok(clearBtn, 'clear filter button must render on empty search');
    await clearBtn.click();
    assert.equal(filterInput.value, '');

    // 6. Keyboard navigation (ArrowRight, ArrowLeft, Home, End) and tab click clearing active filter
    const tabs = root.queryAll(n => n.getAttribute('role') === 'tab');
    assert.ok(tabs.length >= 2);
    filterInput.value = 'display';
    await tabs[1].click();
    assert.equal(filterInput.value, '');
    await tabs[0].dispatch('keydown', { key: 'ArrowRight' });
    assert.equal(tabs[1].getAttribute('aria-selected'), 'true');
    await tabs[0].dispatch('keydown', { key: 'ArrowLeft' });
    const lastTab = tabs[tabs.length - 1];
    assert.equal(lastTab?.getAttribute('aria-selected'), 'true');
    await tabs[0].dispatch('keydown', { key: 'Home' });
    assert.equal(tabs[0].getAttribute('aria-selected'), 'true');
    await tabs[0].dispatch('keydown', { key: 'End' });
    assert.equal(lastTab?.getAttribute('aria-selected'), 'true');

    // 7. Restart with step-up retry -> restartRequested=true starts poller; cleanup stops it; error path shows alert
    const restartBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Restart service')[0];
    assert.equal(restartBtn.disabled, false);
    await restartBtn.click();
    await new Promise(r => origSetTimeout(r, 20));
    const stepUpPw = root.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'password' && n.className !== 'env-control')[0];
    const verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
    assert.ok(stepUpPw && verifyBtn);
    stepUpPw.value = 'owner-secret';
    await verifyBtn.click();
    await new Promise(r => origSetTimeout(r, 25));
    cleanup?.();

    restartMode = 'error';
    await restartBtn.click();
    await new Promise(r => origSetTimeout(r, 20));
    assert.ok(root.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('restart refused')));

    // 8. 404 and 500 on initial GET /api/environment
    globalThis.fetch = async () => jsonResponse({ code: 'NOT_FOUND' }, 404);
    const root404 = new FakeElement('div');
    await renderBridgeView(root404, {});
    assert.ok(root404.queryAll(n => n.getAttribute('role') === 'status').length >= 1);

    globalThis.fetch = async () => jsonResponse({ code: 'ERR', detail: 'env backend down' }, 500);
    const root500 = new FakeElement('div');
    await renderBridgeView(root500, {});
    assert.ok(root500.queryAll(n => n.getAttribute('role') === 'alert').some(a => a.textContent.includes('env backend down')));
    assert.equal(root500.queryAll(n => n.className.includes('loading-state')).length, 0, 'loading spinner must be cleared on initial 500');
    const retryBtn500 = root500.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh')[0];
    assert.ok(retryBtn500, 'retry button must be rendered on initial 500');
    globalThis.fetch = async () => jsonResponse({ revision: 'rev-retry', entries: [] });
    await retryBtn500.click();
    await new Promise(r => origSetTimeout(r, 20));
    assert.equal(root500.queryAll(n => n.className.includes('env-editor-card')).length, 1, 'retry button must reload editor');

    // 9. Object.prototype key names in entries do not crash ENV_FIELD_META lookup
    globalThis.fetch = async () => jsonResponse({
      revision: 'rev-proto',
      entries: [
        { key: 'constructor', value: 'v1', editable: true, secret: false, configured: true },
        { key: 'toString', value: 'v2', editable: true, secret: false, configured: true },
      ],
    });
    const rootProto = new FakeElement('div');
    await assert.doesNotReject(() => renderBridgeView(rootProto, {}));
    assert.equal(rootProto.queryAll(n => n.tagName === 'CODE' && n.textContent === 'constructor').length, 1);
  } finally {
    globalThis.setTimeout = origSetTimeout;
  }
}));

test('bridge view shows single alert on initial 500, clears alerts on Retry(200), and preserves save-success banner', veridgerCase('SSH_PORTAL-TC-UI-0268', async () => {
  const prevFetch = globalThis.fetch;
  try {
    globalThis.fetch = async () => jsonResponse({ code: 'ENV_STORE_DOWN', detail: 'simulated 500' }, 500);
    const root = new FakeElement('div');
    await renderBridgeView(root, { session: { mode: 'token', authenticated: true } });
    const initialAlerts = root.queryAll(n => n.getAttribute('role') === 'alert');
    assert.equal(initialAlerts.length, 1, 'initial 500 must render exactly one alert');
    assert.ok(initialAlerts[0].textContent.includes('simulated 500'));
    assert.equal(root.queryAll(n => n.className.includes('loading-state')).length, 0, 'loading spinner must clear on 500');

    const retryBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Refresh')[0];
    assert.ok(retryBtn);
    globalThis.fetch = async () => jsonResponse({
      revision: 'rev-recovered',
      entries: [{ key: 'BRIDGE_DISPLAY_NAME', value: 'Portal', editable: true, secret: false, configured: true }],
    });
    await retryBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(root.queryAll(n => n.getAttribute('role') === 'alert').length, 0, 'Retry(200) must clear prior load error alert');
    assert.equal(root.queryAll(n => n.className.includes('env-editor-card')).length, 1);

    // Save success followed by reload retains success alert in feedbackSlot
    const input = root.queryAll(n => n.className === 'env-control')[0];
    const ack = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'checkbox')[0];
    const form = root.queryAll(n => n.tagName === 'FORM')[0];
    assert.ok(form, 'expected environment settings form');
    input.value = 'Portal Updated';
    await input.dispatch('input');
    ack.checked = true;
    await ack.dispatch('change');
    globalThis.fetch = async (url, opts = {}) => {
      if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'csrf-b' });
      if (url === '/api/environment' && opts.method === 'POST') {
        return jsonResponse({ saved: true, message: 'Saved OK' });
      }
      if (url === '/api/environment') {
        return jsonResponse({
          revision: 'rev-after-save',
          entries: [{ key: 'BRIDGE_DISPLAY_NAME', value: 'Portal Updated', editable: true, secret: false, configured: true }],
        });
      }
      return jsonResponse({}, 404);
    };
    await form.dispatch('submit');
    await new Promise(r => setTimeout(r, 20));
    assert.ok(root.queryAll(n => n.className.includes('alert success') && n.textContent.includes('Saved OK')).length === 1);
    assert.equal(root.queryAll(n => n.getAttribute('role') === 'alert').length, 0);
  } finally {
    globalThis.fetch = prevFetch;
  }
}));
