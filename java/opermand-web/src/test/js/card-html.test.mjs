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
  const makeEl = () => {
    const attrs = {};
    return {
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
      addEventListener() {},
      setAttribute(k, v) {
        attrs[k] = String(v);
      },
      getAttribute(k) {
        return attrs[k];
      },
      removeAttribute(k) {
        delete attrs[k];
      },
      closest: () => null
    };
  };
  const elements = new Map();
  const context = vm.createContext({
    window: fakeWindow,
    parent: parentWin,
    document: {
      documentElement: { setAttribute() {}, lang: 'en' },
      getElementById: id => {
        if (!elements.has(id)) elements.set(id, makeEl());
        return elements.get(id);
      },
      createElement: () => makeEl(),
      createTextNode: text => ({ text })
    },
    navigator: { language: 'en-US' },
    URLSearchParams,
    setTimeout: () => 1,
    clearTimeout: () => {},
    setInterval: () => 1,
    clearInterval: () => {},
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
  return { onMessage, parentWin, parentMessages, elements };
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
