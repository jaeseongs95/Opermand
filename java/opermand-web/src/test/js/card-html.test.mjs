import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const cardHtmlPath = path.resolve(import.meta.dirname, '../../main/resources/mcp/card.html');
const html = fs.readFileSync(cardHtmlPath, 'utf8');
const match = html.match(/<script>([\s\S]*?)<\/script>/);
assert.ok(match, 'card.html should contain an inline <script> block');
const scriptCode = match[1];

function harness() {
  const listeners = {};
  const parentMessages = [];
  const docListeners = [];
  let intervalSeq = 1;
  const intervals = new Map();
  let clearIntervalCalls = 0;
  const parentWin = {
    postMessage(msg, origin) {
      parentMessages.push({ msg, origin });
    }
  };
  const fakeWindow = {
    parent: parentWin,
    location: { search: '' },
    addEventListener(type, fn) {
      (listeners[type] ||= []).push(fn);
    }
  };
  const makeEl = (tag = 'div') => {
    const attrs = {};
    const elemListeners = {};
    return {
      tagName: tag.toUpperCase(),
      style: {},
      files: [],
      textContent: '',
      innerHTML: '',
      className: '',
      disabled: false,
      title: '',
      hidden: false,
      children: [],
      appendChild(child) {
        this.children.push(child);
      },
      append(...kids) {
        this.children.push(...kids);
      },
      replaceChildren(...kids) {
        this.children = kids;
      },
      classList: { add() {}, remove() {}, toggle() {} },
      addEventListener(type, fn) {
        (elemListeners[type] ||= []).push(fn);
      },
      async trigger(type, ev = {}) {
        for (const fn of elemListeners[type] || []) {
          await fn(ev);
        }
      },
      setAttribute(k, v) {
        attrs[k] = String(v);
        if (k === 'id') this.id = String(v);
      },
      getAttribute(k) {
        return attrs[k];
      },
      removeAttribute(k) {
        delete attrs[k];
      },
      queryAll(pred) {
        const out = [];
        const walk = node => {
          if (!node || typeof node !== 'object') return;
          if (pred(node)) out.push(node);
          for (const ch of node.children || []) walk(ch);
        };
        walk(this);
        return out;
      },
      closest: () => null
    };
  };
  const elements = new Map();
  const warnings = [];
  const context = vm.createContext({
    window: fakeWindow,
    parent: parentWin,
    console: {
      warn: (...args) => warnings.push(args),
    },
    document: {
      hidden: false,
      documentElement: { setAttribute() {}, lang: 'en' },
      getElementById: id => {
        if (!elements.has(id)) elements.set(id, makeEl());
        return elements.get(id);
      },
      createElement: tag => makeEl(tag),
      createTextNode: text => ({ text })
    },
    navigator: { language: 'en-US' },
    crypto: globalThis.crypto,
    Uint8Array,
    btoa: globalThis.btoa,
    URL,
    URLSearchParams,
    setTimeout: () => 1,
    clearTimeout: () => {},
    setInterval: fn => {
      const id = intervalSeq++;
      intervals.set(id, fn);
      return id;
    },
    clearInterval: id => {
      clearIntervalCalls += 1;
      intervals.delete(id);
    },
    Math,
    Date,
    Object,
    Array,
    Error,
    Promise,
    JSON
  });
  vm.runInContext(scriptCode, context);
  const onMessage = listeners.message?.[0];
  assert.ok(typeof onMessage === 'function', 'window message listener must be registered');
  return {
    onMessage,
    parentWin,
    parentMessages,
    elements,
    intervals,
    getClearIntervalCalls: () => clearIntervalCalls,
    docListeners,
    warnings,
  };
}

test('card.html postMessage ignores non-parent sources and non-JSON-RPC messages', () => {
  const { onMessage, parentWin, elements } = harness();
  const initialTitle = elements.get('title').textContent;
  assert.equal(elements.get('status').getAttribute('data-state'), undefined);

  // Forged message from another window/iframe must be ignored
  onMessage({
    source: {},
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { probe: 'spoofed', uiEnabled: false },
        _meta: { sshApproval: { privateMarker: 'spoof-meta' } }
      }
    }
  });
  assert.equal(elements.get('title').textContent, initialTitle);
  assert.equal(elements.get('status').getAttribute('data-state'), undefined);

  // Message from window.parent without jsonrpc: '2.0' must be ignored
  onMessage({
    source: parentWin,
    data: {
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { probe: 'missing-rpc', uiEnabled: false }
      }
    }
  });
  assert.equal(elements.get('title').textContent, initialTitle);
  assert.equal(elements.get('status').getAttribute('data-state'), undefined);

  // Legitimate JSON-RPC 2.0 tool-result from window.parent updates UI state
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { probe: 'probe-ok', uiEnabled: true },
        _meta: { sshApproval: { privateMarker: 'valid-meta', webUrl: 'https://admin.example.test' } }
      }
    }
  });
  assert.equal(elements.get('status').getAttribute('data-state'), 'completed');
  assert.equal(elements.get('details').children.length, 1);
  assert.notEqual(elements.get('title').textContent, initialTitle);
});

test('card.html ensurePoll updates jobId on job switch, guards overlapping ticks, and calls clearInterval on RPC error', async () => {
  const { onMessage, parentWin, parentMessages, intervals, getClearIntervalCalls } = harness();

  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-1', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } }
    }
  });
  assert.equal(intervals.size, 1);

  // Switch to job-2 while active -> restarts interval targeting job-2
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-2', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } }
    }
  });
  assert.equal(intervals.size, 1);
  const activeTick = [...intervals.values()][0];
  const tick1 = activeTick();
  // Second overlapping tick must skip while RPC is in flight
  await activeTick();
  const pollCalls = parentMessages.filter(m => m.msg?.method === 'tools/call' && m.msg?.params?.name === 'show-approval');
  assert.equal(pollCalls.length, 1);
  assert.equal(pollCalls[0].msg.params.arguments.id, 'job-2');

  // RPC error triggers stopPoll() -> clearInterval called cleanly
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      id: pollCalls[0].msg.id,
      error: { message: 'expired' }
    }
  });
  await tick1;
  assert.ok(getClearIntervalCalls() >= 2);
  assert.equal(intervals.size, 0);
});

test('card.html handles 0-byte upload without chunks, connects file label for/id, and localizes format aria-label', async () => {
  const { onMessage, parentWin, parentMessages, elements } = harness();

  // Localized format aria-label on output panel
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-out', kind: 'command', state: 'completed', target: 'alpha', result: { structuredContent: { output: { id: 'out-1' } } } },
        _meta: { sshApproval: {} }
      }
    }
  });
  const formatSelect = elements.get('output-panel').queryAll(n => n.tagName === 'SELECT')[0];
  assert.equal(formatSelect.getAttribute('aria-label'), 'Output format');

  // Transfer upload mode: connected label[for=upload-file-input] + 0-byte upload skips ui-upload-chunk
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/empty.txt', elevate: false, overwrite: true }
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-1' } }
      }
    }
  });

  const controls = elements.get('controls');
  const label = controls.queryAll(n => n.tagName === 'LABEL')[0];
  const fileInput = controls.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  const uploadBtn = controls.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0];
  assert.ok(label && fileInput && uploadBtn);
  assert.equal(label.getAttribute('for'), 'upload-file-input');
  assert.equal(fileInput.getAttribute('id'), 'upload-file-input');

  fileInput.files = [{
    name: 'empty.txt',
    size: 0,
    async arrayBuffer() { return new ArrayBuffer(0); }
  }];
  const uploadPromise = uploadBtn.trigger('click');

  // Drive show-file-transfer -> ui-upload-begin -> ui-upload-finish RPC responses.
  // Poll until the finish call is answered instead of a fixed number of ticks, so a slow runner
  // (Windows CI) cannot end the loop before the card has sent every call.
  const answered = new Set();
  const deadline = Date.now() + 5000;
  while (Date.now() < deadline) {
    await new Promise(r => setTimeout(r, 5));
    const pendingCall = parentMessages.at(-1)?.msg;
    if (!pendingCall || pendingCall.method !== 'tools/call' || answered.has(pendingCall.id)) continue;
    answered.add(pendingCall.id);
    const name = pendingCall.params.name;
    if (name === 'show-file-transfer') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { uiEnabled: true }, _meta: { sshApproval: { bootstrapTicket: 'boot-2' } } } } });
    } else if (name === 'ui-upload-begin') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { transferId: 'tr-0' }, _meta: { sshApproval: { uploadTicket: 'up-tk' } } } } });
    } else if (name === 'ui-upload-finish') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { id: 'job-up', kind: 'upload', state: 'pending', target: 'alpha' } } } });
      break;
    }
  }
  await uploadPromise;

  const toolNames = parentMessages.filter(m => m.msg?.method === 'tools/call').map(m => m.msg.params.name);
  assert.equal(toolNames.includes('ui-upload-chunk'), false, '0-byte upload must never call ui-upload-chunk');
  assert.equal(toolNames.includes('ui-upload-finish'), true);
});

test('card.html dynamically localizes #lang-toggle aria-label across English and Korean without static English markup', async () => {
  assert.equal(html.includes('aria-label="Language"'), false, 'Static HTML must not hardcode English aria-label="Language"');
  const { elements } = harness();
  const langToggle = elements.get('lang-toggle');
  assert.ok(langToggle);
  assert.equal(langToggle.getAttribute('aria-label'), 'Language');

  await langToggle.trigger('click');
  assert.equal(langToggle.getAttribute('aria-label'), '언어');

  await langToggle.trigger('click');
  assert.equal(langToggle.getAttribute('aria-label'), 'Language');
});

test('card.html logs a warning when MCP host ui/initialize fails instead of silently swallowing the rejection', async () => {
  const { onMessage, parentWin, parentMessages, warnings } = harness();
  const initReq = parentMessages.find(m => m.msg?.method === 'ui/initialize');
  assert.ok(initReq, 'Expected ui/initialize JSON-RPC request on iframe boot');
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      id: initReq.msg.id,
      error: { message: 'host declined initialize' },
    },
  });
  await new Promise(r => setTimeout(r, 10));
  assert.equal(warnings.length, 1);
  assert.match(String(warnings[0][0]), /ui\/initialize failed/);
});

test('card.html resists Object.prototype keys for state and kind without throwing TypeError', () => {
  const { onMessage, parentWin, elements } = harness();
  assert.doesNotThrow(() => {
    onMessage({
      source: parentWin,
      data: {
        jsonrpc: '2.0',
        method: 'ui/notifications/tool-result',
        params: {
          structuredContent: { id: 'job-proto-1', kind: 'constructor', state: 'toString', target: 'alpha' },
          _meta: { sshApproval: {} },
        },
      },
    });
  });
  assert.equal(elements.get('status').textContent, 'Unknown');
  const dds = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.ok(dds.includes('constructor'));
});

test('card.html resets job-scoped tickets and output buffer when switching to another job', async () => {
  const { onMessage, parentWin, parentMessages, elements } = harness();

  // Receive Job A with decisionTicket and outputTicket, then read its output
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          id: 'job-A',
          kind: 'command',
          state: 'pending',
          target: 'alpha',
          result: { structuredContent: { output: { id: 'out-A' } } },
        },
        _meta: { sshApproval: { decisionTicket: 'SECRET-TICKET-JOB-A', outputTicket: 'OUT-TICKET-A' } },
      },
    },
  });
  const readOutBtn = elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Read Output')[0];
  assert.ok(readOutBtn);
  const readPromise = readOutBtn.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const outCall = parentMessages.find(m => m.msg?.params?.name === 'ui-read-command-output');
  assert.ok(outCall);
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      id: outCall.msg.id,
      result: {
        structuredContent: { eof: true, nextOffset: 16 },
        _meta: { sshOutput: { text: 'SECRET_JOB_A_OUT' } },
      },
    },
  });
  await readPromise;
  assert.equal(elements.get('output-panel').hidden, false);

  // Switch to Job B without tickets or output
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-B', kind: 'command', state: 'pending', target: 'alpha' },
        _meta: { sshApproval: {} },
      },
    },
  });
  const jobBButtons = elements.get('controls').queryAll(n => n.tagName === 'BUTTON');
  assert.equal(jobBButtons.length, 0, 'Job B must not inherit Job A decision or output buttons');
  assert.equal(elements.get('output-panel').hidden, true, 'Job B must hide Job A output panel');
  const leakedPre = elements.get('output-panel').queryAll(n => n.tagName === 'PRE');
  assert.equal(leakedPre.length, 0, 'Job B must not leak Job A output text');
});

test('card.html keeps live progress bar visible and updated across multi-chunk uploads', async () => {
  const { onMessage, parentWin, parentMessages, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024 * 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/big.bin', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-big' } },
      },
    },
  });

  const controls = elements.get('controls');
  const fileInput = controls.queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  const uploadBtn = controls.queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0];
  const size = 300 * 1024;
  fileInput.files = [{
    name: 'big.bin',
    size,
    async arrayBuffer() { return new ArrayBuffer(size); },
  }];
  const uploadPromise = uploadBtn.trigger('click');

  const observedWidths = [];
  const answered = new Set();
  const deadline = Date.now() + 5000;
  while (Date.now() < deadline) {
    await new Promise(r => setTimeout(r, 5));
    const pendingCall = parentMessages.at(-1)?.msg;
    if (!pendingCall || pendingCall.method !== 'tools/call' || answered.has(pendingCall.id)) continue;
    answered.add(pendingCall.id);
    const name = pendingCall.params.name;
    const liveProgress = elements.get('controls').queryAll(n => n.className === 'progress-bar')[0];
    const liveFill = elements.get('controls').queryAll(n => n.className === 'progress-fill')[0];
    if (name === 'show-file-transfer') {
      assert.equal(liveProgress.hidden, false, 'Live progress bar must be visible once upload starts');
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { uiEnabled: true }, _meta: { sshApproval: { bootstrapTicket: 'boot-2' } } } } });
    } else if (name === 'ui-upload-begin') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { transferId: 'tr-big' }, _meta: { sshApproval: { uploadTicket: 'up-big' } } } } });
    } else if (name === 'ui-upload-chunk') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { ok: true } } } });
      await new Promise(r => setTimeout(r, 5));
      const curFill = elements.get('controls').queryAll(n => n.className === 'progress-fill')[0];
      observedWidths.push(curFill.style.width);
    } else if (name === 'ui-upload-finish') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { id: 'job-big', kind: 'upload', state: 'pending', target: 'alpha' } } } });
      break;
    }
  }
  await uploadPromise;
  assert.deepEqual(observedWidths, ['50%', '100%']);
});

test('card.html surfaces poll errors, blocks unsafe download URL schemes, surfaces open-link failures, and defines expired/reduced-motion CSS', async () => {
  assert.match(html, /\.status\[data-state="expired"\]/);
  assert.match(html, /@media\s*\(prefers-reduced-motion:\s*reduce\)/);

  // 1. Poll error logs warning and shows error banner
  const pollH = harness();
  pollH.onMessage({
    source: pollH.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-poll-err', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } },
    },
  });
  const tick = [...pollH.intervals.values()][0];
  const tickPromise = tick();
  const pollCall = pollH.parentMessages.find(m => m.msg?.params?.name === 'show-approval');
  pollH.onMessage({ source: pollH.parentWin, data: { jsonrpc: '2.0', id: pollCall.msg.id, error: { message: 'poll boom' } } });
  await tickPromise;
  assert.ok(pollH.warnings.some(w => String(w[0]).includes('poll failed')));
  assert.equal(pollH.elements.get('message').hidden, false);
  assert.match(pollH.elements.get('message').className, /error/);

  // 2. Unsafe javascript: downloadUrl is rejected before ui/open-link
  const badUrlH = harness();
  badUrlH.onMessage({
    source: badUrlH.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-dl-bad', kind: 'download', state: 'completed', target: 'alpha' },
        _meta: { sshApproval: { downloadTicket: 'dl-tk' } },
      },
    },
  });
  const dlBtnBad = badUrlH.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Prepare Download')[0];
  const badClick = dlBtnBad.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const dlCallBad = badUrlH.parentMessages.find(m => m.msg?.params?.name === 'ui-download-link');
  badUrlH.onMessage({
    source: badUrlH.parentWin,
    data: { jsonrpc: '2.0', id: dlCallBad.msg.id, result: { _meta: { sshApproval: { downloadUrl: 'javascript:alert(1)' } } } },
  });
  await badClick;
  await new Promise(r => setTimeout(r, 15));
  assert.equal(badUrlH.parentMessages.some(m => m.msg?.method === 'ui/open-link'), false);
  assert.match(badUrlH.elements.get('message').className, /error/);

  // 3. Safe https downloadUrl when ui/open-link fails logs warning and displays error banner
  const openFailH = harness();
  openFailH.onMessage({
    source: openFailH.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-dl-fail', kind: 'download', state: 'completed', target: 'alpha' },
        _meta: { sshApproval: { downloadTicket: 'dl-tk-2' } },
      },
    },
  });
  const dlBtnFail = openFailH.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Prepare Download')[0];
  const failClick = dlBtnFail.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const dlCallFail = openFailH.parentMessages.find(m => m.msg?.params?.name === 'ui-download-link');
  openFailH.onMessage({
    source: openFailH.parentWin,
    data: { jsonrpc: '2.0', id: dlCallFail.msg.id, result: { _meta: { sshApproval: { downloadUrl: 'https://admin.example/downloads/1' } } } },
  });
  await new Promise(r => setTimeout(r, 10));
  const openLinkCall = openFailH.parentMessages.find(m => m.msg?.method === 'ui/open-link');
  assert.ok(openLinkCall);
  openFailH.onMessage({
    source: openFailH.parentWin,
    data: { jsonrpc: '2.0', id: openLinkCall.msg.id, error: { message: 'host blocked link' } },
  });
  await failClick;
  await new Promise(r => setTimeout(r, 15));
  assert.ok(openFailH.warnings.some(w => String(w[0]).includes('ui/open-link failed')));
  assert.match(openFailH.elements.get('message').className, /error/);
});
