import assert from 'node:assert/strict';
import test from 'node:test';
import { FakeElement } from './helpers/fake-dom.mjs';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UNIT');



const docListeners = new Map();
let toastRegion = new FakeElement('div');
/** @type {(cmd: string) => boolean} */
let execCommandImpl = cmd => Boolean(cmd);
const docBody = new FakeElement('body');

globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  body: docBody,
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: id => (id === 'toast-region' ? toastRegion : null),
  addEventListener: (type, fn) => {
    const list = docListeners.get(type) ?? [];
    list.push(fn);
    docListeners.set(type, list);
  },
  removeEventListener: (type, fn) => {
    const list = docListeners.get(type);
    if (list) docListeners.set(type, list.filter(item => item !== fn));
  },
  execCommand: cmd => execCommandImpl(cmd),
};

async function dispatchDocument(type, ev = {}) {
  const list = [...(docListeners.get(type) ?? [])];
  const event = { prevented: false, preventDefault() { this.prevented = true; }, ...ev };
  for (const fn of list) {
    await fn(event);
  }
  return event;
}

const {
  ADMIN_AUTH_MODE,
  ALERT_TONE,
  API_ERROR_CODE,
  AUTH_METHOD,
  DECISION_ACTION,
  DESKTOP_ADMIN_ACTION,
  DESKTOP_ERROR_CODE,
  DESKTOP_INPUT_ACTION,
  HOST_KEY_MODE,
  OAUTH_CONTROL_MODE,
  OAUTH_KEY_STATE,
  OPERATION_KIND,
  OPERATION_STATE,
  OUTPUT_FORMAT,
  PROFILE_MODE,
  READINESS_POLL_STATE,
  RECONCILIATION_OUTCOME,
  RELEASE_CHECK_STATUS,
  SECRET_UPDATE_ACTION,
  SOURCE_CONTRACT,
  STEP_UP_REASON,
  TARGET_OS,
  UI_LOCALE,
  UI_STATUS_STATE,
  UI_THEME,
  attachImeSafeEnter,
  clearToasts,
  createEmptyState,
  createLoadingState,
  createReadinessPoller,
  el,
  isSafeHttpOrRelativeUrl,
  makeCopyButton,
  makePageHeader,
  makeReloadButton,
  makeStatusPill,
  metricBox,
  mountInspectorPanel,
  mountLiveStepUp,
  mountStepUpPrompt,
  renderInlineActionAlert,
  renderSessionRecoveryAlert,
  runLocked,
  showErrorFeedback,
  showToast,
  statusClassForState,
} = await import('../../main/resources/static/assets/dom.js');
const { apiRequest } = await import('../../main/resources/static/assets/api.js');

test('runLocked unlocks button by default and preserves disabled state when syncDisabled is provided', veridgerCase('SSH_PORTAL-TC-UNIT-3877', async () => {
  const defaultBtn = new FakeElement('button');
  await runLocked(defaultBtn, async () => {
    assert.equal(defaultBtn.disabled, true);
    assert.equal(defaultBtn.getAttribute('aria-busy'), 'true');
  });
  assert.equal(defaultBtn.disabled, false);
  assert.equal(defaultBtn.getAttribute('aria-busy'), null);

  let invariantDisabled = true;
  const guardedBtn = new FakeElement('button');
  await runLocked(guardedBtn, async () => 'done', {
    syncDisabled: () => { guardedBtn.disabled = invariantDisabled; },
  });
  assert.equal(guardedBtn.disabled, true);

  guardedBtn.disabled = false;
  await assert.rejects(() => runLocked(guardedBtn, async () => {
    throw new Error('boom');
  }, {
    syncDisabled: () => { guardedBtn.disabled = true; },
  }));
  assert.equal(guardedBtn.disabled, true);

  const detachedBtn = new FakeElement('button');
  detachedBtn.isConnected = false;
  await runLocked(detachedBtn, async () => {});
  assert.equal(detachedBtn.disabled, true);
}));

test('mountStepUpPrompt separates reauth failures from retryFn business errors', veridgerCase('SSH_PORTAL-TC-UNIT-3878', async () => {
  const feedbackSlot = new FakeElement('div');
  let closeReason = null;
  let retryAttempted = false;
  mountStepUpPrompt(feedbackSlot, {
    authMode: 'token',
    reauth: async () => 'ok',
    retryFn: async () => {
      retryAttempted = true;
      throw new Error('CONFLICT: already settled');
    },
    onClose: r => { closeReason = r; },
  });

  const pwInput = feedbackSlot.queryAll(n => n.tagName === 'INPUT')[0];
  const verifyBtn = feedbackSlot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  pwInput.value = 'secret';
  verifyBtn.dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(closeReason, 'verified');
  assert.equal(retryAttempted, true);
  assert.equal(feedbackSlot.queryAll(n => (n.attributes.get('class') || '').includes('step-up-error')).length, 0);
  assert.equal(feedbackSlot.queryAll(n => n.textContent.includes('CONFLICT: already settled')).length > 0, true);
}));

test('createReadinessPoller invokes verifyReady and emits failed state cleanly, and apiRequest forwards AbortSignal', veridgerCase('SSH_PORTAL-TC-UNIT-3879', async () => {
  const feedbackSlot = new FakeElement('div');
  const root = new FakeElement('div');
  let errText = '';
  const poller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession: async () => ({ authenticated: true }),
    onError: msg => { errText = msg; },
    intervalMs: 5,
    maxAttempts: 3,
  });
  poller.start({
    verifyReady: async () => ({ state: READINESS_POLL_STATE.FAILED, message: 'Rollback detected' }),
  });
  await new Promise(r => setTimeout(r, 30));
  poller.stop();
  assert.equal(errText, 'Rollback detected');

  const controller = new AbortController();
  let seenSignal = null;
  globalThis.fetch = async (url, opts) => {
    seenSignal = opts.signal;
    if (opts.signal?.aborted) {
      const e = new Error('Aborted');
      e.name = 'AbortError';
      throw e;
    }
    return { ok: true, status: 200, headers: { get: () => 'application/json' }, async json() { return { ok: true }; } };
  };
  await apiRequest('/api/targets', { signal: controller.signal });
  assert.equal(seenSignal, controller.signal);
  controller.abort();
  await assert.rejects(() => apiRequest('/api/targets', { signal: controller.signal }), err => err.name === 'AbortError');
}));

test('el, attachImeSafeEnter, showToast, and clearToasts handle DOM attributes, IME composition, and toast limits', veridgerCase('SSH_PORTAL-TC-UNIT-3880', async () => {
  const node = el('button', { className: 'primary', disabled: true, hidden: false, title: 'Go', 'data-x': null }, 'Hello', null);
  assert.equal(node.className, 'primary');
  assert.equal(node.getAttribute('disabled'), '');
  assert.equal(node.getAttribute('hidden'), null);
  assert.equal(node.getAttribute('title'), 'Go');
  assert.equal(node.children.length, 1);

  attachImeSafeEnter(null, () => { throw new Error('should not run'); });
  const input = new FakeElement('input');
  let enterCount = 0;
  attachImeSafeEnter(input, () => { enterCount += 1; });

  const nonEnter = await input.dispatch('keydown', { key: 'a' });
  assert.equal(nonEnter.prevented, false);
  assert.equal(enterCount, 0);

  const composing = await input.dispatch('keydown', { key: 'Enter', isComposing: true });
  assert.equal(composing.prevented, true);
  assert.equal(enterCount, 0);

  const ime229 = await input.dispatch('keydown', { key: 'Enter', keyCode: 229 });
  assert.equal(ime229.prevented, true);
  assert.equal(enterCount, 0);

  const realEnter = await input.dispatch('keydown', { key: 'Enter' });
  assert.equal(realEnter.prevented, true);
  assert.equal(enterCount, 1);

  clearToasts();
  showToast('', 'info');
  assert.equal(toastRegion.childElementCount, 0);
  for (let i = 1; i <= 5; i++) {
    showToast(`msg-${i}`, i === 5 ? 'error' : 'info', 25);
  }
  assert.equal(toastRegion.childElementCount, 4);
  assert.equal(toastRegion.firstElementChild.textContent, 'msg-2');
  assert.equal(toastRegion.children.at(-1).getAttribute('role'), 'alert');
  await new Promise(r => setTimeout(r, 40));
  assert.equal(toastRegion.childElementCount, 0);

  showToast('sticky', 'info', 50);
  assert.equal(toastRegion.childElementCount, 1);
  clearToasts();
  assert.equal(toastRegion.childElementCount, 0);
}));

test('status helpers, metricBox, page header, loading state, and empty state format variants accurately', veridgerCase('SSH_PORTAL-TC-UNIT-3881', () => {
  assert.equal(statusClassForState('completed'), 'ok');
  assert.equal(statusClassForState('active'), 'ok');
  assert.equal(statusClassForState('pending'), 'warn');
  assert.equal(statusClassForState('running'), 'info');
  assert.equal(statusClassForState('cancelling'), 'info');
  assert.equal(statusClassForState('revoked'), 'danger');
  assert.equal(statusClassForState('custom'), '');

  const okPill = makeStatusPill('running');
  assert.equal(okPill.className, 'pill status-pill info');
  assert.equal(okPill.textContent, 'running');
  const plainPill = makeStatusPill('custom', 'Custom');
  assert.equal(plainPill.className, 'pill status-pill');
  assert.equal(plainPill.textContent, 'Custom');

  assert.equal(metricBox('Pending', 3, 'warn').className, 'metric-box is-warn');
  assert.equal(metricBox('Pending', 0, 'warn').className, 'metric-box');
  assert.equal(metricBox('Unknown', null).queryAll(n => n.tagName === 'STRONG')[0].textContent, '0');

  const h2Header = makePageHeader({ title: 'Sub', subtitle: 'Details', headingTag: 'h2' });
  assert.equal(h2Header.queryAll(n => n.tagName === 'H2')[0].textContent, 'Sub');
  assert.equal(h2Header.queryAll(n => n.tagName === 'P')[0].textContent, 'Details');
  const h1Header = makePageHeader({ title: 'Main' });
  assert.equal(h1Header.queryAll(n => n.tagName === 'H1')[0].textContent, 'Main');

  const loader = createLoadingState();
  assert.equal(loader.getAttribute('role'), 'status');
  const empty = createEmptyState({ title: 'Nothing', description: 'Add one', actionEl: el('button', { textContent: 'Add' }) });
  assert.equal(empty.queryAll(n => n.tagName === 'STRONG')[0].textContent, 'Nothing');
  assert.equal(empty.queryAll(n => n.tagName === 'BUTTON')[0].textContent, 'Add');
  assert.equal(createEmptyState().children.length, 0);
}));

test('makeCopyButton supports Clipboard API, textarea fallback, failure toast, and empty text guard', veridgerCase('SSH_PORTAL-TC-UNIT-3882', async () => {
  const prevNavigatorDesc = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
  const prevSetTimeout = globalThis.setTimeout;
  const scheduled = [];
  globalThis.setTimeout = (fn, ms) => {
    const id = scheduled.length + 1;
    scheduled.push({ id, fn, ms });
    return id;
  };
  try {
    clearToasts();
    let copiedTexts = [];
    Object.defineProperty(globalThis, 'navigator', {
      configurable: true,
      value: { clipboard: { writeText: async txt => { copiedTexts.push(txt); } } },
    });

    const emptyBtn = makeCopyButton(() => '', 'btn custom');
    assert.equal(emptyBtn.className, 'btn custom');
    await emptyBtn.dispatch('click');
    assert.equal(copiedTexts.length, 0);

    const btn = makeCopyButton('token-123', { label: 'Copy ID', ariaLabel: 'Copy identifier' });
    assert.equal(btn.getAttribute('aria-label'), 'Copy identifier');
    await btn.dispatch('click');
    await btn.dispatch('click');
    assert.deepEqual(copiedTexts, ['token-123', 'token-123']);
    assert.equal(btn.textContent, 'Copied!');
    const resetTask = scheduled.find(item => item.ms === 1500);
    assert.ok(resetTask);
    resetTask.fn();
    assert.equal(btn.textContent, 'Copy ID');

    // Clipboard API throws -> fallback textarea execCommand('copy') succeeds
    Object.defineProperty(globalThis, 'navigator', {
      configurable: true,
      value: { clipboard: { writeText: async () => { throw new Error('blocked'); } } },
    });
    let execCalled = false;
    execCommandImpl = cmd => { execCalled = cmd === 'copy'; return true; };
    const fallbackBtn = makeCopyButton(() => 'fallback-val');
    await fallbackBtn.dispatch('click');
    assert.equal(execCalled, true);
    assert.equal(fallbackBtn.textContent, 'Copied!');
    assert.equal(docBody.children.length, 0);

    // Fallback execCommand throws -> error toast
    execCommandImpl = () => { throw new Error('unsupported'); };
    clearToasts();
    const failBtn = makeCopyButton('fail-val');
    await failBtn.dispatch('click');
    assert.equal(toastRegion.children.at(-1).className, 'toast error');
  } finally {
    globalThis.setTimeout = prevSetTimeout;
    execCommandImpl = () => true;
    if (prevNavigatorDesc) {
      Object.defineProperty(globalThis, 'navigator', prevNavigatorDesc);
    } else {
      delete globalThis.navigator;
    }
    clearToasts();
  }
}));

test('mountInspectorPanel manages focus, Escape dismissal, close button, and disposer cleanup', veridgerCase('SSH_PORTAL-TC-UNIT-3883', async () => {
  const noop = mountInspectorPanel(null, { title: 'Ignored' });
  assert.equal(typeof noop, 'function');
  noop();

  const slot = new FakeElement('div');
  const trigger = new FakeElement('button');
  let closedCount = 0;
  mountInspectorPanel(slot, {
    title: 'Inspect Target',
    subtitle: 'prod-1',
    actions: [el('button', { textContent: 'Refresh' }), null],
    body: [el('p', { textContent: 'Details' })],
    triggerEl: trigger,
    onClose: () => { closedCount += 1; },
  });

  const heading = slot.queryAll(n => n.tagName === 'H3')[0];
  assert.equal(heading.focused, true);
  assert.equal(slot.childElementCount, 1);

  const nonEsc = await dispatchDocument('keydown', { key: 'Enter' });
  assert.equal(nonEsc.prevented, false);
  assert.equal(closedCount, 0);

  const esc = await dispatchDocument('keydown', { key: 'Escape' });
  assert.equal(esc.prevented, true);
  assert.equal(closedCount, 1);
  assert.equal(slot.childElementCount, 0);
  assert.equal(trigger.focused, true);

  // Close via button and via returned disposer (no focus restore)
  const trigger2 = new FakeElement('button');
  const dispose = mountInspectorPanel(slot, { title: 'Second', triggerEl: trigger2 });
  dispose();
  assert.equal(slot.childElementCount, 0);
  assert.equal(trigger2.focused, false);

  const trigger3 = new FakeElement('button');
  mountInspectorPanel(slot, { title: 'Third', triggerEl: trigger3 });
  const closeBtn = slot.queryAll(n => n.tagName === 'BUTTON')[0];
  await closeBtn.dispatch('click');
  await closeBtn.dispatch('click'); // duplicate click is ignored
  assert.equal(slot.childElementCount, 0);
  assert.equal(trigger3.focusCount, 1);
}));

test('makeReloadButton, renderSessionRecoveryAlert, and showErrorFeedback cover recovery paths', veridgerCase('SSH_PORTAL-TC-UNIT-3884', async () => {
  const prevLocation = globalThis.location;
  let reloadCalls = 0;
  globalThis.location = { reload: () => { reloadCalls += 1; } };
  try {
    const reloadBtn = makeReloadButton('ko');
    await reloadBtn.dispatch('click');
    assert.equal(reloadCalls, 1);

    const slot = new FakeElement('div');
    let updated = null;
    renderSessionRecoveryAlert(slot, {
      refreshed: { authenticated: true, mode: 'token' },
      onSessionUpdated: s => { updated = s; },
      lang: 'en',
    });
    assert.equal(updated.authenticated, true);
    assert.equal(slot.queryAll(n => n.tagName === 'BUTTON').length, 1);

    renderSessionRecoveryAlert(slot, {
      refreshed: { authenticated: false, mode: 'oidc' },
    });
    const oidcLink = slot.queryAll(n => n.tagName === 'A')[0];
    assert.equal(oidcLink.getAttribute('href'), '/oauth2/authorization/oidc');

    renderSessionRecoveryAlert(slot, { refreshed: null, fallbackMode: 'token' });
    const tokenLink = slot.queryAll(n => n.tagName === 'A')[0];
    assert.equal(tokenLink.getAttribute('href'), '/login');

    renderInlineActionAlert(null, 'ignored', null);
    showErrorFeedback(null, 'ignored');
    showErrorFeedback(slot, '');
    assert.ok(slot.queryAll(n => n.textContent.includes('Unexpected error')).length > 0);
  } finally {
    globalThis.location = prevLocation;
    clearToasts();
  }
}));

test('mountStepUpPrompt and mountLiveStepUp handle OIDC, cancel, reload, expiry, invalid token, and locked buttons', veridgerCase('SSH_PORTAL-TC-UNIT-3885', async () => {
  mountStepUpPrompt(null, {});
  await mountLiveStepUp(null, {});

  // OIDC mode + cancel button
  const oidcSlot = new FakeElement('div');
  let oidcCloseReason = null;
  mountStepUpPrompt(oidcSlot, { authMode: 'oidc', onClose: r => { oidcCloseReason = r; } });
  const oidcLink = oidcSlot.queryAll(n => n.tagName === 'A')[0];
  assert.equal(oidcLink.getAttribute('href'), '/oauth2/authorization/oidc?stepUp=1');
  const oidcCancel = oidcSlot.queryAll(n => n.tagName === 'BUTTON')[0];
  await oidcCancel.dispatch('click');
  assert.equal(oidcCloseReason, 'cancelled');
  assert.equal(oidcSlot.childElementCount, 0);

  // Token mode: invalid password focuses input and restores lockButtons
  const errSlot = new FakeElement('div');
  const lockedPeer = new FakeElement('button');
  mountStepUpPrompt(errSlot, {
    authMode: 'token',
    reauth: async () => { throw new Error('Wrong token'); },
    retryFn: async () => {},
    lockButtons: [lockedPeer],
    onClose: () => {},
  });
  const errInput = errSlot.queryAll(n => n.tagName === 'INPUT')[0];
  const errVerify = errSlot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  errInput.value = 'bad';
  await errVerify.dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(errInput.focused, true);
  assert.equal(lockedPeer.disabled, false);
  assert.ok(errSlot.queryAll(n => n.textContent.includes('Wrong token')).length > 0);

  // SESSION_RELOAD_REQUIRED from reauth (with and without onReloadRequired)
  const reloadSlot = new FakeElement('div');
  let reloadErrSeen = null;
  mountStepUpPrompt(reloadSlot, {
    reauth: async () => { throw Object.assign(new Error('Reload'), { code: 'SESSION_RELOAD_REQUIRED' }); },
    retryFn: async () => {},
    onReloadRequired: e => { reloadErrSeen = e; },
  });
  await reloadSlot.queryAll(n => n.tagName === 'BUTTON')[0].dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(reloadErrSeen.code, 'SESSION_RELOAD_REQUIRED');

  const reloadDefaultSlot = new FakeElement('div');
  mountStepUpPrompt(reloadDefaultSlot, {
    reauth: async () => { throw Object.assign(new Error('Reload'), { code: 'SESSION_RELOAD_REQUIRED' }); },
    retryFn: async () => {},
  });
  await reloadDefaultSlot.queryAll(n => n.tagName === 'BUTTON')[0].dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(reloadDefaultSlot.queryAll(n => n.tagName === 'BUTTON').length, 1);

  // 401 -> checkSession returns expired session (default recovery + callback)
  const expSlot = new FakeElement('div');
  let expiredPayload = null;
  mountStepUpPrompt(expSlot, {
    reauth: async () => { throw Object.assign(new Error('401'), { status: 401 }); },
    retryFn: async () => {},
    checkSession: async () => ({ authenticated: false, mode: 'token' }),
    onSessionExpired: s => { expiredPayload = s; },
  });
  await expSlot.queryAll(n => n.tagName === 'BUTTON')[0].dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(expiredPayload.authenticated, false);

  // 401 -> checkSession throws SESSION_RELOAD_REQUIRED
  const probeReloadSlot = new FakeElement('div');
  mountStepUpPrompt(probeReloadSlot, {
    reauth: async () => { throw Object.assign(new Error('401'), { code: 'UNAUTHENTICATED' }); },
    retryFn: async () => {},
    checkSession: async () => { throw Object.assign(new Error('Reload'), { code: 'SESSION_RELOAD_REQUIRED' }); },
  });
  await probeReloadSlot.queryAll(n => n.tagName === 'BUTTON')[0].dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(probeReloadSlot.queryAll(n => n.tagName === 'BUTTON').length, 1);

  // 401 with payload.authenticated === false and no onSessionExpired renders recovery link
  const inlineExpSlot = new FakeElement('div');
  mountStepUpPrompt(inlineExpSlot, {
    reauth: async () => { throw Object.assign(new Error('401'), { status: 401, payload: { authenticated: false, mode: 'token' } }); },
    retryFn: async () => {},
  });
  await inlineExpSlot.queryAll(n => n.tagName === 'BUTTON')[0].dispatch('click');
  await new Promise(r => setTimeout(r, 20));
  assert.equal(inlineExpSlot.queryAll(n => n.tagName === 'A')[0].getAttribute('href'), '/login');

  // mountLiveStepUp: probeSession SESSION_RELOAD_REQUIRED, expired session, and active token session
  const liveSlot = new FakeElement('div');
  let liveReason = null;
  await mountLiveStepUp(liveSlot, {
    probeSession: async () => { throw Object.assign(new Error('Reload'), { code: 'SESSION_RELOAD_REQUIRED' }); },
    reauth: async () => {},
    retryFn: async () => {},
    onClose: r => { liveReason = r; },
  });
  assert.equal(liveReason, 'reload');

  await mountLiveStepUp(liveSlot, {
    probeSession: async () => ({ authenticated: false, mode: 'oidc' }),
    reauth: async () => {},
    retryFn: async () => {},
    onClose: r => { liveReason = r; },
  });
  assert.equal(liveReason, 'expired');
  assert.equal(liveSlot.queryAll(n => n.tagName === 'A')[0].getAttribute('href'), '/oauth2/authorization/oidc');

  await mountLiveStepUp(liveSlot, {
    probeSession: async () => ({ authenticated: true, mode: 'token' }),
    reauth: async () => {},
    retryFn: async () => {},
  });
  assert.equal(liveSlot.queryAll(n => n.tagName === 'INPUT').length, 1);
  clearToasts();
}));

test('createReadinessPoller handles pending->online, timeout+retry, poll errors, default failure alert, and detached root', veridgerCase('SSH_PORTAL-TC-UNIT-3886', async () => {
  const waitUntil = async (predicate, timeoutMs = 2000) => {
    const deadline = Date.now() + timeoutMs;
    while (!predicate() && Date.now() < deadline) {
      await new Promise(r => setTimeout(r, 10));
    }
  };
  const feedbackSlot = new FakeElement('div');
  const root = new FakeElement('div');
  let probeCount = 0;
  let onlineCount = 0;
  let pollErrCount = 0;

  // Pending -> poll error -> online
  const poller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession: async () => {
      probeCount += 1;
      if (probeCount === 2) throw new Error('transient network error');
      return { authenticated: true };
    },
    onOnline: async () => { onlineCount += 1; },
    intervalMs: 5,
    maxAttempts: 5,
  });
  poller.start({
    verifyReady: async () => (probeCount < 3
      ? { state: READINESS_POLL_STATE.PENDING, timeoutMessage: 'Custom timeout' }
      : { state: READINESS_POLL_STATE.READY }),
    onPollError: () => { pollErrCount += 1; },
  });
  await waitUntil(() => onlineCount === 1);
  poller.stop();
  assert.equal(onlineCount, 1);
  assert.equal(pollErrCount, 1);

  // Timeout shows custom message and Retry button restarts polling
  let timeoutProbe = 0;
  const timeoutPoller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession: async () => {
      timeoutProbe += 1;
      return { authenticated: true };
    },
    onOnline: async () => { onlineCount += 1; },
    intervalMs: 5,
    maxAttempts: 1,
  });
  timeoutPoller.start({
    verifyReady: async () => ({ state: READINESS_POLL_STATE.PENDING, timeoutMessage: 'Still restarting' }),
  });
  await waitUntil(() => feedbackSlot.queryAll(n => n.textContent.includes('Still restarting')).length > 0);
  assert.ok(feedbackSlot.queryAll(n => n.textContent.includes('Still restarting')).length > 0);
  const retryBtn = feedbackSlot.queryAll(n => n.tagName === 'BUTTON')[0];
  assert.ok(retryBtn);
  await retryBtn.dispatch('click');
  await waitUntil(() => timeoutProbe >= 2);
  timeoutPoller.stop();
  assert.ok(timeoutProbe >= 2);

  // Failed without onError renders error alert; detached root stops immediately
  const failPoller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession: async () => ({ authenticated: true }),
    intervalMs: 5,
    maxAttempts: 2,
  });
  failPoller.start({ verifyReady: async () => ({ state: READINESS_POLL_STATE.FAILED }) });
  await waitUntil(() => feedbackSlot.queryAll(n => n.className.includes('alert error')).length > 0);
  failPoller.stop();
  assert.ok(feedbackSlot.queryAll(n => n.className.includes('alert error')).length > 0);

  root.isConnected = false;
  let detachedProbes = 0;
  const detachedPoller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession: async () => { detachedProbes += 1; return { authenticated: true }; },
    intervalMs: 5,
    maxAttempts: 3,
  });
  detachedPoller.start();
  await new Promise(r => setTimeout(r, 30));
  detachedPoller.stop();
  assert.equal(detachedProbes, 0);
  clearToasts();
}));

function assertFrozenProp(obj, key) {
  assert.throws(() => {
    Object.assign(obj, { [key]: 'other' });
  }, TypeError);
}

test('ADMIN_AUTH_MODE and HOST_KEY_MODE are frozen enums with exact wire values', veridgerCase('SSH_PORTAL-TC-UNIT-3887', () => {
  assert.equal(Object.isFrozen(ADMIN_AUTH_MODE), true);
  assert.deepEqual(ADMIN_AUTH_MODE, { TOKEN: 'token', OIDC: 'oidc' });
  assertFrozenProp(ADMIN_AUTH_MODE, 'TOKEN');

  assert.equal(Object.isFrozen(HOST_KEY_MODE), true);
  assert.deepEqual(HOST_KEY_MODE, { STRICT: 'strict', TOFU: 'tofu' });
  assertFrozenProp(HOST_KEY_MODE, 'STRICT');

  assert.equal(Object.isFrozen(READINESS_POLL_STATE), true);
  assert.deepEqual(READINESS_POLL_STATE, { READY: 'ready', PENDING: 'pending', FAILED: 'failed' });
  assertFrozenProp(READINESS_POLL_STATE, 'READY');
}));

test('backend-contract enums are frozen with exact wire values', veridgerCase('SSH_PORTAL-TC-UNIT-3888', () => {
  assert.equal(Object.isFrozen(API_ERROR_CODE), true);
  assert.deepEqual(API_ERROR_CODE, {
    OWNER_REAUTH_REQUIRED: 'OWNER_REAUTH_REQUIRED',
    SESSION_RELOAD_REQUIRED: 'SESSION_RELOAD_REQUIRED',
    CSRF_REJECTED: 'CSRF_REJECTED',
    UNAUTHENTICATED: 'UNAUTHENTICATED',
    OAUTH_CONSENT_CHANGED: 'OAUTH_CONSENT_CHANGED',
    OAUTH_FORCED_OFF: 'OAUTH_FORCED_OFF',
    OAUTH_URLS_LOCKED: 'OAUTH_URLS_LOCKED',
    OAUTH_INVALID_URL: 'OAUTH_INVALID_URL',
    OAUTH_KEY_RING_UNAVAILABLE: 'OAUTH_KEY_RING_UNAVAILABLE',
    OAUTH_SETTINGS_NOT_SAVED: 'OAUTH_SETTINGS_NOT_SAVED',
    RESTART_BUSY: 'RESTART_BUSY',
  });
  assertFrozenProp(API_ERROR_CODE, 'UNAUTHENTICATED');

  assert.equal(Object.isFrozen(DESKTOP_ADMIN_ACTION), true);
  assert.deepEqual(DESKTOP_ADMIN_ACTION, {
    OPEN: 'open',
    STATUS: 'status',
    OBSERVE: 'observe',
    INPUT: 'input',
    AUTHENTICATE: 'authenticate',
    CLOSE: 'close',
  });
  assertFrozenProp(DESKTOP_ADMIN_ACTION, 'OPEN');

  assert.equal(Object.isFrozen(DESKTOP_INPUT_ACTION), true);
  assert.deepEqual(DESKTOP_INPUT_ACTION, {
    KEY: 'key',
    POINTER: 'pointer',
    TEXT: 'text',
  });
  assertFrozenProp(DESKTOP_INPUT_ACTION, 'KEY');

  assert.equal(Object.isFrozen(DESKTOP_ERROR_CODE), true);
  assert.deepEqual(DESKTOP_ERROR_CODE, {
    DESKTOP_EXPIRED: 'DESKTOP_EXPIRED',
    DESKTOP_CLOSED: 'DESKTOP_CLOSED',
    DESKTOP_STALE_LEASE: 'DESKTOP_STALE_LEASE',
    DESKTOP_NOT_FOUND: 'DESKTOP_NOT_FOUND',
    DESKTOP_TRANSPORT_CLOSED: 'DESKTOP_TRANSPORT_CLOSED',
  });
  assertFrozenProp(DESKTOP_ERROR_CODE, 'DESKTOP_EXPIRED');

  assert.equal(Object.isFrozen(SOURCE_CONTRACT), true);
  assert.deepEqual(SOURCE_CONTRACT, {
    NONE: 'none',
    PYTHON_SOURCE_V1: 'python-source-v1',
  });
  assertFrozenProp(SOURCE_CONTRACT, 'NONE');

  assert.equal(Object.isFrozen(OPERATION_KIND), true);
  assert.deepEqual(OPERATION_KIND, {
    COMMAND: 'command',
    SOURCE: 'source',
    UPLOAD: 'upload',
    DOWNLOAD: 'download',
    DESKTOP: 'desktop',
  });
  assertFrozenProp(OPERATION_KIND, 'COMMAND');

  assert.equal(Object.isFrozen(OUTPUT_FORMAT), true);
  assert.deepEqual(OUTPUT_FORMAT, {
    TEXT: 'text',
    JSON: 'json',
  });
  assertFrozenProp(OUTPUT_FORMAT, 'TEXT');

  assert.equal(Object.isFrozen(TARGET_OS), true);
  assert.deepEqual(TARGET_OS, { LINUX: 'linux', WINDOWS: 'windows' });
  assertFrozenProp(TARGET_OS, 'LINUX');

  assert.equal(Object.isFrozen(PROFILE_MODE), true);
  assert.deepEqual(PROFILE_MODE, { DIRECT: 'direct', EXISTING: 'existing' });
  assertFrozenProp(PROFILE_MODE, 'DIRECT');

  assert.equal(Object.isFrozen(AUTH_METHOD), true);
  assert.deepEqual(AUTH_METHOD, {
    KEY: 'key',
    PASSWORD: 'password',
    AGENT: 'agent',
    KEYCHAIN: 'keychain',
  });
  assertFrozenProp(AUTH_METHOD, 'KEY');

  assert.equal(Object.isFrozen(SECRET_UPDATE_ACTION), true);
  assert.deepEqual(SECRET_UPDATE_ACTION, {
    KEEP: 'keep',
    REPLACE: 'replace',
    CLEAR: 'clear',
  });
  assertFrozenProp(SECRET_UPDATE_ACTION, 'KEEP');

  assert.equal(Object.isFrozen(RELEASE_CHECK_STATUS), true);
  assert.deepEqual(RELEASE_CHECK_STATUS, {
    UNAVAILABLE: 'unavailable',
    UP_TO_DATE: 'up_to_date',
    UPDATE_AVAILABLE: 'update_available',
  });
  assertFrozenProp(RELEASE_CHECK_STATUS, 'UNAVAILABLE');

  assert.equal(Object.isFrozen(OAUTH_CONTROL_MODE), true);
  assert.deepEqual(OAUTH_CONTROL_MODE, {
    ON: 'ON',
    PAUSED: 'PAUSED',
    OFF: 'OFF',
    MIXED: 'MIXED',
  });
  assertFrozenProp(OAUTH_CONTROL_MODE, 'ON');

  assert.equal(Object.isFrozen(OAUTH_KEY_STATE), true);
  assert.deepEqual(OAUTH_KEY_STATE, {
    ACTIVE: 'ACTIVE',
    VERIFY_ONLY: 'VERIFY_ONLY',
    RETIRED: 'RETIRED',
  });
  assertFrozenProp(OAUTH_KEY_STATE, 'ACTIVE');

  assert.equal(Object.isFrozen(DECISION_ACTION), true);
  assert.deepEqual(DECISION_ACTION, {
    APPROVE: 'approve',
    DENY: 'deny',
  });
  assertFrozenProp(DECISION_ACTION, 'APPROVE');

  assert.equal(Object.isFrozen(OPERATION_STATE), true);
  assert.deepEqual(OPERATION_STATE, {
    PENDING: 'pending',
    QUEUED: 'queued',
    STARTING: 'starting',
    RUNNING: 'running',
    TERMINATING: 'terminating',
    COMPLETED: 'completed',
    FAILED: 'failed',
    CANCELLED: 'cancelled',
    DENIED: 'denied',
    EXPIRED: 'expired',
    UNKNOWN: 'unknown',
  });
  assertFrozenProp(OPERATION_STATE, 'PENDING');

  assert.equal(Object.isFrozen(RECONCILIATION_OUTCOME), true);
  assert.deepEqual(RECONCILIATION_OUTCOME, {
    COMPLETED: 'completed',
    FAILED: 'failed',
    NEVER_RAN: 'never_ran',
  });
  assertFrozenProp(RECONCILIATION_OUTCOME, 'COMPLETED');

  assert.equal(Object.isFrozen(UI_STATUS_STATE), true);
  assert.deepEqual(UI_STATUS_STATE, {
    ACTIVE: 'active',
    INACTIVE: 'inactive',
    REVOKED: 'revoked',
    CANCELLING: 'cancelling',
  });
  assertFrozenProp(UI_STATUS_STATE, 'ACTIVE');

  assert.equal(Object.isFrozen(UI_LOCALE), true);
  assert.deepEqual(UI_LOCALE, {
    AUTO: 'auto',
    KO: 'ko',
    EN: 'en',
  });
  assertFrozenProp(UI_LOCALE, 'AUTO');

  assert.equal(Object.isFrozen(UI_THEME), true);
  assert.deepEqual(UI_THEME, {
    SYSTEM: 'system',
    LIGHT: 'light',
    DARK: 'dark',
  });
  assertFrozenProp(UI_THEME, 'SYSTEM');

  assert.equal(Object.isFrozen(ALERT_TONE), true);
  assert.deepEqual(ALERT_TONE, {
    ERROR: 'error',
    INFO: 'info',
    SUCCESS: 'success',
    WARN: 'warn',
  });
  assert.equal(Object.isFrozen(STEP_UP_REASON), true);
  assert.deepEqual(STEP_UP_REASON, {
    CANCELLED: 'cancelled',
    RELOAD: 'reload',
    EXPIRED: 'expired',
    VERIFIED: 'verified',
  });

  // Every OPERATION_STATE has a non-empty status class (including STARTING and TERMINATING)
  assert.equal(statusClassForState(OPERATION_STATE.STARTING), 'info');
  assert.equal(statusClassForState(OPERATION_STATE.TERMINATING), 'info');
  for (const state of Object.values(OPERATION_STATE)) {
    assert.notEqual(statusClassForState(state), '', `Missing status class for ${state}`);
  }
}));

test('createReadinessPoller ignores stale tick completions after restart and stops when stale', veridgerCase('SSH_PORTAL-TC-UNIT-3889', async () => {
  const root = new FakeElement('div');
  const feedback = new FakeElement('div');
  let resolveFirstProbe;
  let probeCalls = 0;
  let onlineCalls = 0;
  const poller = createReadinessPoller({
    root,
    feedbackSlot: feedback,
    intervalMs: 10,
    maxAttempts: 5,
    probeSession: () => {
      probeCalls += 1;
      if (probeCalls === 1) {
        return new Promise(resolve => { resolveFirstProbe = resolve; });
      }
      return new Promise(() => {});
    },
    onOnline: () => {
      onlineCalls += 1;
    },
  });

  poller.start();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(probeCalls, 1);

  // Restart poller while run1 probe is still in-flight, then resolve run1's probe
  poller.start();
  resolveFirstProbe({ authenticated: true });
  await new Promise(r => setTimeout(r, 20));
  assert.equal(onlineCalls, 0, 'Stale probe from prior poller run must not trigger onOnline');
  poller.stop();
}));

test('mountInspectorPanel cleans up prior keydown listener on remount and mountLiveStepUp logs probe warnings', veridgerCase('SSH_PORTAL-TC-UNIT-3890', async () => {
  const slot = new FakeElement('div');
  const beforeCount = (docListeners.get('keydown') ?? []).length;
  mountInspectorPanel(slot, { title: 'Panel 1', body: [] });
  const afterFirst = (docListeners.get('keydown') ?? []).length;
  assert.equal(afterFirst, beforeCount + 1);

  // Remount without calling first disposer -> listener count must remain +1, not leak to +2
  const disposeSecond = mountInspectorPanel(slot, { title: 'Panel 2', body: [] });
  assert.equal((docListeners.get('keydown') ?? []).length, beforeCount + 1);
  disposeSecond();
  assert.equal((docListeners.get('keydown') ?? []).length, beforeCount);

  // Non-SESSION_RELOAD_REQUIRED probe failure logs console.warn instead of silently swallowing
  const origWarn = console.warn;
  const warned = [];
  console.warn = (...args) => warned.push(args);
  try {
    const fb = new FakeElement('div');
    await mountLiveStepUp(fb, {
      session: { mode: ADMIN_AUTH_MODE.TOKEN },
      probeSession: async () => { throw new Error('network hiccup'); },
      reauth: async () => {},
      retryFn: async () => {},
    });
    assert.ok(warned.some(w => String(w[0]).includes('Session probe failed')));
  } finally {
    console.warn = origWarn;
  }
}));

test('mountStepUpPrompt allows verify when lockButtons includes pre-disabled siblings and restores exact disabled states', veridgerCase('SSH_PORTAL-TC-UNIT-3891', async () => {
  const slot = new FakeElement('div');
  const preDisabledBtn = new FakeElement('button');
  preDisabledBtn.disabled = true;
  const activeBtn = new FakeElement('button');
  activeBtn.disabled = false;
  let reauthCalls = 0;
  let retryCalls = 0;

  mountStepUpPrompt(slot, {
    authMode: ADMIN_AUTH_MODE.TOKEN,
    reauth: async () => {
      reauthCalls += 1;
      assert.equal(preDisabledBtn.disabled, true);
      assert.equal(activeBtn.disabled, true);
    },
    retryFn: async () => {
      retryCalls += 1;
    },
    lockButtons: [preDisabledBtn, activeBtn],
  });

  const pwInput = slot.queryAll(n => n.tagName === 'INPUT')[0];
  const verifyBtn = slot.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  pwInput.value = 'valid-token';
  await verifyBtn.dispatch('click');
  await new Promise(r => setTimeout(r, 20));

  assert.equal(reauthCalls, 1, 'verify must not deadlock when a sibling lockButton is already disabled');
  assert.equal(retryCalls, 1, 'retryFn must execute after step-up verification');
  assert.equal(preDisabledBtn.disabled, true, 'pre-disabled sibling must stay disabled after verify');
  assert.equal(activeBtn.disabled, false, 'previously active sibling must re-enable after verify');
}));

test('createReadinessPoller surfaces onOnline rejections instead of silently swallowing them', veridgerCase('SSH_PORTAL-TC-UNIT-3892', async () => {
  const origWarn = console.warn;
  const warned = [];
  console.warn = (...args) => warned.push(args);
  try {
    // Case 1: onError and onPollError both notified when onOnline throws
    const root1 = new FakeElement('div');
    const fb1 = new FakeElement('div');
    let errMsgSeen = '';
    let pollErrSeen = null;
    const poller1 = createReadinessPoller({
      root: root1,
      feedbackSlot: fb1,
      intervalMs: 5,
      maxAttempts: 3,
      probeSession: async () => ({ authenticated: true }),
      onOnline: async () => { throw new Error('onOnline boom'); },
      onError: msg => { errMsgSeen = msg; },
    });
    poller1.start({ onPollError: err => { pollErrSeen = err; } });
    await new Promise(r => setTimeout(r, 30));
    poller1.stop();
    assert.equal(errMsgSeen, 'onOnline boom');
    assert.equal(pollErrSeen?.message, 'onOnline boom');
    assert.ok(warned.some(w => String(w[0]).includes('onOnline handler failed')));

    // Case 2: without onError, renders error alert in feedbackSlot
    const root2 = new FakeElement('div');
    const fb2 = new FakeElement('div');
    const poller2 = createReadinessPoller({
      root: root2,
      feedbackSlot: fb2,
      intervalMs: 5,
      maxAttempts: 3,
      probeSession: async () => ({ authenticated: true }),
      onOnline: async () => { throw new Error('reload failed'); },
    });
    poller2.start();
    await new Promise(r => setTimeout(r, 30));
    poller2.stop();
    assert.ok(fb2.queryAll(n => n.className.includes('alert error') && n.textContent.includes('reload failed')).length > 0);
  } finally {
    console.warn = origWarn;
    clearToasts();
  }
}));

test('isSafeHttpOrRelativeUrl allows safe http/https and single-slash relative URLs while rejecting unsafe schemes', veridgerCase('SSH_PORTAL-TC-UNIT-3893', () => {
  assert.equal(isSafeHttpOrRelativeUrl('/downloads/abc/def?ticket=123'), true);
  assert.equal(isSafeHttpOrRelativeUrl('https://127.0.0.1:8443/cb?code=1'), true);
  assert.equal(isSafeHttpOrRelativeUrl('http://localhost/cb'), true);
  for (const bad of [
    '',
    '  ',
    '//evil.example/cb',
    '/\\evil.example/cb',
    'javascript:alert(1)',
    'data:text/html,<script>',
    'vbscript:msgbox(1)',
    ' https://example.com/cb',
    'https://example.com/cb\n',
    'ftp://example.com/file',
    null,
    undefined,
  ]) {
    assert.equal(isSafeHttpOrRelativeUrl(bad), false, `expected unsafe URL rejection for ${String(bad)}`);
  }
}));

test('FakeElement supports removeAttribute hidden/id reset, classList mutations, and #id selectors', veridgerCase('SSH_PORTAL-TC-UNIT-3894', () => {
  const container = new FakeElement('div');
  const form = new FakeElement('form');
  form.setAttribute('id', 'target-manage-form');
  form.className = 'card';
  form.setAttribute('hidden', '');
  assert.equal(form.hidden, true);
  form.removeAttribute('hidden');
  assert.equal(form.hidden, false);

  assert.equal(form.classList.toggle('is-dirty'), true);
  assert.equal(form.classList.contains('is-dirty'), true);
  assert.equal(form.classList.toggle('is-dirty', true), true);
  assert.equal(form.classList.toggle('is-dirty', false), false);
  form.classList.add('alpha', 'beta');
  form.classList.remove('alpha');
  assert.equal(form.classList.contains('alpha'), false);
  assert.equal(form.classList.contains('beta'), true);

  container.append(form);
  assert.equal(container.querySelector('#target-manage-form'), form);
  assert.equal(container.querySelector('form#target-manage-form.card.beta'), form);
  assert.equal(container.querySelector('#missing-form'), null);

  form.removeAttribute('id');
  assert.equal(form.id, '');
  assert.equal(container.querySelector('#target-manage-form'), null);
}));

test('clearToasts and >4 eviction cancel pending timers, and step-up password input sets autocomplete/spellcheck', veridgerCase('SSH_PORTAL-TC-UNIT-4381', () => {
  const prevSetTimeout = globalThis.setTimeout;
  const prevClearTimeout = globalThis.clearTimeout;
  let nextId = 1;
  const clearedIds = [];
  const scheduled = new Map();
  globalThis.setTimeout = (fn, ms) => {
    const id = nextId++;
    scheduled.set(id, { fn, ms });
    return id;
  };
  globalThis.clearTimeout = id => {
    clearedIds.push(id);
    scheduled.delete(id);
  };
  try {
    clearToasts();
    clearedIds.length = 0;

    // Adding 5 toasts evicts the 1st toast and cancels its timer immediately
    for (let i = 1; i <= 5; i += 1) {
      showToast(`msg-${i}`, ALERT_TONE.INFO, 5000);
    }
    assert.equal(toastRegion.childElementCount, 4);
    assert.deepEqual(clearedIds, [1]);

    // clearToasts cancels all 4 remaining timers
    clearToasts();
    assert.equal(toastRegion.childElementCount, 0);
    assert.deepEqual(clearedIds.slice(1).sort((a, b) => a - b), [2, 3, 4, 5]);
    assert.equal(scheduled.size, 0);

    // Step-up token input carries autocomplete="off" and spellcheck=false
    const slot = new FakeElement('div');
    mountStepUpPrompt(slot, { authMode: ADMIN_AUTH_MODE.TOKEN, reauth: async () => {}, retryFn: async () => {} });
    const pwInput = slot.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'password')[0];
    assert.ok(pwInput);
    assert.equal(pwInput.getAttribute('autocomplete'), 'off');
    assert.equal(pwInput.getAttribute('spellcheck'), 'false');
  } finally {
    globalThis.setTimeout = prevSetTimeout;
    globalThis.clearTimeout = prevClearTimeout;
    clearToasts();
  }
}));
