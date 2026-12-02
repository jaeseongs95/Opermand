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
    this.href = '';
    this.focused = false;
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'value') this.value = String(v);
  }
  getAttribute(k) { return this.attributes.get(k) ?? null; }
  get childElementCount() { return this.children.length; }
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
  focus() { this.focused = true; }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = [...nodes]; }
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

const docListeners = new Map();
globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: () => null,
  addEventListener: (type, fn) => {
    if (!docListeners.has(type)) docListeners.set(type, new Set());
    docListeners.get(type).add(fn);
  },
  removeEventListener: (type, fn) => {
    docListeners.get(type)?.delete(fn);
  },
};

const { renderHistoryView } = await import('../../main/resources/static/assets/history-view.js');

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => k.toLowerCase() === 'content-type' ? 'application/json' : null },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

test('history view renders download link for completed download op and cleans up keydown listeners', async () => {
  docListeners.clear();
  const opId = 'a'.repeat(48);
  const requests = [];
  let rejectNextInspect = null;

  globalThis.fetch = async (url, opts) => {
    requests.push({ url, method: opts?.method || 'GET' });
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ counts: {} });
    if (url.startsWith('/api/history')) {
      return jsonResponse({
        entries: [{
          operation: {
            id: opId,
            targetId: 'alpha',
            kind: 'download',
            state: 'completed',
            fileName: 'report.log',
            createdAt: '2026-12-02T00:00:00Z',
          },
        }],
        nextCursor: null,
      });
    }
    if (url === `/api/${opId}` && rejectNextInspect) {
      const fn = rejectNextInspect;
      rejectNextInspect = null;
      return fn();
    }
    if (url === `/api/${opId}`) {
      return jsonResponse({
        id: opId,
        targetId: 'alpha',
        kind: 'download',
        state: 'completed',
        fileName: 'report.log',
        remotePath: '/var/log/report.log',
        createdAt: '2026-12-02T00:00:00Z',
        finishedAt: '2026-12-02T00:00:01Z',
        output: false,
      });
    }
    if (url === `/api/${opId}/download` && opts?.method === 'POST') {
      return jsonResponse({ downloadUrl: `/downloads/${opId}/${'b'.repeat(32)}?ticket=t1` });
    }
    return jsonResponse({}, 404);
  };

  let cleanupFn = null;
  const root = new FakeElement('div');
  await renderHistoryView(root, {
    registerCleanup: fn => { cleanupFn = fn; },
    isStale: () => false,
  });

  assert.ok(typeof cleanupFn === 'function', 'Should register cleanup callback');
  const inspectBtns = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent.includes('Details') || n.textContent.includes('View') || n.textContent.includes('Inspect'));
  const dataCells = root.queryAll(n => n.tagName === 'TD');
  assert.ok(dataCells.length > 0 && dataCells.every(td => td.getAttribute('data-label')), 'Every history table cell must declare mobile data-label');
  const tableBtn = root.queryAll(n => n.tagName === 'TR').flatMap(tr => tr.queryAll(n => n.tagName === 'BUTTON')).at(-1);
  assert.ok(tableBtn, 'Expected inspect button in history row');

  await tableBtn.click();
  await new Promise(r => setTimeout(r, 10));
  assert.equal((docListeners.get('keydown')?.size ?? 0), 1);

  const dlBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Get download link')[0];
  assert.ok(dlBtn, 'Expected Get download link button for completed download');
  await dlBtn.click();
  await new Promise(r => setTimeout(r, 10));

  const dlAnchor = root.queryAll(n => n.tagName === 'A' && (n.getAttribute('href') || '').includes(`/downloads/${opId}/`))[0];
  assert.ok(dlAnchor, 'Expected rendered download capability anchor');
  assert.equal(dlAnchor.textContent, 'report.log');

  cleanupFn();
  assert.equal((docListeners.get('keydown')?.size ?? 0), 0, 'Route leave cleanup must remove keydown listener');

  // Re-mount and verify dismissed-by-user suppresses rejected fetch overwrite and tears down keydown listener
  docListeners.clear();
  const root2 = new FakeElement('div');
  await renderHistoryView(root2, { registerCleanup: fn => { cleanupFn = fn; } });
  const rowBtn2 = root2.queryAll(n => n.tagName === 'TR').flatMap(tr => tr.queryAll(n => n.tagName === 'BUTTON')).at(-1);
  rejectNextInspect = () => new Promise((_, reject) => setTimeout(() => reject(new Error('network error')), 20));
  const inspectPromise = rowBtn2.click();
  await new Promise(r => setTimeout(r, 5));
  const escHandlers = [...(docListeners.get('keydown') || [])];
  assert.equal(escHandlers.length, 1);
  escHandlers[0]({ key: 'Escape', preventDefault: () => {} });
  assert.equal((docListeners.get('keydown')?.size ?? 0), 0);
  await inspectPromise;
  const alerts = root2.queryAll(n => n.getAttribute('role') === 'alert');
  assert.equal(alerts.length, 0, 'Dismissed inspector should suppress late error alert');
});
