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
    this.textContent = '';
    this.className = '';
    this.hidden = false;
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'value') this.value = String(v);
    if (k === 'id') this.id = String(v);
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
    if (this.tagName === 'SELECT') {
      const selectedOpt = this.children.find(c => c?.tagName === 'OPTION' && c.getAttribute('selected') !== null);
      if (selectedOpt) {
        this.value = selectedOpt.value;
      } else if (!this.value) {
        const firstOpt = this.children.find(c => c?.tagName === 'OPTION');
        if (firstOpt) this.value = firstOpt.value;
      }
    }
  }
  replaceChildren(...nodes) { this.children = [...nodes]; }
  get lastElementChild() { return this.children.at(-1) ?? null; }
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

globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: () => null,
  addEventListener: () => {},
  removeEventListener: () => {},
};

const {
  validateTargetFormInput,
  buildAttachPayload,
  buildUpdatePayload,
  buildTogglePayload,
  renderManagedTargetsPanel,
} = await import('../../main/resources/static/assets/targets-manage.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

const VALID_PIN = 'SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU';

test('validateTargetFormInput enforces id length, SHA256 pin, port range, and Windows constraints', () => {
  assert.equal(validateTargetFormInput({
    targetId: 'a'.repeat(30),
    profileMode: 'direct',
    os: 'linux',
    host: '10.0.0.1',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
  }).ok, false);

  assert.equal(validateTargetFormInput({
    targetId: 'app_01',
    profileMode: 'direct',
    os: 'linux',
    host: '10.0.0.1',
    port: 22,
    user: 'ops',
    trustedHostKey: 'bad-pin',
  }).key, 'targetErrHostKeyPin');

  assert.equal(validateTargetFormInput({
    targetId: 'win01',
    profileMode: 'direct',
    os: 'windows',
    host: '10.0.0.2',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
    workdir: '/tmp',
  }).key, 'targetErrWindowsWorkdir');

  assert.equal(validateTargetFormInput({
    targetId: 'win01',
    profileMode: 'direct',
    os: 'windows',
    host: '10.0.0.2',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
    tty: true,
  }).key, 'targetErrWindowsTty');

  assert.equal(validateTargetFormInput({
    targetId: 'app01',
    profileMode: 'existing',
    os: 'linux',
    readProfile: 'same',
    writeProfile: 'same',
  }).key, 'targetErrProfilesDistinct');

  assert.equal(validateTargetFormInput({
    targetId: 'app01',
    profileMode: 'direct',
    os: 'linux',
    host: '10.0.0.5',
    port: 2222,
    user: 'deploy',
    trustedHostKey: VALID_PIN,
    queueCapacity: '50',
    maxConcurrency: '8',
  }).ok, true);
});

test('payload builders format attach, update (keep/replace/clear), and toggle payloads cleanly', () => {
  const attach = buildAttachPayload({
    targetId: 'edge-1',
    displayName: 'Edge One',
    os: 'linux',
    enabled: true,
    profileMode: 'direct',
    host: '10.0.0.9',
    port: '2200',
    user: 'ops',
    trustedHostKey: VALID_PIN,
    auth: 'password',
    password: 'pw-secret',
    queueCapacity: '20',
  }, 3);
  assert.equal(attach.expectedVersion, 3);
  assert.equal(attach.targetId, 'edge-1');
  assert.equal(attach.port, 2200);
  assert.equal(attach.password, 'pw-secret');
  assert.equal(attach.queueCapacity, 20);
  assert.equal(attach.maxConcurrency, null);

  const update = buildUpdatePayload({
    displayName: 'Edge One Updated',
    os: 'linux',
    enabled: false,
    profileMode: 'direct',
    host: '10.0.0.9',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
    auth: 'key',
    privateKeyAction: 'clear',
    passwordAction: 'keep',
    passphraseAction: 'replace',
    passphrase: 'new-phrase',
  }, 4);
  assert.equal(update.privateKeyAction, 'clear');
  assert.equal(update.privateKey, null);
  assert.equal(update.passwordAction, 'keep');
  assert.equal(update.passphraseAction, 'replace');
  assert.equal(update.passphrase, 'new-phrase');

  const toggled = buildTogglePayload({
    id: 'edge-1',
    displayName: 'Edge One',
    os: 'linux',
    enabled: true,
    profileMode: 'direct',
    host: '10.0.0.9',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
    auth: 'key',
  }, 5);
  assert.equal(toggled.enabled, false);
  assert.equal(toggled.privateKeyAction, 'keep');
  assert.equal(toggled.passwordAction, 'keep');
  assert.equal(toggled.passphraseAction, 'keep');
});

test('renderManagedTargetsPanel lists servers, runs connection test, toggles enabled, and detaches safely', async () => {
  const calls = [];
  let version = 1;
  let targets = [
    {
      id: 'alpha',
      displayName: 'Alpha Node',
      origin: 'managed',
      profileMode: 'direct',
      enabled: true,
      os: 'linux',
      readProfile: 'alpha_ro',
      writeProfile: 'alpha_rw',
      credentialRevision: 'v1',
      host: '10.0.0.10',
      port: 22,
      user: 'ops',
      trustedHostKey: VALID_PIN,
      via: null,
      auth: 'key',
      keyRef: null,
      workdir: '/srv',
      cert: false,
      keychainEntry: null,
      tty: false,
      hasStoredKey: true,
      hasStoredPassword: false,
      hasStoredPassphrase: false,
      allowedRoot: '/srv',
      posixPython: null,
      windowsWorkdir: null,
      windowsPython: null,
      queueCapacity: 10,
      maxConcurrency: 2,
      updatedAt: '2026-12-03T00:00:00Z',
    },
  ];
  let refreshedCount = 0;

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    calls.push({ method, url, body: opts?.body ? JSON.parse(opts.body) : null });
    if (method === 'GET' && url === '/api/targets/manage') {
      return jsonResponse({ version, updatedAt: '2026-12-03T00:00:00Z', targets, profiles: [] });
    }
    if (method === 'POST' && url === '/api/targets/manage/alpha/test') {
      return jsonResponse({ id: 'alpha', reachable: true, statusCode: 'REACHABLE', summary: 'SSH authentication succeeded', latencyMs: 14 });
    }
    if (method === 'PUT' && url === '/api/targets/manage/alpha') {
      version++;
      targets = [{ ...targets[0], enabled: false }];
      return jsonResponse({ version, target: targets[0] });
    }
    if (method === 'DELETE' && url.startsWith('/api/targets/manage/alpha?expectedVersion=')) {
      version++;
      targets = [];
      return jsonResponse({ version, id: 'alpha' });
    }
    return jsonResponse({}, 404);
  };

  const container = new FakeElement('div');
  await renderManagedTargetsPanel(container, {
    isStale: () => false,
    session: { mode: 'token' },
    onTargetsChanged: async () => { refreshedCount++; },
  });

  const testBtn = container.queryAll(n => n.getAttribute?.('data-target-action') === 'test')[0];
  await testBtn.click();
  await new Promise(r => setTimeout(r, 10));
  assert.equal(calls.some(c => c.method === 'POST' && c.url === '/api/targets/manage/alpha/test'), true);
  assert.equal(container.queryAll(n => (n.textContent || '').includes('14 ms')).length > 0, true);

  const toggleBtn = container.queryAll(n => n.getAttribute?.('data-target-action') === 'toggle')[0];
  await toggleBtn.click();
  await new Promise(r => setTimeout(r, 10));
  assert.equal(calls.some(c => c.method === 'PUT' && c.body?.enabled === false), true);
  assert.equal(refreshedCount, 1);

  const confirmDetachBtn = container.queryAll(n => n.getAttribute?.('data-target-action') === 'confirm-detach')[0];
  await confirmDetachBtn.click();
  await new Promise(r => setTimeout(r, 10));
  assert.equal(calls.some(c => c.method === 'DELETE' && c.url.includes('expectedVersion=2')), true);
  assert.equal(refreshedCount, 2);
});

test('target edit form omits duplicate capacity inputs, preserves existing capacity overrides, hides direct-only fields in existing mode, and links to Capacity tab', async () => {
  const putPayloads = [];
  let openedCapacityTab = false;
  const target = {
    id: 'beta',
    displayName: 'Beta Node',
    origin: 'managed',
    profileMode: 'existing',
    enabled: true,
    os: 'linux',
    readProfile: 'beta_ro',
    writeProfile: 'beta_rw',
    credentialRevision: 'v1',
    host: '10.0.0.11',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
    via: null,
    auth: 'key',
    keyRef: null,
    workdir: '/srv',
    cert: false,
    keychainEntry: null,
    tty: false,
    hasStoredKey: false,
    hasStoredPassword: false,
    hasStoredPassphrase: false,
    allowedRoot: '/srv/app',
    posixPython: '/usr/bin/python3',
    windowsWorkdir: null,
    windowsPython: null,
    queueCapacity: 42,
    maxConcurrency: 7,
    updatedAt: '2026-12-06T00:00:00Z',
  };

  globalThis.fetch = async (url, opts) => {
    const method = opts?.method || 'GET';
    if (method === 'GET' && url === '/api/targets/manage') {
      return jsonResponse({
        version: 5,
        updatedAt: '2026-12-06T00:00:00Z',
        targets: [target],
        profiles: [
          { alias: 'beta_ro', user: 'ops', host: '10.0.0.11', port: 22, ownerTargetId: 'beta' },
          { alias: 'beta_rw', user: 'ops', host: '10.0.0.11', port: 22, ownerTargetId: 'beta' },
        ],
      });
    }
    if (method === 'PUT' && url === '/api/targets/manage/beta') {
      putPayloads.push(JSON.parse(opts.body));
      return jsonResponse({ version: 6, target });
    }
    return jsonResponse({}, 404);
  };

  const container = new FakeElement('div');
  await renderManagedTargetsPanel(container, {
    onOpenCapacityTab: () => { openedCapacityTab = true; },
  });

  const editBtn = container.queryAll(n => n.getAttribute?.('data-target-action') === 'edit')[0];
  await editBtn.click();

  // Duplicate capacity inputs must not exist in target form
  assert.equal(container.queryAll(n => n.id === 'tm-qcap' || n.id === 'tm-mconc').length, 0);

  // Direct-only fields (workdir & tty) must be hidden when profileMode='existing'
  const workdirLabel = container.queryAll(n => n.tagName === 'LABEL' && n.children.some(c => c?.id === 'tm-workdir'))[0];
  const ttyLabel = container.queryAll(n => n.tagName === 'LABEL' && n.children.some(c => c?.id === 'tm-tty'))[0];
  assert.equal(workdirLabel.hidden, true);
  assert.equal(ttyLabel.hidden, true);

  // Capacity tab link triggers callback
  const capLinkBtn = container.queryAll(n => n.tagName === 'BUTTON' && n.className.includes('link-btn'))[0];
  assert.ok(capLinkBtn);
  await capLinkBtn.click();
  assert.equal(openedCapacityTab, true);

  // Submitting target edit preserves existing queueCapacity/maxConcurrency overrides without wiping them
  const form = container.queryAll(n => n.id === 'target-manage-form')[0];
  await form.dispatch('submit');
  await new Promise(r => setTimeout(r, 15));
  assert.equal(putPayloads.length, 1);
  assert.equal(putPayloads[0].queueCapacity, 42);
  assert.equal(putPayloads[0].maxConcurrency, 7);
});

test('target refresh button locks while fetching, preserves open edit form state, and ignores stale responses', async () => {
  let resolveSlow;
  let fetchCount = 0;
  const target = {
    id: 'gamma', displayName: 'Gamma', origin: 'managed', profileMode: 'direct', enabled: true, os: 'linux',
    readProfile: 'gamma_ro', writeProfile: 'gamma_rw', credentialRevision: 'v1', host: '10.0.0.12', port: 22, user: 'ops',
    trustedHostKey: VALID_PIN, auth: 'key', hasStoredKey: true, updatedAt: '2026-12-06T00:00:00Z',
  };
  globalThis.fetch = async url => {
    if (url !== '/api/targets/manage') return jsonResponse({}, 404);
    fetchCount += 1;
    if (fetchCount === 2) {
      return new Promise(resolve => { resolveSlow = resolve; });
    }
    return jsonResponse({ version: fetchCount, updatedAt: '2026-12-06T00:00:00Z', targets: [target], profiles: [] });
  };
  const container = new FakeElement('div');
  await renderManagedTargetsPanel(container, { isStale: () => false });

  await container.queryAll(n => n.getAttribute?.('data-target-action') === 'edit')[0].click();
  const displayInput = container.queryAll(n => n.id === 'tm-display')[0];
  displayInput.value = 'Unsaved Custom Name';

  const refreshBtn = container.queryAll(n => n.id === 'target-refresh-btn')[0];
  const pSlow = refreshBtn.click();
  await new Promise(r => setTimeout(r, 5));
  assert.equal(refreshBtn.disabled, true, '#target-refresh-btn must lock during fetch');

  // Newer direct load succeeds and must preserve the user's open edit form value
  resolveSlow(jsonResponse({ version: 99, updatedAt: '2026-12-06T00:00:00Z', targets: [target], profiles: [] }));
  await pSlow;
  await new Promise(r => setTimeout(r, 10));
  assert.equal(refreshBtn.disabled, false);
  assert.equal(container.queryAll(n => n.id === 'tm-display')[0].value, 'Unsaved Custom Name');
});

test('renderManagedTargetsPanel propagates route AbortSignal and aborts in-flight inventory fetch on route leave', async () => {
  let capturedSignal = null;
  const routeController = new AbortController();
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
  const container = new FakeElement('div');
  const pending = renderManagedTargetsPanel(container, {
    isStale: () => routeController.signal.aborted,
    signal: routeController.signal,
  });
  await new Promise(r => setTimeout(r, 5));
  assert.ok(capturedSignal && !capturedSignal.aborted);
  routeController.abort();
  await pending;
  assert.equal(capturedSignal.aborted, true);
  assert.equal(container.queryAll(n => n.getAttribute('role') === 'alert').length, 0);
});
