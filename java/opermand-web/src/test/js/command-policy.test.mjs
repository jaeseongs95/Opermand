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
    this.checked = false;
    this.open = false;
    this.textContent = '';
    this.className = '';
    this.type = '';
    this.scrollCalls = [];
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'type') this.type = String(v);
    if (k === 'value') this.value = String(v);
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  removeAttribute(k) { this.attributes.delete(k); }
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
  remove() { this.isConnected = false; }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  focus() {}
  scrollIntoView(opts) { this.scrollCalls.push(opts ?? {}); }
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
const toastRegion = new FakeElement('div');
globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: id => (id === 'toast-region' ? toastRegion : null),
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

test('renderCommandPolicyPanel handles OWNER_REAUTH_REQUIRED with step-up auto-retry and shows error toast on failure', async () => {
  toastRegion.replaceChildren();
  let stepUpDone = false;
  let forceError = false;
  const posted = [];
  const jsonRes = (obj, status = 200) => ({
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  });

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (method === 'POST') posted.push(url);
    if (url === '/api/session') return jsonRes({ mode: 'token', authenticated: true, csrfToken: 'pol-csrf' });
    if (url === '/api/command-policy/review' && method === 'POST') {
      return jsonRes({ reviewToken: 'rev-tok-1', policy: { targets: [] }, addedTargets: [], removedTargets: [], changedTargets: [] });
    }
    if (url === '/api/command-policy' && method === 'POST') {
      if (forceError) return jsonRes({ code: 'INVALID_POLICY', detail: 'bad rule' }, 400);
      if (!stepUpDone) return jsonRes({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      return jsonRes({ revision: 2, policy: { targets: [] } });
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      stepUpDone = true;
      return jsonRes({ authenticated: true, csrfToken: 'pol-csrf-2' });
    }
    return jsonRes({}, 404);
  };

  const root = new FakeElement('div');
  renderCommandPolicyPanel(root, {
    targets: [{ id: 'alpha', platform: 'linux' }],
    policySnapshot: { revision: 1, policy: { targets: [] } },
    session: { mode: 'token', authenticated: true },
  });

  // Step 1: Preview impact & acknowledge
  const reviewBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === '1. Preview impact')[0];
  assert.ok(reviewBtn);
  await reviewBtn.click();
  await new Promise(r => setTimeout(r, 15));
  const ackCheck = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'checkbox').at(-1);
  ackCheck.checked = true;
  await ackCheck.dispatch('change');

  // Step 2: Submit form -> 403 OWNER_REAUTH_REQUIRED -> Step-Up -> auto-retry succeeds
  const form = root.queryAll(n => n.tagName === 'FORM')[0];
  await form.dispatch('submit');
  await new Promise(r => setTimeout(r, 20));

  const pwInput = root.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  const verifyBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn, 'Expected Step-Up prompt on POST /api/command-policy');
  pwInput.value = 'admin-secret';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 20));

  assert.deepEqual(posted, ['/api/command-policy/review', '/api/command-policy', '/api/session/reauth', '/api/command-policy']);

  // Error path emits error toast and scrolls feedback into view
  toastRegion.replaceChildren();
  forceError = true;
  await reviewBtn.click();
  await new Promise(r => setTimeout(r, 15));
  ackCheck.checked = true;
  await ackCheck.dispatch('change');
  await form.dispatch('submit');
  await new Promise(r => setTimeout(r, 20));
  assert.ok(toastRegion.children.some(n => n.className.includes('error')));

  // Invalid JSON structures (including non-array or non-string commands/deniedCommands) are rejected
  // cleanly before mutating draftDoc, preserving existing target rules and subsequent form clicks.
  const root2 = new FakeElement('div');
  renderCommandPolicyPanel(root2, {
    targets: [{ id: 'alpha', platform: 'linux' }, { id: 'beta', platform: 'linux' }],
    policySnapshot: {
      revision: 1,
      policy: {
        targets: [{ targetId: 'alpha', os: 'linux', commands: ['ls', 'uptime'], deniedCommands: ['rm'] }],
      },
    },
    session: { mode: 'token', authenticated: true },
  });
  const jsonArea2 = root2.queryAll(n => n.tagName === 'TEXTAREA').find(t => (t.value || '').includes('"targetId"'));
  assert.ok(jsonArea2, 'Expected advanced JSON textarea');
  const applyBtn = root2.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Apply JSON to editor')[0];
  assert.ok(applyBtn);

  const invalidPayloads = [
    '{"targets":"bad"}',
    '{"targets":[{"targetId":"alpha","os":"linux","commands":"bad","deniedCommands":[]}]}',
    '{"targets":[{"targetId":"alpha","os":"linux","commands":[123],"deniedCommands":[]}]}',
    '{"targets":[{"targetId":"alpha","os":"linux","commands":[],"deniedCommands":"bad"}]}',
  ];
  for (const badJson of invalidPayloads) {
    jsonArea2.value = badJson;
    await applyBtn.click();
    const alerts = root2.queryAll(n => n.getAttribute('role') === 'alert');
    assert.equal(alerts.length, 1, `Expected single validation alert for ${badJson}`);
    assert.match(alerts[0].textContent, /Invalid command policy JSON/, `Expected schema validation error, not raw TypeError for ${badJson}`);

    // Existing alpha rule must stay intact in the visual form
    const allowArea = root2.queryAll(n => n.tagName === 'TEXTAREA' && n !== jsonArea2)[0];
    assert.equal(allowArea.value, 'ls\nuptime', `Original commands must be preserved after ${badJson}`);
    assert.equal(
      root2.queryAll(n => n.tagName === 'BUTTON' && n.textContent.includes('alpha')).length,
      0,
      'Alpha rule must still exist so Add rule for alpha is not shown'
    );
  }

  // Subsequent Add rule for beta and Remove target rule clicks must work cleanly without throwing
  const addBetaBtn = root2.queryAll(n => n.tagName === 'BUTTON' && n.textContent.includes('beta'))[0];
  assert.ok(addBetaBtn, 'Expected Add rule for beta button');
  await addBetaBtn.click();
  const ruleSelectAfterAdd = root2.queryAll(n => n.tagName === 'SELECT')[0];
  assert.equal(ruleSelectAfterAdd.children.length, 2, 'Adding beta rule must succeed cleanly after rejected JSON');
  assert.ok(ruleSelectAfterAdd.children.some(o => o.textContent.includes('alpha')));
  assert.ok(ruleSelectAfterAdd.children.some(o => o.textContent.includes('beta')));

  const removeBtn = root2.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Remove target rule')[0];
  assert.ok(removeBtn);
  await removeBtn.click();
  const confirmRemoveBtn = root2.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Confirm remove rule')[0];
  assert.ok(confirmRemoveBtn);
  await confirmRemoveBtn.click();
  const ruleSelectAfterRemove = root2.queryAll(n => n.tagName === 'SELECT')[0];
  assert.equal(ruleSelectAfterRemove.children.length, 1);
  assert.ok(ruleSelectAfterRemove.children[0].textContent.includes('alpha'));
});
