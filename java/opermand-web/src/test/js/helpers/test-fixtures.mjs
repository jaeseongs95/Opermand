import assert from 'node:assert/strict';
import { FakeElement } from './fake-dom.mjs';

export function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

/**
 * Verifies that a view propagates the route AbortSignal to fetch and suppresses abort error alerts.
 * @param {string} label
 * @param {(root: FakeElement, options: { registerCleanup: () => void, isStale: () => boolean, signal: AbortSignal }) => Promise<any>} renderFn
 */
export async function assertAbortsOnRouteLeave(label, renderFn) {
  /** @type {AbortSignal | null | undefined} */
  let capturedSignal = null;
  const routeController = new AbortController();
  globalThis.fetch = async (_url, opts = {}) => {
    capturedSignal = opts.signal;
    return new Promise((_, reject) => {
      opts.signal.addEventListener('abort', () => {
        const err = new Error('aborted');
        err.name = 'AbortError';
        reject(err);
      });
    });
  };
  const root = new FakeElement('div');
  const pending = renderFn(root, {
    registerCleanup: () => {},
    isStale: () => routeController.signal.aborted,
    signal: routeController.signal,
  });
  await new Promise(r => setTimeout(r, 5));
  assert.ok(capturedSignal && !capturedSignal.aborted, `Expected active signal for ${label}`);
  routeController.abort();
  await pending;
  assert.equal(capturedSignal.aborted, true, `Expected aborted signal on route leave for ${label}`);
  assert.equal(root.queryAll(n => n.getAttribute('role') === 'alert').length, 0, `No error alert after abort in ${label}`);
}
