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
    this.checked = false;
    this.open = false;
    this.textContent = '';
    this.className = '';
  }

  setAttribute(k, v) { this.attributes.set(k, String(v)); }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) { this.attributes.delete(k); }
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  focus() {}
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

const storage = new Map();
globalThis.sessionStorage = {
  getItem: k => storage.get(k) ?? null,
  setItem: (k, v) => storage.set(k, String(v)),
  removeItem: k => storage.delete(k),
};
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: () => null,
  addEventListener: () => {},
  removeEventListener: () => {},
};

const { COMMAND_IMPORT_DRAFT_KEY } = await import('../../main/resources/static/assets/command-line-import.js');
const { renderCommandPolicyPanel } = await import('../../main/resources/static/assets/command-policy.js');

test('renderVisualForm processes pending import draft before building target select and add buttons', () => {
  globalThis.sessionStorage.setItem(COMMAND_IMPORT_DRAFT_KEY, JSON.stringify({
    targetId: 'alpha',
    command: 'uptime',
  }));
  const root = new FakeElement('div');
  renderCommandPolicyPanel(root, {
    targets: [{ id: 'alpha', platform: 'linux' }, { id: 'beta', platform: 'linux' }],
    policySnapshot: { revision: 1, policy: { targets: [] } },
  });

  const selects = root.queryAll(n => n.tagName === 'SELECT');
  const ruleSelect = selects[0];
  assert.ok(ruleSelect, 'Expected ruleSelect to exist');
  assert.equal(ruleSelect.disabled, false);
  assert.equal(ruleSelect.children.length, 1);
  assert.equal(ruleSelect.value, '0');

  const buttons = root.queryAll(n => n.tagName === 'BUTTON').map(b => b.textContent);
  assert.ok(!buttons.some(text => text.includes('alpha')), 'Should not offer Add rule for alpha when import created it');
  assert.ok(buttons.some(text => text.includes('beta')), 'Should still offer Add rule for beta');

  const details = root.queryAll(n => n.tagName === 'DETAILS' && n.open === true);
  assert.ok(details.length >= 1, 'Command importer details should open automatically');
});
