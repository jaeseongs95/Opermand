import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { initCard } from '../../main/js/card-app.mjs';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UI');


const currentDir = path.dirname(fileURLToPath(import.meta.url));
const cardAppPath = path.resolve(currentDir, '../../main/js/card-app.mjs');
const cardHtmlPath = path.resolve(currentDir, '../../main/resources/mcp/card.html');
const cardAppSource = fs.readFileSync(cardAppPath, 'utf8').replace(/\r\n/g, '\n');
const html = fs.readFileSync(cardHtmlPath, 'utf8').replace(/\r\n/g, '\n');
const match = html.match(/<script>([\s\S]*?)<\/script>/);
assert.ok(match, 'card.html should contain an inline script block');
const inlineScript = match[1].trim();
const expectedMarker = 'export function initCard(';
assert.ok(cardAppSource.startsWith(expectedMarker), 'card-app.mjs must export initCard');
const expectedInline = `(() => {\nfunction initCard(${cardAppSource.slice(expectedMarker.length).trimEnd()}\ninitCard(globalThis);\n})();`;
assert.equal(inlineScript, expectedInline, 'card.html inline script must stay byte-for-byte synced with card-app.mjs');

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
    },
    removeEventListener(type, fn) {
      if (!listeners[type]) return;
      listeners[type] = listeners[type].filter(existing => existing !== fn);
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
  const fakeEnv = {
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
    TextEncoder,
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
  };
  const card = initCard(fakeEnv);
  const onMessage = listeners.message?.[0];
  const onPageHide = listeners.pagehide?.[0];
  const onPageShow = listeners.pageshow?.[0];
  assert.ok(typeof onMessage === 'function', 'window message listener must be registered');
  assert.ok(typeof onPageHide === 'function', 'window pagehide listener must be registered');
  assert.ok(typeof onPageShow === 'function', 'window pageshow listener must be registered');
  return {
    onMessage,
    onPageHide,
    onPageShow,
    dispose: card.dispose,
    getPendingRpcPromises: card.getPendingRpcPromises,
    getListenerCounts: () => ({
      message: listeners.message?.length ?? 0,
      pagehide: listeners.pagehide?.length ?? 0,
      pageshow: listeners.pageshow?.length ?? 0,
    }),
    parentWin,
    parentMessages,
    doc: fakeEnv.document,
    elements,
    intervals,
    getClearIntervalCalls: () => clearIntervalCalls,
    docListeners,
    warnings,
  };
}

async function nextPendingToolCall(parentMessages, answered, deadline) {
  while (Date.now() < deadline) {
    await new Promise(r => setTimeout(r, 5));
    const pendingCall = parentMessages.at(-1)?.msg;
    if (pendingCall && pendingCall.method === 'tools/call' && !answered.has(pendingCall.id)) {
      answered.add(pendingCall.id);
      return pendingCall;
    }
  }
  return null;
}

function assertUploadDetails(elements, remotePath, expectedLabel) {
  const dds = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.ok(dds.includes(expectedLabel));
  assert.ok(dds.includes(remotePath));
  assert.equal(elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File').length, 1);
}

test('card.html postMessage ignores non-parent sources and non-JSON-RPC messages', veridgerCase('SSH_PORTAL-TC-UI-0149', () => {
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
}));

test('card.html ensurePoll updates jobId on job switch, guards overlapping ticks, and calls clearInterval on RPC error', veridgerCase('SSH_PORTAL-TC-UI-0150', async () => {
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
}));

test('card.html handles 0-byte upload without chunks, connects file label for/id, and localizes format aria-label', veridgerCase('SSH_PORTAL-TC-UI-0151', async () => {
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
  let pendingCall;
  while ((pendingCall = await nextPendingToolCall(parentMessages, answered, deadline)) !== null) {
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
}));

test('card.html dynamically localizes #lang-toggle aria-label across English and Korean without static English markup', veridgerCase('SSH_PORTAL-TC-UI-0152', async () => {
  assert.equal(html.includes('aria-label="Language"'), false, 'Static HTML must not hardcode English aria-label="Language"');
  const { elements } = harness();
  const langToggle = elements.get('lang-toggle');
  assert.ok(langToggle);
  assert.equal(langToggle.getAttribute('aria-label'), 'Language');

  await langToggle.trigger('click');
  assert.equal(langToggle.getAttribute('aria-label'), '언어');

  await langToggle.trigger('click');
  assert.equal(langToggle.getAttribute('aria-label'), 'Language');
}));

test('card.html logs a warning when MCP host ui/initialize fails instead of silently swallowing the rejection', veridgerCase('SSH_PORTAL-TC-UI-0153', async () => {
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
}));

test('card.html resists Object.prototype keys for state and kind without throwing TypeError', veridgerCase('SSH_PORTAL-TC-UI-0154', () => {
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
}));

test('card.html resets job-scoped tickets, output buffer, and message banner when switching jobs or transfers', veridgerCase('SSH_PORTAL-TC-UI-0155', async () => {
  const { onMessage, parentWin, parentMessages, elements } = harness();

  // Receive Job A with decisionTicket and outputTicket, then read its output (including multibyte UTF-8)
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
  readOutBtn.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const outCall = parentMessages.find(m => m.msg?.params?.name === 'ui-read-command-output');
  assert.ok(outCall);
  const sampleOut = 'SECRET_JOB_A_OUT_한글';
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      id: outCall.msg.id,
      result: {
        structuredContent: { eof: true, nextOffset: 23 },
        _meta: { sshOutput: { text: sampleOut } },
      },
    },
  });
  await new Promise(r => setTimeout(r, 20));
  assert.equal(elements.get('output-panel').hidden, false);
  const jobAPre = elements.get('output-panel').queryAll(n => n.tagName === 'PRE');
  assert.equal(jobAPre.length, 1, 'Job A output <pre> must actually render before switching');
  assert.equal(jobAPre[0].textContent, sampleOut);
  const sectionLabel = elements.get('output-panel').queryAll(n => n.className === 'section-label')[0];
  assert.match(sectionLabel.textContent, /23 bytes/, 'UTF-8 byte length must count multi-byte characters accurately');

  // Switch to Job B WITHOUT _meta (must clear Job A tickets and output buffer via isJobSwitch)
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          id: 'job-B',
          kind: 'command',
          state: 'pending',
          target: 'alpha',
          result: { structuredContent: { output: { id: 'out-B' } } },
        },
      },
    },
  });
  const jobBButtons = elements.get('controls').queryAll(n => n.tagName === 'BUTTON');
  assert.equal(jobBButtons.length, 0, 'Job B without _meta must not inherit Job A decision or output tickets');
  const leakedPre = elements.get('output-panel').queryAll(n => n.tagName === 'PRE');
  assert.equal(leakedPre.length, 0, 'Job B must not leak Job A output text even when Job B has an output ref');

  // Switch to Job C without output ref -> panel must hide completely
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-C', kind: 'command', state: 'pending', target: 'alpha' },
        _meta: { sshApproval: {} },
      },
    },
  });
  assert.equal(elements.get('output-panel').hidden, true, 'Job C must hide output panel');
  assert.equal(elements.get('output-panel').queryAll(n => n.tagName === 'PRE').length, 0);

  // Transfer mode localizes direction and clears bootstrapTicket when switching transfers without _meta
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/a.txt', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-a' } },
      },
    },
  });
  const ddsEn = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.ok(ddsEn.includes('Upload'), 'Transfer direction must be localized in English');
  await elements.get('lang-toggle').trigger('click');
  const ddsKo = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.ok(ddsKo.includes('업로드'), 'Transfer direction must be localized in Korean');
}));

test('card.html isolates stale async poll errors, stale output reads, download banners, and ABA poll responses across job switches', veridgerCase('SSH_PORTAL-TC-UI-0156', async () => {
  // 1. Job A delayed poll error must not stop Job B polling or pollute Job B banner
  const h1 = harness();
  h1.onMessage({
    source: h1.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-A', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } } },
  });
  const tickA = [...h1.intervals.values()][0];
  const tickAPromise = tickA();
  const pollCallA = h1.parentMessages.find(m => m.msg?.params?.name === 'show-approval' && m.msg?.params?.arguments?.id === 'job-A');
  assert.ok(pollCallA);

  h1.onMessage({
    source: h1.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-B', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } } },
  });
  assert.equal(h1.intervals.size, 1);

  h1.onMessage({ source: h1.parentWin, data: { jsonrpc: '2.0', id: pollCallA.msg.id, error: { message: 'job-A ticket expired' } } });
  await tickAPromise;
  assert.equal(h1.intervals.size, 1, 'Job A delayed poll error must not stop Job B polling');
  assert.equal(h1.elements.get('message').hidden, true, 'Job A poll error must not pollute Job B banner');

  // 2. Job A delayed output read must not leak into Job B output panel
  const h2 = harness();
  h2.onMessage({
    source: h2.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-A', kind: 'command', state: 'completed', target: 'alpha', result: { structuredContent: { output: { id: 'out-A' } } } },
        _meta: { sshApproval: { outputTicket: 'tk-A' } },
      },
    },
  });
  const readBtn = h2.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Read Output')[0];
  readBtn.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const outReqA = h2.parentMessages.find(m => m.msg?.params?.name === 'ui-read-command-output');
  assert.ok(outReqA);

  h2.onMessage({
    source: h2.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-B', kind: 'command', state: 'pending', target: 'alpha' }, _meta: { sshApproval: {} } } },
  });
  h2.onMessage({
    source: h2.parentWin,
    data: { jsonrpc: '2.0', id: outReqA.msg.id, result: { structuredContent: { eof: true, nextOffset: 16 }, _meta: { sshOutput: { text: 'SECRET_JOB_A_OUT' } } } },
  });
  await new Promise(r => setTimeout(r, 20));
  assert.equal(h2.elements.get('output-panel').hidden, true);
  assert.equal(h2.elements.get('output-panel').queryAll(n => n.tagName === 'PRE').length, 0);

  // 3. Job A download URL banner must clear on Job B switch
  const h3 = harness();
  h3.onMessage({
    source: h3.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-dl', kind: 'download', state: 'completed', target: 'alpha' }, _meta: { sshApproval: { downloadTicket: 'dl-1' } } },
    },
  });
  const dlBtn = h3.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Prepare Download')[0];
  dlBtn.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const dlReq = h3.parentMessages.find(m => m.msg?.params?.name === 'ui-download-link');
  h3.onMessage({ source: h3.parentWin, data: { jsonrpc: '2.0', id: dlReq.msg.id, result: { _meta: { sshApproval: { downloadUrl: 'https://admin.example/downloads/secret' } } } } });
  await new Promise(r => setTimeout(r, 10));
  const openReq = h3.parentMessages.find(m => m.msg?.method === 'ui/open-link');
  h3.onMessage({ source: h3.parentWin, data: { jsonrpc: '2.0', id: openReq.msg.id, result: {} } });
  await new Promise(r => setTimeout(r, 15));
  assert.equal(h3.elements.get('message').hidden, false);
  assert.match(h3.elements.get('message').textContent, /secret/);

  h3.onMessage({
    source: h3.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-next', kind: 'command', state: 'pending', target: 'alpha' }, _meta: { sshApproval: {} } } },
  });
  assert.equal(h3.elements.get('message').hidden, true, 'Switching jobs must clear prior download URL banner');
  assert.equal(h3.elements.get('message').textContent, '');

  // 4. ABA job switch (A -> B -> A terminating) must ignore stale pending poll response from first A
  const h4 = harness();
  h4.onMessage({
    source: h4.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-A', kind: 'command', state: 'pending', target: 'alpha' }, _meta: { sshApproval: { decisionTicket: 'old-tk' } } } },
  });
  const firstTickA = [...h4.intervals.values()][0];
  const firstTickPromise = firstTickA();
  const firstPollA = h4.parentMessages.find(m => m.msg?.params?.name === 'show-approval');
  assert.ok(firstPollA);

  h4.onMessage({
    source: h4.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-B', kind: 'command', state: 'completed', target: 'alpha' }, _meta: { sshApproval: {} } } },
  });
  h4.onMessage({
    source: h4.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/tool-result', params: { structuredContent: { id: 'job-A', kind: 'command', state: 'terminating', target: 'alpha' }, _meta: { sshApproval: {} } } },
  });
  assert.equal(h4.elements.get('status').getAttribute('data-state'), 'terminating');

  h4.onMessage({
    source: h4.parentWin,
    data: {
      jsonrpc: '2.0',
      id: firstPollA.msg.id,
      result: { structuredContent: { id: 'job-A', kind: 'command', state: 'pending', target: 'alpha' }, _meta: { sshApproval: { decisionTicket: 'stale-tk' } } },
    },
  });
  await firstTickPromise;
  assert.equal(h4.elements.get('status').getAttribute('data-state'), 'terminating', 'Stale ABA poll response must not revert terminating back to pending');
  assert.equal(h4.elements.get('controls').queryAll(n => n.tagName === 'BUTTON').length, 0);
}));

test('card.html keeps live progress bar visible and updated across multi-chunk uploads', veridgerCase('SSH_PORTAL-TC-UI-0157', async () => {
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
  let pendingCall;
  while ((pendingCall = await nextPendingToolCall(parentMessages, answered, deadline)) !== null) {
    const name = pendingCall.params.name;
    const liveProgress = elements.get('controls').queryAll(n => n.className === 'progress-bar')[0];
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
}));

function parseCssCustomProps(block) {
  const vars = new Map();
  for (const [, name, rawVal] of block.matchAll(/(--[A-Za-z0-9-]+)\s*:\s*([^;]+);/g)) {
    const val = rawVal.trim();
    const fallbackMatch = val.match(/var\(\s*--[A-Za-z0-9-]+\s*,\s*(#[0-9a-fA-F]{3,6})\s*\)/);
    vars.set(name, fallbackMatch ? fallbackMatch[1] : val);
  }
  return vars;
}

function hexToLinearRgb(hex) {
  const clean = String(hex).replace(/^#/, '');
  const full = clean.length === 3 ? clean.split('').map(c => c + c).join('') : clean;
  if (!/^[0-9a-fA-F]{6}$/.test(full)) {
    throw new Error(`Unsupported color token value: ${hex}`);
  }
  return [0, 2, 4].map(i => {
    const srgb = parseInt(full.slice(i, i + 2), 16) / 255;
    return srgb <= 0.04045 ? srgb / 12.92 : ((srgb + 0.055) / 1.055) ** 2.4;
  });
}

function contrastRatio(hexA, hexB) {
  const lum = hex => {
    const [r, g, b] = hexToLinearRgb(hex);
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  const [l1, l2] = [lum(hexA), lum(hexB)].sort((a, b) => b - a);
  return (l1 + 0.05) / (l2 + 0.05);
}

test('card.html surfaces poll errors, blocks unsafe download URL schemes, surfaces open-link failures, and defines expired/reduced-motion CSS', veridgerCase('SSH_PORTAL-TC-UI-0158', async () => {
  assert.match(html, /\.status\[data-state="expired"]/);
  assert.match(html, /@media\s*\(prefers-reduced-motion:\s*reduce\)/);
  assert.match(html, /word-break:\s*keep-all/);
  assert.match(html, /min-height:\s*44px/);
  assert.doesNotMatch(cardAppSource, /\bnode:vm\b|\beval\s*\(|\bnew\s+Function\b/);

  const lightMatch = html.match(/:root\s*\{([^}]+)}/);
  const darkMediaMatch = html.match(/:root:not\(\[data-theme="light"]\)\s*\{([^}]+)}/);
  const darkAttrMatch = html.match(/:root\[data-theme="dark"]\s*\{([^}]+)}/);
  assert.ok(lightMatch && darkMediaMatch && darkAttrMatch, 'card.html must define light, OS dark, and attribute dark token blocks');
  for (const [label, vars] of [
    ['light', parseCssCustomProps(lightMatch[1])],
    ['dark-media', parseCssCustomProps(darkMediaMatch[1])],
    ['dark-attr', parseCssCustomProps(darkAttrMatch[1])],
  ]) {
    assert.ok(contrastRatio(vars.get('--accent-btn-ink'), vars.get('--accent-btn-bg')) >= 4.5, `${label} primary button contrast >= 4.5`);
    assert.ok(contrastRatio(vars.get('--accent-btn-ink'), vars.get('--accent-btn-hover')) >= 4.5, `${label} primary button hover contrast >= 4.5`);
    assert.ok(contrastRatio(vars.get('--focus'), vars.get('--surface')) >= 3.0, `${label} focus vs surface contrast >= 3.0`);
    assert.ok(contrastRatio(vars.get('--focus'), vars.get('--soft')) >= 3.0, `${label} focus vs soft contrast >= 3.0`);
  }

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

  // 2. Unsafe "javascript:" downloadUrl is rejected before ui/open-link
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
}));

test('card.html preserves active transfer state and displays an error banner on isError tool-result notifications', veridgerCase('SSH_PORTAL-TC-UI-0159', async () => {
  const { onMessage, parentWin, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/report.bin', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-err-1' } },
      },
    },
  });

  assert.doesNotThrow(() => {
    onMessage({
      source: parentWin,
      data: {
        jsonrpc: '2.0',
        method: 'ui/notifications/tool-result',
        params: {
          isError: true,
          content: [{ type: 'text', text: 'REQUEST_REFUSED' }],
        },
      },
    });
  });

  assert.equal(elements.get('message').hidden, false);
  assert.match(elements.get('message').className, /error/);
  assert.equal(elements.get('message').textContent, 'REQUEST_REFUSED');
  assertUploadDetails(elements, '/tmp/report.bin', 'Upload');

  await assert.doesNotReject(() => elements.get('lang-toggle').trigger('click'));
  const ddsAfterToggle = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.ok(ddsAfterToggle.includes('업로드'));
  assert.ok(ddsAfterToggle.includes('/tmp/report.bin'));

  assert.doesNotThrow(() => {
    onMessage({
      source: parentWin,
      data: {
        jsonrpc: '2.0',
        method: 'ui/notifications/tool-result',
        params: { isError: true, content: [] },
      },
    });
  });
  assert.equal(elements.get('message').hidden, false);
  assert.match(elements.get('message').className, /error/);
  assert.ok(elements.get('message').textContent.length > 0);
}));

test('card.html ignores unrecognized partial tool-result payloads in transfer mode without crashing or corrupting state', veridgerCase('SSH_PORTAL-TC-UI-0160', async () => {
  const { onMessage, parentWin, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 2048,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/payload.bin', elevate: false, overwrite: false },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-partial-1' } },
      },
    },
  });

  assert.doesNotThrow(() => {
    onMessage({
      source: parentWin,
      data: {
        jsonrpc: '2.0',
        method: 'ui/notifications/tool-result',
        params: { structuredContent: { ok: true } },
      },
    });
  });
  assert.doesNotThrow(() => {
    onMessage({
      source: parentWin,
      data: {
        jsonrpc: '2.0',
        method: 'ui/notifications/tool-result',
        params: { structuredContent: { transfer: 'invalid' } },
      },
    });
  });

  assertUploadDetails(elements, '/tmp/payload.bin', 'Upload');

  await assert.doesNotReject(() => elements.get('lang-toggle').trigger('click'));
  const ddsKo = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.ok(ddsKo.includes('업로드'));
  assert.ok(ddsKo.includes('/tmp/payload.bin'));
}));

test('card.html ignores partial job tool-result payloads missing an id and preserves existing job state and controls', veridgerCase('SSH_PORTAL-TC-UI-0161', async () => {
  const { onMessage, parentWin, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-1', kind: 'command', state: 'pending', target: 'alpha' },
        _meta: { sshApproval: { decisionTicket: 'tk-job-1' } },
      },
    },
  });

  assert.equal(elements.get('status').getAttribute('data-state'), 'pending');
  assert.equal(elements.get('controls').queryAll(n => n.tagName === 'BUTTON').length, 2);

  assert.doesNotThrow(() => {
    onMessage({
      source: parentWin,
      data: {
        jsonrpc: '2.0',
        method: 'ui/notifications/tool-result',
        params: { structuredContent: { state: 'completed' } },
      },
    });
  });

  assert.equal(elements.get('status').getAttribute('data-state'), 'pending');
  const dds = elements.get('details').queryAll(n => n.tagName === 'DD').map(n => n.textContent);
  assert.equal(dds[0], 'job-1');
  const buttons = elements.get('controls').queryAll(n => n.tagName === 'BUTTON').map(n => n.textContent);
  assert.deepEqual(buttons, ['Approve', 'Deny']);

  await assert.doesNotReject(() => elements.get('lang-toggle').trigger('click'));
  const buttonsKo = elements.get('controls').queryAll(n => n.tagName === 'BUTTON').map(n => n.textContent);
  assert.deepEqual(buttonsKo, ['승인', '거부']);
}));

test('card.html disables output format select while busy and preserves output buffer until idle', veridgerCase('SSH_PORTAL-TC-UI-0162', async () => {
  const { onMessage, parentWin, parentMessages, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-fmt', kind: 'command', state: 'completed', target: 'alpha', result: { structuredContent: { output: { id: 'out-fmt' } } } },
        _meta: { sshApproval: { outputTicket: 'tk-fmt' } },
      },
    },
  });

  const readBtn = elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Read Output')[0];
  const readPromise = readBtn.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  const outReq = parentMessages.find(m => m.msg?.params?.name === 'ui-read-command-output');
  assert.ok(outReq);

  const busySelect = elements.get('output-panel').queryAll(n => n.tagName === 'SELECT')[0];
  assert.equal(busySelect.disabled, true, 'formatSelect must be disabled while busy');
  busySelect.value = 'json';
  await busySelect.trigger('change');
  assert.equal(busySelect.value, 'text', 'formatSelect must ignore changes while busy');

  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      id: outReq.msg.id,
      result: { structuredContent: { eof: true, nextOffset: 5 }, _meta: { sshOutput: { text: 'hello' } } },
    },
  });
  await readPromise;
  await new Promise(r => setTimeout(r, 15));
  const idleSelect = elements.get('output-panel').queryAll(n => n.tagName === 'SELECT')[0];
  assert.equal(idleSelect.disabled, false, 'formatSelect must re-enable after RPC finishes');
  assert.equal(elements.get('output-panel').queryAll(n => n.tagName === 'PRE')[0].textContent, 'hello');
}));

test('card.html preserves upload file input DOM node and selected files across language toggle and resets on transfer switch', veridgerCase('SSH_PORTAL-TC-UI-0163', async () => {
  const { onMessage, parentWin, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/keep.bin', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-keep-1' } },
      },
    },
  });

  const inputBefore = elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  const chosenFile = { name: 'keep.bin', size: 12, async arrayBuffer() { return new ArrayBuffer(12); } };
  inputBefore.files = [chosenFile];

  await elements.get('lang-toggle').trigger('click');
  const inputAfterLang = elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  assert.equal(inputAfterLang, inputBefore, 'file input DOM node must persist across language toggle');
  assert.equal(inputAfterLang.files[0], chosenFile, 'selected file must persist across language toggle');

  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'beta', remotePath: '/tmp/other.bin', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-keep-2' } },
      },
    },
  });
  const inputAfterSwitch = elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  assert.notEqual(inputAfterSwitch, inputBefore, 'switching transfers must create a fresh file input node');
}));

test('card.html surfaces localized error when ui-upload-begin omits transferId or uploadTicket', veridgerCase('SSH_PORTAL-TC-UI-0164', async () => {
  const { onMessage, parentWin, parentMessages, elements } = harness();
  onMessage({
    source: parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/bad-begin.txt', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-bad-begin' } },
      },
    },
  });
  const fileInput = elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  const uploadBtn = elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0];
  fileInput.files = [{ name: 'bad.txt', size: 0, async arrayBuffer() { return new ArrayBuffer(0); } }];

  const uploadPromise = uploadBtn.trigger('click');
  const answered = new Set();
  const deadline = Date.now() + 5000;
  while (Date.now() < deadline) {
    await new Promise(r => setTimeout(r, 5));
    const pendingCall = parentMessages.at(-1)?.msg;
    if (!pendingCall || pendingCall.method !== 'tools/call' || answered.has(pendingCall.id)) continue;
    answered.add(pendingCall.id);
    if (pendingCall.params.name === 'show-file-transfer') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: { uiEnabled: true }, _meta: { sshApproval: { bootstrapTicket: 'boot-2' } } } } });
    } else if (pendingCall.params.name === 'ui-upload-begin') {
      onMessage({ source: parentWin, data: { jsonrpc: '2.0', id: pendingCall.id, result: { structuredContent: {}, _meta: {} } } });
      break;
    }
  }
  await uploadPromise;
  const errDeadline = Date.now() + 2000;
  while (!elements.get('message').className.includes('error') && Date.now() < errDeadline) {
    await new Promise(r => setTimeout(r, 5));
  }
  assert.equal(elements.get('message').hidden, false);
  assert.match(elements.get('message').className, /error/);
  assert.equal(elements.get('message').textContent, 'Upload initialization response was incomplete.');
}));

test('card.html clears active poll interval on pagehide and pins non-opaque parent origin', veridgerCase('SSH_PORTAL-TC-UI-0165', () => {
  const { onMessage, onPageHide, parentWin, parentMessages, elements, intervals, getClearIntervalCalls } = harness();
  const initReq = parentMessages.find(m => m.msg?.method === 'ui/initialize');
  assert.equal(initReq.origin, '*');

  onMessage({
    source: parentWin,
    origin: 'https://host.example',
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-pin', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } },
    },
  });
  assert.equal(intervals.size, 1);

  // Spoofed origin after pinning must be ignored
  onMessage({
    source: parentWin,
    origin: 'https://evil.example',
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { probe: 'spoof-origin', uiEnabled: false } },
    },
  });
  assert.equal(elements.get('status').getAttribute('data-state'), 'running');

  onPageHide();
  assert.equal(intervals.size, 0, 'pagehide must clear active poll timer');
  assert.ok(getClearIntervalCalls() >= 1);
}));

test('card.html rejects pending RPC cleanly on pagehide without leaving buttons disabled, unifies elevate/overwrite transfer switch, guards null maxBytes, separates light/dark --focus, and detaches listeners on dispose', veridgerCase('SSH_PORTAL-TC-UI-0166', async () => {
  // 1. Light and dark focus ring tokens remain distinct and both dark blocks agree
  const lightVars = parseCssCustomProps(html.match(/:root\s*\{([^}]+)}/)[1]);
  const darkMediaVars = parseCssCustomProps(html.match(/:root:not\(\[data-theme="light"]\)\s*\{([^}]+)}/)[1]);
  const darkAttrVars = parseCssCustomProps(html.match(/:root\[data-theme="dark"]\s*\{([^}]+)}/)[1]);
  assert.equal(darkMediaVars.get('--focus'), darkAttrVars.get('--focus'), 'both dark mode blocks must define the same --focus token');
  assert.notEqual(lightVars.get('--focus'), darkMediaVars.get('--focus'), 'light and dark --focus tokens must be tuned separately');

  // 2. pagehide rejects in-flight RPC promise directly with err.cancelled === true and re-enables button cleanly without flashing an error banner
  const h = harness();
  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: { id: 'job-bfcache', kind: 'command', state: 'pending', target: 'alpha' },
        _meta: { sshApproval: { decisionTicket: 'tk-bf' } },
      },
    },
  });
  const approveBtn = h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  const clickPromise = approveBtn.trigger('click');
  const busyApproveBtn = h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  assert.equal(busyApproveBtn.disabled, true);
  assert.equal(busyApproveBtn.getAttribute('disabled'), 'disabled');
  const pendingRpcPromises = h.getPendingRpcPromises();
  assert.ok(pendingRpcPromises.length >= 1, 'Expected at least one pending RPC promise before pagehide');
  const rpcSettleChecks = pendingRpcPromises.map(p =>
    Promise.race([
      p.then(
        () => ({ status: 'resolved' }),
        err => ({ status: 'rejected', cancelled: err?.cancelled === true })
      ),
      new Promise(resolve => setTimeout(() => resolve({ status: 'timeout' }), 100)),
    ])
  );
  h.onPageHide();
  const rpcResults = await Promise.all(rpcSettleChecks);
  assert.ok(
    rpcResults.every(r => r.status === 'rejected' && r.cancelled === true),
    `clearPendingRpc() must reject every pending RPC promise with cancelled=true, got ${JSON.stringify(rpcResults)}`
  );
  await clickPromise;
  await new Promise(r => setTimeout(r, 10));
  const afterHideBtn = h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Approve')[0];
  assert.equal(afterHideBtn.disabled, false, 'bfcache pagehide must never leave action button permanently disabled');
  assert.equal(afterHideBtn.getAttribute('disabled'), undefined);
  assert.equal(h.elements.get('message').hidden, true, 'pagehide cancellation must not flash an error banner');

  // 3. elevate/overwrite change matches transferKeyOf and triggers full context switch (clearing banner/input consistently)
  const tr = harness();
  tr.onMessage({
    source: tr.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/same.bin', elevate: false, overwrite: false },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-sw-1' } },
      },
    },
  });
  tr.onMessage({
    source: tr.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { isError: true, content: [{ type: 'text', text: 'stale-error' }] },
    },
  });
  assert.equal(tr.elements.get('message').hidden, false);
  const input1 = tr.elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  const keptFile = { name: 'same.bin', size: 4, async arrayBuffer() { return new ArrayBuffer(4); } };
  input1.files = [keptFile];
  // Identical transfer preserves input + file
  tr.onMessage({
    source: tr.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/same.bin', elevate: false, overwrite: false },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-sw-1b' } },
      },
    },
  });
  const inputSame = tr.elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  assert.equal(inputSame, input1);
  assert.equal(inputSame.files[0], keptFile);
  assert.equal(tr.elements.get('message').hidden, false);
  // Changing elevate triggers context switch: new file input AND banner cleared
  tr.onMessage({
    source: tr.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/same.bin', elevate: true, overwrite: false },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-sw-2' } },
      },
    },
  });
  const inputElevate = tr.elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  assert.notEqual(inputElevate, input1, 'elevate change must perform a full transfer context switch');
  assert.equal(tr.elements.get('message').hidden, false, 'resetting a selected file on transfer switch must show neutral guidance');
  assert.doesNotMatch(tr.elements.get('message').className, /error/, 'file reset notice must not use error styling');
  assert.equal(tr.elements.get('message').textContent, 'Transfer options changed; please select the file again.');
  // Changing overwrite with no file selected clears the banner silently
  tr.onMessage({
    source: tr.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/same.bin', elevate: true, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-sw-3' } },
      },
    },
  });
  const inputOverwrite = tr.elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  assert.notEqual(inputOverwrite, inputElevate, 'overwrite change must perform a full transfer context switch');
  assert.equal(tr.elements.get('message').hidden, true, 'transfer switch without a selected file must leave banner hidden');

  // 4. Null/missing maxBytes fails closed before calling upload tools
  const nullMax = harness();
  nullMax.onMessage({
    source: nullMax.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: null,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/null-max.bin', elevate: false, overwrite: false },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-null' } },
      },
    },
  });
  const nmInput = nullMax.elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  const nmBtn = nullMax.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0];
  nmInput.files = [{ name: 'nm.bin', size: 1, async arrayBuffer() { return new ArrayBuffer(1); } }];
  await nmBtn.trigger('click');
  assert.equal(nullMax.elements.get('message').hidden, false);
  assert.match(nullMax.elements.get('message').className, /error/);
  assert.equal(nullMax.parentMessages.some(m => m.msg?.method === 'tools/call'), false);

  // 5. dispose() removes message, pagehide, and pageshow listeners
  assert.deepEqual(nullMax.getListenerCounts(), { message: 1, pagehide: 1, pageshow: 1 });
  nullMax.dispose();
  assert.deepEqual(nullMax.getListenerCounts(), { message: 0, pagehide: 0, pageshow: 0 });
}));

test('card.html resumes active job polling on bfcache pageshow(persisted=true) and ignores non-persisted or terminal jobs', veridgerCase('SSH_PORTAL-TC-UI-0167', async () => {
  const h = harness();
  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-resume', kind: 'command', state: 'running', target: 'alpha' }, _meta: { sshApproval: {} } },
    },
  });
  assert.equal(h.intervals.size, 1);

  h.onPageHide();
  assert.equal(h.intervals.size, 0, 'pagehide must stop polling');

  h.onPageShow({ persisted: false });
  assert.equal(h.intervals.size, 0, 'non-persisted pageshow must not restart polling');

  h.onPageShow({ persisted: true });
  assert.equal(h.intervals.size, 1, 'persisted pageshow must resume polling for active job');
  const resumedTick = [...h.intervals.values()][0];
  const tickPromise = resumedTick();
  const pollCall = h.parentMessages.find(m => m.msg?.params?.name === 'show-approval');
  assert.ok(pollCall, 'resumed poll tick must call show-approval');
  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      id: pollCall.msg.id,
      result: { structuredContent: { id: 'job-resume', kind: 'command', state: 'completed', target: 'alpha' }, _meta: { sshApproval: {} } },
    },
  });
  await tickPromise;
  assert.equal(h.intervals.size, 0, 'completed job must stop polling');

  h.onPageHide();
  h.onPageShow({ persisted: true });
  assert.equal(h.intervals.size, 0, 'persisted pageshow must not poll completed jobs');
  h.dispose();
}));

test('card.html increments contextSeq on pagehide so late arrayBuffer resolution cannot start stale upload or unlock a new upload', veridgerCase('SSH_PORTAL-TC-UI-0168', async () => {
  const h = harness();
  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: {
        structuredContent: {
          uiEnabled: true,
          maxBytes: 1024,
          transfer: { direction: 'upload', target: 'alpha', remotePath: '/tmp/race.bin', elevate: false, overwrite: true },
        },
        _meta: { sshApproval: { bootstrapTicket: 'boot-race' } },
      },
    },
  });

  const deferreds = [];
  const fileInput = h.elements.get('controls').queryAll(n => n.tagName === 'INPUT' && n.getAttribute('type') === 'file')[0];
  fileInput.files = [{
    name: 'race.bin',
    size: 4,
    arrayBuffer() {
      return new Promise(resolve => {
        deferreds.push(() => resolve(new ArrayBuffer(4)));
      });
    },
  }];

  const uploadBtn1 = h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0];
  const uploadPromise1 = uploadBtn1.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  assert.equal(deferreds.length, 1);
  assert.equal(h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0].disabled, true);
  assert.equal(h.elements.get('controls').queryAll(n => n.className === 'progress-bar')[0].hidden, false);

  h.onPageHide();
  const uploadBtnAfterHide = h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0];
  assert.equal(uploadBtnAfterHide.disabled, false, 'pagehide must re-enable upload button');
  assert.equal(h.elements.get('controls').queryAll(n => n.className === 'progress-bar')[0].hidden, true, 'pagehide must reset upload progress visibility');
  assert.equal(h.elements.get('controls').queryAll(n => n.className === 'progress-fill')[0].style.width, '0%');

  const uploadPromise2 = uploadBtnAfterHide.trigger('click');
  await new Promise(r => setTimeout(r, 10));
  assert.equal(deferreds.length, 2);

  // First (stale) arrayBuffer resolves while second upload is still awaiting its own arrayBuffer
  deferreds[0]();
  await uploadPromise1;
  await new Promise(r => setTimeout(r, 20));
  assert.equal(
    h.parentMessages.some(m => m.msg?.params?.name === 'show-file-transfer' || m.msg?.params?.name === 'ui-upload-begin'),
    false,
    'cancelled pre-pagehide upload must never dispatch show-file-transfer or ui-upload-begin'
  );
  assert.equal(
    h.elements.get('controls').queryAll(n => n.tagName === 'BUTTON' && n.textContent === 'Upload File')[0].disabled,
    true,
    'stale upload completion must not unlock an active second upload'
  );
  assert.equal(
    h.elements.get('controls').queryAll(n => n.className === 'progress-bar')[0].hidden,
    false,
    'stale upload finally block must not hide progress for an active second upload'
  );

  // Cleanly cancel the second upload via dispose() and resolve deferred[1]
  h.dispose();
  deferreds[1]();
  await uploadPromise2;
}));

test('card.html supports ko-to-en host locale switching, stops polling on isError, and meets WCAG 1.4.11 border contrast', veridgerCase('SSH_PORTAL-TC-UI-0261', async () => {
  const h = harness();
  h.onMessage({
    source: h.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/host-context-changed', params: { locale: 'ko-KR' } },
  });
  assert.equal(h.doc.documentElement.lang, 'ko');
  h.onMessage({
    source: h.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/host-context-changed', params: { locale: 'en-US' } },
  });
  assert.equal(h.doc.documentElement.lang, 'en');

  // Polling must stop when show-approval returns isError: true
  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-err-poll', kind: 'command', state: 'pending', target: 'alpha' }, _meta: { sshApproval: {} } },
    },
  });
  assert.equal(h.intervals.size, 1);
  const pollTick = [...h.intervals.values()][0];
  const tickP = pollTick();
  const pollCall = h.parentMessages.at(-1);
  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      id: pollCall.msg.id,
      result: { isError: true, content: [{ type: 'text', text: 'poll failed' }] },
    },
  });
  await tickP;
  assert.equal(h.intervals.size, 0, 'polling must stop when tool response has isError=true');
  h.dispose();

  // WCAG 2.2 SC 1.4.11 non-text border contrast >= 3.0:1 for light & dark --line tokens
  const lum = hex => {
    const rgb = [1, 3, 5].map(i => Number.parseInt(hex.slice(i, i + 2), 16) / 255)
      .map(c => (c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4));
    return 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
  };
  const ratio = (a, b) => {
    const [hi, lo] = [lum(a), lum(b)].sort((x, y) => y - x);
    return (hi + 0.05) / (lo + 0.05);
  };
  const cardHtml = fs.readFileSync(new URL('../../main/resources/mcp/card.html', import.meta.url), 'utf8');
  assert.match(cardHtml, /--color-border-primary:\s*#78889c/);
  assert.match(cardHtml, /--color-border-primary:\s*#637694/);
  assert.ok(ratio('#78889c', '#ffffff') >= 3.0);
  assert.ok(ratio('#78889c', '#f6f8fc') >= 3.0);
  assert.ok(ratio('#637694', '#141b26') >= 3.0);
  assert.ok(ratio('#637694', '#1c2536') >= 3.0);
}));

test('card.html ui/initialize handshake applies host theme/locale, sends initialized notification, and renders', veridgerCase('SSH_PORTAL-TC-UI-0264', async () => {
  const h = harness();
  const initReq = h.parentMessages.find(m => m.msg?.method === 'ui/initialize');
  assert.ok(initReq, 'card must send ui/initialize on mount inside iframe');

  h.onMessage({
    source: h.parentWin,
    data: {
      jsonrpc: '2.0',
      id: initReq.msg.id,
      result: { hostContext: { theme: 'dark', locale: 'ko-KR' } },
    },
  });
  await new Promise(r => setTimeout(r, 15));

  assert.equal(h.warnings.length, 0, `unexpected ui/initialize warning: ${JSON.stringify(h.warnings)}`);
  assert.equal(h.doc.documentElement.lang, 'ko');
  const initialized = h.parentMessages.find(m => m.msg?.method === 'ui/notifications/initialized');
  assert.ok(initialized, 'ui/notifications/initialized must be sent after ui/initialize');
  assert.equal(h.elements.get('title').textContent, 'SSH 승인 및 요청 상세');
  h.dispose();
}));

test('card.html ignores late ui/initialize reply after dispose() and after host-context-changed', veridgerCase('SSH_PORTAL-TC-UI-0265', async () => {
  // 1. Late ui/initialize after dispose() is ignored
  const hDisposed = harness();
  const initReq1 = hDisposed.parentMessages.find(m => m.msg?.method === 'ui/initialize');
  assert.ok(initReq1);
  hDisposed.dispose();
  hDisposed.onMessage({
    source: hDisposed.parentWin,
    data: {
      jsonrpc: '2.0',
      id: initReq1.msg.id,
      result: { hostContext: { theme: 'dark', locale: 'ko-KR' } },
    },
  });
  await new Promise(r => setTimeout(r, 15));
  assert.equal(hDisposed.doc.documentElement.lang, 'en');
  assert.equal(hDisposed.parentMessages.some(m => m.msg?.method === 'ui/notifications/initialized'), false);
  assert.equal(hDisposed.warnings.length, 0);

  // 2. Late ui/initialize after host-context-changed must not overwrite newer host context
  const hRaced = harness();
  const initReq2 = hRaced.parentMessages.find(m => m.msg?.method === 'ui/initialize');
  assert.ok(initReq2);
  hRaced.onMessage({
    source: hRaced.parentWin,
    data: { jsonrpc: '2.0', method: 'ui/notifications/host-context-changed', params: { locale: 'ko-KR' } },
  });
  assert.equal(hRaced.doc.documentElement.lang, 'ko');
  hRaced.onMessage({
    source: hRaced.parentWin,
    data: {
      jsonrpc: '2.0',
      id: initReq2.msg.id,
      result: { hostContext: { theme: 'light', locale: 'en-US' } },
    },
  });
  await new Promise(r => setTimeout(r, 15));
  assert.equal(hRaced.doc.documentElement.lang, 'ko', 'stale ui/initialize must not overwrite newer host-context-changed locale');
  assert.equal(hRaced.parentMessages.some(m => m.msg?.method === 'ui/notifications/initialized'), false);
  assert.equal(hRaced.warnings.length, 0);
  hRaced.dispose();

  // 3. tool-result arriving before ui/initialize resolves must NOT suppress initial hostContext or ui/notifications/initialized
  const hEarlyToolResult = harness();
  const initReq3 = hEarlyToolResult.parentMessages.find(m => m.msg?.method === 'ui/initialize');
  assert.ok(initReq3);
  hEarlyToolResult.onMessage({
    source: hEarlyToolResult.parentWin,
    data: {
      jsonrpc: '2.0',
      method: 'ui/notifications/tool-result',
      params: { structuredContent: { id: 'job-early', kind: 'command', state: 'pending', target: 'alpha' } },
    },
  });
  hEarlyToolResult.onMessage({
    source: hEarlyToolResult.parentWin,
    data: {
      jsonrpc: '2.0',
      id: initReq3.msg.id,
      result: { hostContext: { theme: 'dark', locale: 'ko-KR' } },
    },
  });
  await new Promise(r => setTimeout(r, 15));
  assert.equal(hEarlyToolResult.doc.documentElement.lang, 'ko', 'ui/initialize must still apply hostContext after early tool-result');
  assert.equal(hEarlyToolResult.parentMessages.some(m => m.msg?.method === 'ui/notifications/initialized'), true);
  assert.equal(hEarlyToolResult.warnings.length, 0);
  hEarlyToolResult.dispose();
}));

test('card.html button.danger and styles.css .btn.danger:hover/.tab-btn meet WCAG 2.2 light/dark contrast targets', veridgerCase('SSH_PORTAL-TC-UI-0266', () => {
  const mixSrgb = (fgHex, pct, bgHex) => {
    const parse = h => [1, 3, 5].map(i => Number.parseInt(h.slice(i, i + 2), 16));
    const fg = parse(fgHex);
    const bg = parse(bgHex);
    return '#' + [0, 1, 2].map(i => Math.round(fg[i] * pct + bg[i] * (1 - pct)).toString(16).padStart(2, '0')).join('');
  };
  const cardDangerMatch = html.match(/button\.danger\s*\{([^}]+)}/);
  assert.ok(cardDangerMatch);
  assert.match(cardDangerMatch[1], /border-color:\s*var\(--red\)\s*;/);
  assert.ok(contrastRatio('#bd2d42', '#ffffff') >= 3.0, 'card light button.danger border vs surface >= 3.0');
  assert.ok(contrastRatio('#ff96a4', '#141b26') >= 3.0, 'card dark button.danger border vs surface >= 3.0');

  const stylesCss = fs.readFileSync(path.resolve(currentDir, '../../main/resources/static/assets/styles.css'), 'utf8');
  const hoverMatch = stylesCss.match(/\.btn\.danger:hover:not\(:disabled\)\s*\{([^}]+)}/);
  assert.ok(hoverMatch);
  const pctMatch = hoverMatch[1].match(/color-mix\(in srgb,\s*var\(--red\)\s+(\d+(?:\.\d+)?)%,\s*var\(--red-bg\)\)/);
  assert.ok(pctMatch, 'expected color-mix rule for .btn.danger:hover:not(:disabled)');
  const pct = Number(pctMatch[1]) / 100;
  assert.ok(contrastRatio('#be123c', mixSrgb('#be123c', pct, '#fff1f2')) >= 4.5, 'admin light .btn.danger:hover text contrast >= 4.5');
  assert.ok(contrastRatio('#fb7185', mixSrgb('#fb7185', pct, '#381822')) >= 4.5, 'admin dark .btn.danger:hover text contrast >= 4.5');

  const tabMatch = stylesCss.match(/\.tab-btn\s*\{([^}]+)}/);
  assert.ok(tabMatch);
  assert.match(tabMatch[1], /border:\s*1px solid var\(--line-strong\)\s*;/);
}));
