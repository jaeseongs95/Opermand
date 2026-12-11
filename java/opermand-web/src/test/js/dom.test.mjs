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
    this.textContent = '';
  }

  setAttribute(k, v) { this.attributes.set(k, String(v)); }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) { this.attributes.delete(k); }
  addEventListener(type, fn) { this.listeners.set(type, fn); }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  focus() {}
  async dispatch(type, ev = {}) {
    const fn = this.listeners.get(type);
    if (fn) await fn({ preventDefault: () => {}, ...ev });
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

const { mountStepUpPrompt, createReadinessPoller, runLocked } = await import('../../main/resources/static/assets/dom.js');
const { apiRequest } = await import('../../main/resources/static/assets/api.js');

test('runLocked unlocks button by default and preserves disabled state when syncDisabled is provided', async () => {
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
});

test('mountStepUpPrompt separates reauth failures from retryFn business errors', async () => {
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
});

test('createReadinessPoller invokes verifyReady and emits failed state cleanly, and apiRequest forwards AbortSignal', async () => {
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
    verifyReady: async () => ({ state: 'failed', message: 'Rollback detected' }),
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
});
