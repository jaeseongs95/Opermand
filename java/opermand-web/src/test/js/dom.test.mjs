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
}

globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: () => null,
  addEventListener: () => {},
  removeEventListener: () => {},
};

const { runLocked } = await import('../../main/resources/static/assets/dom.js');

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
