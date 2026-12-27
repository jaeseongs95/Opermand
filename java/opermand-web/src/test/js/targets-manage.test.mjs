import assert from 'node:assert/strict';
import test from 'node:test';
import { FakeElement as BaseFakeElement } from './helpers/fake-dom.mjs';
import { assertAbortsOnRouteLeave } from './helpers/test-fixtures.mjs';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UI');


class FakeElement extends BaseFakeElement {
  append(...nodes) {
    super.append(...nodes);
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

test('validateTargetFormInput enforces id length, SHA256 pin, port range, and Windows constraints', veridgerCase('SSH_PORTAL-TC-UI-0225', () => {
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
}));

test('payload builders format attach, update (keep/replace/clear), and toggle payloads cleanly', veridgerCase('SSH_PORTAL-TC-UI-0226', () => {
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
}));

test('renderManagedTargetsPanel lists servers, runs connection test, toggles enabled, and detaches safely', veridgerCase('SSH_PORTAL-TC-UI-0227', async () => {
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
}));

test('target edit form omits duplicate capacity inputs, preserves existing capacity overrides, hides direct-only fields in existing mode, and links to Capacity tab', veridgerCase('SSH_PORTAL-TC-UI-0228', async () => {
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
}));

test('target refresh button locks while fetching, preserves open edit form state, and ignores stale responses', veridgerCase('SSH_PORTAL-TC-UI-0229', async () => {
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
}));

test('renderManagedTargetsPanel propagates route AbortSignal and aborts in-flight inventory fetch on route leave', veridgerCase('SSH_PORTAL-TC-UI-0230', async () => {
  await assertAbortsOnRouteLeave('targets-manage', renderManagedTargetsPanel);
}));

test('validateTargetFormInput and buildAttachPayload cover remaining host, port, user, capacity, and existing-profile branches', veridgerCase('SSH_PORTAL-TC-UI-0231', () => {
  assert.equal(validateTargetFormInput({ targetId: 'a1', profileMode: 'direct', host: '', port: 22, user: 'ops', trustedHostKey: VALID_PIN }).key, 'targetErrHost');
  assert.equal(validateTargetFormInput({ targetId: 'a1', profileMode: 'direct', host: '10.0.0.1', port: 0, user: 'ops', trustedHostKey: VALID_PIN }).key, 'targetErrPort');
  assert.equal(validateTargetFormInput({ targetId: 'a1', profileMode: 'direct', host: '10.0.0.1', port: 22, user: '', trustedHostKey: VALID_PIN }).key, 'targetErrUser');
  assert.equal(validateTargetFormInput({ targetId: 'a1', profileMode: 'direct', host: '10.0.0.1', port: 22, user: 'ops', trustedHostKey: VALID_PIN, queueCapacity: '0' }).key, 'targetErrCapacityRange');
  assert.equal(validateTargetFormInput({ targetId: 'a1', profileMode: 'direct', host: '10.0.0.1', port: 22, user: 'ops', trustedHostKey: VALID_PIN, maxConcurrency: '1001' }).key, 'targetErrCapacityRange');

  const existingAttach = buildAttachPayload({
    targetId: 'win-existing',
    os: 'windows',
    profileMode: 'existing',
    readProfile: 'win_ro',
    writeProfile: 'win_rw',
    windowsWorkdir: 'C:\\Work',
    windowsPython: 'C:\\Python\\python.exe',
  }, 2);
  assert.equal(existingAttach.readProfile, 'win_ro');
  assert.equal(existingAttach.writeProfile, 'win_rw');
  assert.equal(existingAttach.windowsWorkdir, 'C:\\Work');
  assert.equal(existingAttach.allowedRoot, null);
}));

test('renderManagedTargetsPanel covers add/cancel form, validation errors, step-up reauth, unreachable test, detach cancel/edit-close, and fallback', veridgerCase('SSH_PORTAL-TC-UI-0232', async () => {
  let version = 1;
  let attachStepUpDone = false;
  let testMode = 'unreachable';
  let toggleMode = 'reauth';
  let detachMode = 'error';
  const target = {
    id: 'delta',
    displayName: 'Delta',
    origin: 'bootstrap',
    profileMode: 'direct',
    enabled: false,
    os: 'linux',
    readProfile: 'delta_ro',
    writeProfile: 'delta_rw',
    credentialRevision: 'v1',
    host: '10.0.0.20',
    port: 22,
    user: 'ops',
    trustedHostKey: VALID_PIN,
    via: 'bastion',
    auth: 'key',
    hasStoredKey: true,
    hasStoredPassword: true,
    hasStoredPassphrase: true,
    updatedAt: '2026-12-06T00:00:00Z',
  };
  let targets = [target];
  const profiles = [
    { alias: 'bastion', user: 'jump', host: '10.0.0.1', port: 22, ownerTargetId: 'jumpbox' },
    { alias: 'delta_ro', user: 'ops', host: '10.0.0.20', port: 22, ownerTargetId: 'delta' },
  ];

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    if (url === '/api/session') return jsonResponse({ mode: 'token', authenticated: true, csrfToken: 'tm-csrf' });
    if (url === '/api/session/reauth' && method === 'POST') {
      attachStepUpDone = true;
      toggleMode = 'error';
      return jsonResponse({ authenticated: true, csrfToken: 'tm-csrf-2' });
    }
    if (method === 'GET' && url === '/api/targets/manage') {
      return jsonResponse({ version, updatedAt: '2026-12-06T00:00:00Z', targets, profiles });
    }
    if (method === 'POST' && url === '/api/targets/manage') {
      if (!attachStepUpDone) return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      version += 1;
      const body = JSON.parse(opts.body);
      targets = [...targets, { ...target, id: body.targetId, displayName: body.displayName || body.targetId, origin: 'managed', enabled: true }];
      return jsonResponse({ version, target: targets.at(-1) });
    }
    if (method === 'POST' && url === '/api/targets/manage/delta/test') {
      if (testMode === 'unreachable') return jsonResponse({ id: 'delta', reachable: false, statusCode: 'TIMEOUT', summary: 'timed out' });
      if (testMode === 'reauth') return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      return jsonResponse({ detail: 'probe crashed' }, 500);
    }
    if (method === 'PUT' && url === '/api/targets/manage/delta') {
      if (toggleMode === 'reauth') return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      return jsonResponse({ detail: 'toggle failed' }, 409);
    }
    if (method === 'DELETE' && url.startsWith('/api/targets/manage/delta?')) {
      if (detachMode === 'error') return jsonResponse({ detail: 'in use' }, 409);
      if (detachMode === 'reauth') return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED' }, 403);
      version += 1;
      targets = targets.filter(x => x.id !== 'delta');
      return jsonResponse({ version, id: 'delta' });
    }
    return jsonResponse({}, 404);
  };

  const container = new FakeElement('div');
  await renderManagedTargetsPanel(container, { session: { mode: 'token' } });

  // Open add form, test cancel, re-open, submit invalid -> validation alert, then valid -> step-up -> succeeds
  await container.queryAll(n => n.id === 'target-add-btn')[0].click();
  assert.equal(container.queryAll(n => n.id === 'target-manage-form').length, 1);
  // Via select includes bastion profile
  const viaSelect = container.queryAll(n => n.id === 'tm-via')[0];
  assert.ok(viaSelect.children.some(o => o.value === 'bastion'));

  const initialForm = container.queryAll(n => n.id === 'target-manage-form')[0];
  const cancelBtn = initialForm.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Cancel')[0];
  await cancelBtn.click();
  assert.equal(container.queryAll(n => n.id === 'target-manage-form').length, 0);

  await container.queryAll(n => n.id === 'target-add-btn')[0].click();
  const form = container.queryAll(n => n.id === 'target-manage-form')[0];
  // Invalid submit (empty id)
  await form.dispatch('submit');
  assert.ok(form.queryAll(n => n.getAttribute('role') === 'alert').length >= 1);

  // Fill valid new target + private key -> triggers OWNER_REAUTH_REQUIRED -> verify retries POST
  container.queryAll(n => n.id === 'tm-id')[0].value = 'new-node';
  container.queryAll(n => n.id === 'tm-host')[0].value = '10.0.0.55';
  container.queryAll(n => n.id === 'tm-user')[0].value = 'ops';
  container.queryAll(n => n.id === 'tm-pin')[0].value = VALID_PIN;
  container.queryAll(n => n.id === 'tm-private-key')[0].value = '-----BEGIN OPENSSH PRIVATE KEY-----';
  await form.dispatch('submit');
  await new Promise(r => setTimeout(r, 20));

  const pwInput = container.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'password')[0];
  const verifyBtn = container.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry')[0];
  assert.ok(pwInput && verifyBtn);
  pwInput.value = 'secret-token';
  await verifyBtn.click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(container.queryAll(n => n.id === 'target-manage-form').length, 0);
  assert.equal(targets.length, 2);

  // Test connection unreachable, reauth, and generic error
  const testBtn = () => container.queryAll(n => n.getAttribute('data-target-action') === 'test' && n.getAttribute('data-target-id') === 'delta')[0];
  await testBtn().click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(container.queryAll(n => n.textContent.includes('TIMEOUT')).length > 0);

  testMode = 'reauth';
  await testBtn().click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(container.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Verify & Retry').length >= 1);

  testMode = 'error';
  await testBtn().click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(container.queryAll(n => n.textContent.includes('probe crashed')).length > 0);

  // Toggle reauth + error
  const toggleBtn = () => container.queryAll(n => n.getAttribute('data-target-action') === 'toggle' && n.getAttribute('data-target-id') === 'delta')[0];
  await toggleBtn().click();
  await new Promise(r => setTimeout(r, 15));
  toggleMode = 'error';
  await toggleBtn().click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(container.queryAll(n => n.textContent.includes('toggle failed')).length > 0);

  // Detach confirm toggle, cancel detach, error, reauth, and successful detach closing active edit form
  const detachBtn = () => container.queryAll(n => n.getAttribute('data-target-action') === 'detach' && n.getAttribute('data-target-id') === 'delta')[0];
  const confirmRow = () => container.queryAll(n => n.className.includes('target-detach-confirm'))[0];
  await detachBtn().click();
  assert.equal(confirmRow().hidden, false);
  const cancelDetach = confirmRow().queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Cancel')[0];
  await cancelDetach.click();
  assert.equal(confirmRow().hidden, true);

  await detachBtn().click();
  const confirmDetachBtn = () => container.queryAll(n => n.getAttribute('data-target-action') === 'confirm-detach' && n.getAttribute('data-target-id') === 'delta')[0];
  await confirmDetachBtn().click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(container.queryAll(n => n.textContent.includes('in use')).length > 0);

  detachMode = 'reauth';
  await confirmDetachBtn().click();
  await new Promise(r => setTimeout(r, 15));

  // Open edit form for delta, then detach delta -> form closes cleanly
  await container.queryAll(n => n.getAttribute('data-target-action') === 'edit' && n.getAttribute('data-target-id') === 'delta')[0].click();
  assert.equal(container.queryAll(n => n.id === 'target-manage-form').length, 1);
  detachMode = 'ok';
  await confirmDetachBtn().click();
  await new Promise(r => setTimeout(r, 20));
  assert.equal(container.queryAll(n => n.id === 'target-manage-form').length, 0);

  // 404 fallback & 500 error in loadInventory
  globalThis.fetch = async () => jsonResponse({ detail: 'disabled' }, 404);
  const fbContainer = new FakeElement('div');
  await renderManagedTargetsPanel(fbContainer, {
    loadFallbackTargets: () => { const el = new FakeElement('p'); el.textContent = 'fallback-ok'; return el; },
  });
  assert.equal(fbContainer.children[0].textContent, 'fallback-ok');

  globalThis.fetch = async () => jsonResponse({ detail: 'inventory down' }, 500);
  const errContainer = new FakeElement('div');
  await renderManagedTargetsPanel(errContainer, {});
  assert.ok(errContainer.queryAll(n => n.textContent.includes('inventory down')).length > 0);
}));

test('renderManagedTargetsPanel retains loading-state while inventory request is pending and clears it on success and error', veridgerCase('SSH_PORTAL-TC-UI-0269', async () => {
  const prevFetch = globalThis.fetch;
  try {
    let resolveOk;
    globalThis.fetch = () => new Promise(resolve => { resolveOk = resolve; });
    const okContainer = new FakeElement('div');
    const pendingOk = renderManagedTargetsPanel(okContainer, {});
    assert.equal(okContainer.queryAll(n => n.className.includes('loading-state')).length, 1, 'loading-state must stay visible while GET /api/targets/manage is in flight');
    resolveOk(jsonResponse({ version: 1, updatedAt: '2026-12-27T00:00:00Z', targets: [], profiles: [] }));
    await pendingOk;
    assert.equal(okContainer.queryAll(n => n.className.includes('loading-state')).length, 0, 'loading-state must clear after success');

    let resolveErr;
    globalThis.fetch = () => new Promise(resolve => { resolveErr = resolve; });
    const errContainer = new FakeElement('div');
    const pendingErr = renderManagedTargetsPanel(errContainer, {});
    assert.equal(errContainer.queryAll(n => n.className.includes('loading-state')).length, 1, 'loading-state must stay visible while error request is in flight');
    resolveErr(jsonResponse({ detail: 'load boom' }, 500));
    await pendingErr;
    assert.equal(errContainer.queryAll(n => n.className.includes('loading-state')).length, 0, 'loading-state must clear after error');
    assert.ok(errContainer.queryAll(n => n.getAttribute('role') === 'alert' && n.textContent.includes('load boom')).length === 1);
  } finally {
    globalThis.fetch = prevFetch;
  }
}));
