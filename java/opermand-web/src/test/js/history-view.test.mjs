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
  let rejectNextInspect = null;

  globalThis.fetch = async (url, opts) => {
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

test('history view uses byte nextOffset for multibyte UTF-8 output and keeps pagination on empty filtered pages', async () => {
  const opId = 'c'.repeat(48);
  const outputOffsets = [];
  const historyCursors = [];

  globalThis.fetch = async url => {
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ counts: {} });
    if (url.startsWith('/api/history')) {
      const qs = new URLSearchParams(url.split('?')[1] || '');
      const cursor = qs.get('cursor') || '';
      historyCursors.push(cursor);
      if (!cursor) {
        return jsonResponse({ entries: [], nextCursor: 'page-2-cursor' });
      }
      return jsonResponse({
        entries: [{
          operation: {
            id: opId,
            targetId: 'alpha',
            kind: 'command',
            state: 'completed',
            command: 'echo utf8',
            createdAt: '2026-12-02T00:00:00Z',
          },
        }],
        nextCursor: null,
      });
    }
    if (url === `/api/${opId}`) {
      return jsonResponse({
        id: opId,
        targetId: 'alpha',
        kind: 'command',
        state: 'completed',
        command: 'echo utf8',
        createdAt: '2026-12-02T00:00:00Z',
        finishedAt: '2026-12-02T00:00:01Z',
        output: true,
      });
    }
    if (url.startsWith(`/api/outputs/${opId}`)) {
      const qs = new URLSearchParams(url.split('?')[1] || '');
      const off = Number(qs.get('offset'));
      outputOffsets.push(off);
      if (off === 0) {
        return jsonResponse({ text: '가나다', nextOffset: 9, eof: false, totalBytes: 18 });
      }
      return jsonResponse({ text: '라마바', nextOffset: 18, eof: true, totalBytes: 18 });
    }
    return jsonResponse({}, 404);
  };

  let cleanupFn = null;
  const root = new FakeElement('div');
  await renderHistoryView(root, { registerCleanup: fn => { cleanupFn = fn; }, isStale: () => false });

  // Empty entries with non-null nextCursor still renders Load next page button
  const nextPageBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Load next page')[0];
  assert.ok(nextPageBtn, 'Expected Load next page button even when filtered page has empty entries');
  await nextPageBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.deepEqual(historyCursors, ['', 'page-2-cursor']);
  assert.ok(root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Previous page').length === 1);

  const inspectBtn = root.queryAll(n => n.tagName === 'TR').flatMap(tr => tr.queryAll(n => n.tagName === 'BUTTON')).at(-1);
  await inspectBtn.click();
  await new Promise(r => setTimeout(r, 15));
  await root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Read output')[0].click();
  await new Promise(r => setTimeout(r, 15));

  const loadMoreBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent.includes('Load more'))[0];
  assert.ok(loadMoreBtn, 'Expected Load more output button');
  assert.ok(loadMoreBtn.textContent.includes('9 B'), 'Load more label must report UTF-8 byte offset 9 B, not char length 3 B');
  await loadMoreBtn.click();
  await new Promise(r => setTimeout(r, 15));

  assert.deepEqual(outputOffsets, [0, 9]);
  const outputText = root.queryAll(n => n.tagName === 'PRE').at(-1)?.textContent;
  assert.equal(outputText, '가나다라마바');
  cleanupFn?.();
});

test('history view aborts in-flight fetches on route leave and aborts superseded filter queries', async () => {
  // 1. Superseded filter change aborts prior /api/history AbortController
  const historySignals = [];
  let callIndex = 0;
  globalThis.fetch = async (url, opts = {}) => {
    if (url === '/api/targets') return jsonResponse({ targets: [{ id: 'alpha', os: 'linux' }] });
    if (url.startsWith('/api/automation-metrics')) return jsonResponse({ counts: {} });
    if (url.startsWith('/api/history')) {
      historySignals.push(opts.signal);
      const idx = callIndex++;
      if (idx === 0) return jsonResponse({ entries: [], nextCursor: null });
      if (idx === 1) {
        return new Promise((_, reject) => {
          opts.signal.addEventListener('abort', () => {
            const err = new Error('aborted');
            err.name = 'AbortError';
            reject(err);
          });
        });
      }
      return jsonResponse({ entries: [], nextCursor: null });
    }
    return jsonResponse({}, 404);
  };

  let cleanupFn = null;
  const root = new FakeElement('div');
  const routeController = new AbortController();
  await renderHistoryView(root, {
    registerCleanup: fn => { cleanupFn = fn; },
    isStale: () => routeController.signal.aborted,
    signal: routeController.signal,
  });

  const stateSelect = root.queryAll(n => n.tagName === 'SELECT')[1];
  assert.ok(stateSelect);
  stateSelect.value = 'failed';
  for (const fn of stateSelect.listeners.get('change') || []) fn({});
  await new Promise(r => setTimeout(r, 5));
  assert.equal(historySignals.length, 2);
  assert.equal(historySignals[1].aborted, false);

  // Changing filter again before previous request settles must abort historySignals[1]
  stateSelect.value = 'completed';
  for (const fn of stateSelect.listeners.get('change') || []) fn({});
  await new Promise(r => setTimeout(r, 15));
  assert.equal(historySignals.length, 3);
  assert.equal(historySignals[1].aborted, true, 'Superseded filter change must abort previous in-flight history request');
  assert.equal(root.queryAll(n => n.getAttribute('role') === 'alert').length, 0);

  // 2. Route leave aborts active in-flight fetch via routeSignal
  let routeSignalCaptured = null;
  const routeCtrl2 = new AbortController();
  globalThis.fetch = async (url, opts = {}) => {
    if (url === '/api/targets') {
      routeSignalCaptured = opts.signal;
      return new Promise((_, reject) => {
        opts.signal.addEventListener('abort', () => {
          const err = new Error('aborted');
          err.name = 'AbortError';
          reject(err);
        });
      });
    }
    return jsonResponse({}, 404);
  };
  const root2 = new FakeElement('div');
  const pending = renderHistoryView(root2, { isStale: () => routeCtrl2.signal.aborted, signal: routeCtrl2.signal });
  await new Promise(r => setTimeout(r, 5));
  assert.ok(routeSignalCaptured && !routeSignalCaptured.aborted);
  routeCtrl2.abort();
  await pending;
  assert.equal(routeSignalCaptured.aborted, true);
  cleanupFn?.();
});

test('history view covers filters, date validation, pagination back, import draft, format switch, and error paths', async () => {
  docListeners.clear();
  const opCmd = 'd'.repeat(48);
  const opEmpty = 'e'.repeat(48);
  const opPath = 'f'.repeat(48);
  const historyUrls = [];
  const outputUrls = [];
  const navigated = [];
  const sessionStore = new Map();
  const prevSessionStorage = globalThis.sessionStorage;
  globalThis.sessionStorage = {
    getItem: k => sessionStore.get(k) ?? null,
    setItem: (k, v) => sessionStore.set(k, String(v)),
    removeItem: k => sessionStore.delete(k),
  };

  let failTargets = false;
  let failMetrics = false;
  let failHistory = false;
  let failInspect = false;
  let failOutput = false;
  let failDownload = false;

  globalThis.fetch = async (url, opts = {}) => {
    if (url === '/api/targets') {
      if (failTargets) return jsonResponse({ detail: 'targets down' }, 500);
      return jsonResponse({ targets: [{ id: 'alpha', displayName: 'Alpha Prod' }, { id: 'beta' }] });
    }
    if (url.startsWith('/api/automation-metrics')) {
      if (failMetrics) return jsonResponse({ detail: 'metrics down' }, 500);
      return jsonResponse({ pending: 1, queued: 0, running: 1, completed: 5, failed: 0, denied: 0, unknown: 0 });
    }
    if (url.startsWith('/api/history')) {
      historyUrls.push(url);
      if (failHistory) return jsonResponse({ detail: 'history down' }, 500);
      const qs = new URLSearchParams(url.split('?')[1] || '');
      const cursor = qs.get('cursor') || '';
      if (!cursor) {
        return jsonResponse({
          entries: [
            { operation: { id: opCmd, targetId: 'alpha', kind: 'command', state: 'completed', command: 'uptime', createdAt: '2026-12-02T00:00:00Z' } },
            { operation: { id: opPath, targetId: 'beta', kind: 'download', state: 'completed', remotePath: '/etc/hosts', createdAt: '2026-12-02T00:00:00Z' } },
            { operation: { id: opEmpty, targetId: 'beta', kind: 'command', state: 'failed', createdAt: '2026-12-02T00:00:00Z' } },
          ],
          nextCursor: 'cursor-2',
        });
      }
      return jsonResponse({ entries: [], nextCursor: null });
    }
    if (url === `/api/${opCmd}`) {
      if (failInspect) return jsonResponse({ detail: 'inspect boom' }, 500);
      return jsonResponse({ id: opCmd, targetId: 'alpha', kind: 'command', state: 'completed', command: 'uptime', createdAt: '2026-12-02T00:00:00Z', output: true });
    }
    if (url === `/api/${opPath}`) {
      return jsonResponse({ id: opPath, targetId: 'beta', kind: 'download', state: 'completed', remotePath: '/etc/hosts', createdAt: '2026-12-02T00:00:00Z', output: false });
    }
    if (url === `/api/${opPath}/download` && opts.method === 'POST') {
      if (failDownload) return jsonResponse({ detail: 'download unavailable' }, 404);
      return jsonResponse({ downloadUrl: `/downloads/${opPath}/tok` });
    }
    if (url.startsWith(`/api/outputs/${opCmd}`)) {
      outputUrls.push(url);
      if (failOutput) return jsonResponse({ detail: 'output unavailable' }, 500);
      return jsonResponse({ text: '', nextOffset: 0, eof: true, totalBytes: 0 });
    }
    return jsonResponse({}, 404);
  };

  try {
    let cleanupFn = null;
    const root = new FakeElement('div');
    await renderHistoryView(root, {
      navigate: p => navigated.push(p),
      registerCleanup: fn => { cleanupFn = fn; },
    });

    // Target select includes displayName formatting
    const [targetSelect, stateSelect] = root.queryAll(n => n.tagName === 'SELECT');
    assert.ok(targetSelect.children.some(o => o.textContent === 'Alpha Prod (alpha)'));
    assert.ok(targetSelect.children.some(o => o.textContent === 'beta'));

    // Preview column includes command, remotePath, and em-dash fallback
    const previews = root.queryAll(n => n.className === 'cmd-table-preview').map(n => n.textContent);
    assert.deepEqual(previews, ['uptime', '/etc/hosts', '—']);

    // Filter inputs: query + Enter, targetSelect change, date inputs, invalid date range, Search & Clear
    const queryInput = root.queryAll(n => n.getAttribute('id') === 'history-query-input')[0];
    const fromDate = root.queryAll(n => n.getAttribute('id') === 'history-from-date')[0];
    const toDate = root.queryAll(n => n.getAttribute('id') === 'history-to-date')[0];
    const searchBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Search')[0];
    const clearBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Reset')[0];

    fromDate.value = '2026-12-10';
    toDate.value = '2026-12-01';
    for (const fn of toDate.listeners.get('change') || []) fn({});
    await new Promise(r => setTimeout(r, 10));
    assert.ok(root.queryAll(n => n.getAttribute('role') === 'alert').length >= 1, 'Invalid date range must show alert');

    queryInput.value = 'uptime';
    targetSelect.value = 'alpha';
    stateSelect.value = 'completed';
    fromDate.value = '2026-12-01';
    toDate.value = '2026-12-10';
    for (const fn of fromDate.listeners.get('change') || []) fn({});
    for (const fn of targetSelect.listeners.get('change') || []) fn({});
    for (const fn of queryInput.listeners.get('keydown') || []) fn({ key: 'Enter', preventDefault: () => {} });
    await searchBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.ok(historyUrls.some(u => u.includes('q=uptime') && u.includes('target=alpha') && u.includes('state=completed') && u.includes('from=') && u.includes('to=')));

    // Clear resets all filters
    await clearBtn.click();
    await new Promise(r => setTimeout(r, 20));
    assert.equal(queryInput.value, '');
    assert.equal(targetSelect.value, '');
    assert.equal(fromDate.value, '');

    // Pagination forward & back (Previous page button)
    const nextBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Load next page')[0];
    await nextBtn.click();
    await new Promise(r => setTimeout(r, 15));
    const prevBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Previous page')[0];
    assert.ok(prevBtn);
    await prevBtn.click();
    await new Promise(r => setTimeout(r, 15));

    // Inspect command op -> import to policy + read empty output + switch format to json + output error
    const rowBtns = root.queryAll(n => n.tagName === 'TR').flatMap(tr => tr.queryAll(n => n.tagName === 'BUTTON'));
    await rowBtns[0].click();
    await new Promise(r => setTimeout(r, 15));

    const importBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Import to Command Policy')[0];
    assert.ok(importBtn);
    await importBtn.click();
    assert.deepEqual(navigated, ['/servers']);
    assert.ok(sessionStore.size === 1);

    const readBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Read output')[0];
    await readBtn.click();
    await new Promise(r => setTimeout(r, 15));
    const fmtSelect = root.queryAll(n => n.tagName === 'SELECT' && n.getAttribute('aria-label')?.includes('Output format'))[0];
    assert.ok(fmtSelect);
    fmtSelect.value = 'json';
    for (const fn of fmtSelect.listeners.get('change') || []) fn({});
    await new Promise(r => setTimeout(r, 15));
    assert.ok(outputUrls.some(u => u.includes('format=json')));

    // Output fetch error renders alert
    failOutput = true;
    await readBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.ok(root.queryAll(n => n.textContent.includes('output unavailable')).length > 0);
    failOutput = false;

    // Close inspector via button, then test download error & inspect error
    const closeBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Close')[0];
    await closeBtn.click();

    failDownload = true;
    await rowBtns[1].click();
    await new Promise(r => setTimeout(r, 15));
    const dlBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Get download link')[0];
    await dlBtn.click();
    await new Promise(r => setTimeout(r, 15));
    assert.ok(root.queryAll(n => n.textContent.includes('download unavailable')).length > 0);
    failDownload = false;

    failInspect = true;
    await rowBtns[0].click();
    await new Promise(r => setTimeout(r, 15));
    assert.ok(root.queryAll(n => n.textContent.includes('inspect boom')).length > 0);
    failInspect = false;

    // Metrics/history/targets failure paths
    failTargets = true;
    failMetrics = true;
    failHistory = true;
    const rootErr = new FakeElement('div');
    await renderHistoryView(rootErr, {});
    assert.ok(rootErr.queryAll(n => n.textContent.includes('history down')).length > 0);
    const stateOptions = rootErr
      .queryAll(n => n.getAttribute('id') === 'history-state-select')[0]
      .queryAll(n => n.tagName === 'OPTION')
      .map(n => n.getAttribute('value'));
    assert.ok(stateOptions.includes('starting'), 'history state filter must include starting');
    assert.ok(stateOptions.includes('terminating'), 'history state filter must include terminating');
    assert.ok(stateOptions.includes('cancelled'), 'history state filter must include cancelled');
    cleanupFn?.();
  } finally {
    globalThis.sessionStorage = prevSessionStorage;
  }
});

test('history-view blocks unsafe downloadUrl schemes and preserves page state when pagination fails', async () => {
  const opDl = 'c'.repeat(48);
  let failNextPage = false;
  globalThis.fetch = async (url, opts = {}) => {
    if (url === '/api/targets') return jsonResponse({ targets: [] });
    if (url === '/api/automation-metrics') return jsonResponse({ pending: 0, queued: 0, running: 0, completed: 1, failed: 0, denied: 0, unknown: 0 });
    if (url.startsWith('/api/history')) {
      if (url.includes('cursor=page-2') && failNextPage) {
        return jsonResponse({ detail: 'page-2 unavailable' }, 500);
      }
      return jsonResponse({
        entries: [
          { operation: { id: opDl, targetId: 'win-01', kind: 'download', state: 'completed', remotePath: '/tmp/a', createdAt: '2026-12-02T00:00:00Z' } },
        ],
        nextCursor: url.includes('cursor=page-2') ? null : 'page-2',
      });
    }
    if (url === `/api/${opDl}`) {
      return jsonResponse({ id: opDl, targetId: 'win-01', kind: 'download', state: 'completed', remotePath: '/tmp/a', createdAt: '2026-12-02T00:00:00Z', output: false });
    }
    if (url === `/api/${opDl}/download` && opts.method === 'POST') {
      return jsonResponse({ downloadUrl: 'javascript:alert(1)' });
    }
    return jsonResponse({}, 404);
  };

  const root = new FakeElement('div');
  let cleanupFn = null;
  await renderHistoryView(root, { registerCleanup: fn => { cleanupFn = fn; } });

  // Target cell has nowrap helper class (.cell-target)
  const targetCell = root.queryAll(n => n.tagName === 'TD' && n.textContent === 'win-01')[0];
  assert.equal(targetCell.className, 'cell-target');

  // Unsafe javascript: downloadUrl is blocked (no anchor rendered)
  const inspectBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Inspect')[0];
  await inspectBtn.click();
  await new Promise(r => setTimeout(r, 15));
  const dlBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Get download link')[0];
  await dlBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.equal(root.queryAll(n => n.tagName === 'A' && n.href === 'javascript:alert(1)').length, 0);

  // Failed pagination does not advance cursorStack / currentCursor
  failNextPage = true;
  const nextBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Load next page')[0];
  await nextBtn.click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.textContent.includes('page-2 unavailable')).length > 0);
  // Retrying page 1 -> page 2 succeeds with Previous page enabled only after success (page 2)
  failNextPage = false;
  const searchBtn = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Search')[0];
  await searchBtn.click();
  await new Promise(r => setTimeout(r, 15));
  const nextBtn2 = root.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Load next page')[0];
  await nextBtn2.click();
  await new Promise(r => setTimeout(r, 15));
  assert.ok(root.queryAll(n => n.textContent.includes('Page 2')).length > 0);
  cleanupFn?.();
});
