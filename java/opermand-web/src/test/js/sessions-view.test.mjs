import assert from 'node:assert/strict';
import test from 'node:test';

class FakeElement {
  constructor(tag) {
    this.tagName = tag.toUpperCase();
    this.children = [];
    this.attributes = new Map();
    this.dataset = {};
    this.disabled = false;
    this.hidden = false;
    this.isConnected = true;
    this.listeners = new Map();
    this.value = '';
    this.textContent = '';
    this.className = '';
    this.href = '';
    this.type = '';
    this.focused = false;
  }

  setAttribute(k, v) {
    this.attributes.set(k, String(v));
    if (k === 'id') this.id = String(v);
    if (k === 'value') this.value = String(v);
    if (k === 'href') this.href = String(v);
    if (k === 'type') this.type = String(v);
    if (k === 'hidden') this.hidden = true;
  }

  getAttribute(k) {
    return this.attributes.get(k) ?? null;
  }

  removeAttribute(k) {
    this.attributes.delete(k);
  }

  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }

  focus() {
    this.focused = true;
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
  }

  replaceChildren(...nodes) {
    this.children = [...nodes];
  }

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

  findById(id) {
    return this.queryAll(n => n.id === id)[0] ?? null;
  }

  fullText() {
    let out = this.textContent || '';
    for (const ch of this.children) {
      if (ch instanceof FakeElement) {
        out += ' ' + ch.fullText();
      } else if (ch && typeof ch.textContent === 'string') {
        out += ' ' + ch.textContent;
      }
    }
    return out.trim();
  }
}

let currentLang = 'ko';
globalThis.localStorage = {
  getItem: key => (key === 'opermand.lang' ? currentLang : null),
  setItem: () => {},
  removeItem: () => {},
};
globalThis.document = {
  createElement: tag => new FakeElement(tag),
  createTextNode: text => ({ textContent: String(text) }),
  getElementById: () => null,
};

const {
  decomposeTtlMinutes,
  formatAbsoluteDuration,
  formatSessionAuthMode,
  renderSessionsView,
  toTtlMinutes,
} = await import('../../main/resources/static/assets/sessions-view.js');

const flush = () => new Promise(resolve => setTimeout(resolve, 10));

function jsonResponse(obj, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: k => (k.toLowerCase() === 'content-type' ? 'application/json' : null) },
    async json() { return obj; },
    async text() { return JSON.stringify(obj); },
  };
}

test('TTL unit helpers convert and validate boundaries cleanly', () => {
  assert.deepEqual(decomposeTtlMinutes(10080), { value: 7, unit: 'days' });
  assert.deepEqual(decomposeTtlMinutes(120), { value: 2, unit: 'hours' });
  assert.deepEqual(decomposeTtlMinutes(45), { value: 45, unit: 'minutes' });

  assert.equal(toTtlMinutes('15', 'minutes'), 15);
  assert.equal(toTtlMinutes('30', 'days'), 43200);
  assert.equal(toTtlMinutes('1', 'hours'), 60);
  assert.equal(toTtlMinutes('14', 'minutes'), null);
  assert.equal(toTtlMinutes('31', 'days'), null);
  assert.equal(toTtlMinutes('1.5', 'days'), null);
  assert.equal(toTtlMinutes('0', 'hours'), null);
  assert.equal(toTtlMinutes('', 'minutes'), null);
  assert.equal(toTtlMinutes('7', 'weeks'), null);

  assert.equal(formatAbsoluteDuration(10080, 'ko'), '7일');
  assert.equal(formatAbsoluteDuration(90, 'ko'), '1시간 30분');
  assert.equal(formatAbsoluteDuration(1440, 'en'), '1 day');
  assert.equal(formatAbsoluteDuration(10080, 'en'), '7 days');

  assert.equal(formatSessionAuthMode('token', 'ko'), '토큰');
  assert.equal(formatSessionAuthMode('oidc', 'en'), 'OIDC');
  assert.equal(formatSessionAuthMode('', 'en'), '—');
});

test('renderSessionsView renders banner, policy card, 7-column active table, and converts TTL units on save', async () => {
  currentLang = 'ko';
  const posted = [];
  let assignedUrl = null;
  globalThis.location = {
    assign: url => { assignedUrl = url; },
  };

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    const body = opts.body ? JSON.parse(opts.body) : null;
    if (method === 'POST') {
      posted.push({ url, body });
    }
    if (url === '/api/session/policy' && method === 'GET') {
      return jsonResponse({
        ttlMinutes: 10080,
        updatedBy: 'token:owner',
        updatedAt: '2026-12-02T11:17:13Z',
        csrfToken: 'csrf-1',
        activeSessions: [
          {
            familyId: '11111111-1111-4111-8111-111111111111',
            shortId: 'bbc1678c',
            authMode: 'token',
            clientFamily: 'Chrome / Windows',
            createdAt: '2026-12-02T10:22:57Z',
            lastSeenAt: '2026-12-03T01:33:03Z',
            effectiveExpiresAt: '2026-12-03T10:22:57Z',
            current: true,
          },
          {
            familyId: '22222222-2222-4222-8222-222222222222',
            shortId: '3b212252',
            authMode: 'oidc',
            clientFamily: 'Chrome / Android',
            createdAt: '2026-12-02T11:16:54Z',
            lastSeenAt: '2026-12-02T11:16:54Z',
            effectiveExpiresAt: '2026-12-03T11:16:54Z',
            current: false,
          },
        ],
      });
    }
    if (url === '/api/session/policy' && method === 'POST') {
      return jsonResponse({
        ttlMinutes: body.ttlMinutes,
        updatedBy: 'token:owner',
        updatedAt: '2026-12-03T01:40:00Z',
        csrfToken: 'csrf-2',
        activeSessions: [
          {
            familyId: '11111111-1111-4111-8111-111111111111',
            shortId: 'bbc1678c',
            authMode: 'token',
            clientFamily: 'Chrome / Windows',
            createdAt: '2026-12-02T10:22:57Z',
            lastSeenAt: '2026-12-03T01:40:00Z',
            effectiveExpiresAt: '2026-12-03T02:40:00Z',
            current: true,
          },
        ],
      });
    }
    if (url === '/api/session') {
      return jsonResponse({ mode: 'token', authenticated: true, ttlMinutes: 60 });
    }
    if (url === '/api/session/revoke' && method === 'POST') {
      return jsonResponse({ revoked: true, revokedCurrent: false, activeSessions: [] });
    }
    if (url === '/api/session/revoke-all' && method === 'POST') {
      return jsonResponse({ revokedCount: 1, signedOut: true });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderSessionsView(root, { session: { mode: 'token', ttlMinutes: 10080 } });

  const h1 = root.queryAll(n => n.tagName === 'H1')[0];
  assert.equal(h1.textContent, '관리자 세션');
  assert.match(root.findById('session-policy-meta').fullText(), /현재 절대 만료 시간: 7일/);
  assert.match(root.findById('session-policy-meta').fullText(), /마지막 변경: token:owner/);
  assert.equal(root.findById('session-ttl-value').value, '7');
  assert.equal(root.findById('session-ttl-unit').value, 'days');
  assert.equal(root.findById('active-sessions-count').textContent, '활성 세션 2건');

  const headers = root.findById('active-sessions-table').queryAll(n => n.tagName === 'TH').map(th => th.textContent);
  assert.deepEqual(headers, ['세션', '로그인 방식', '클라이언트', '로그인 시각', '마지막 활동', '만료 시각', '동작']);
  assert.match(root.findById('active-sessions-table').fullText(), /bbc1678c/);
  assert.match(root.findById('active-sessions-table').fullText(), /현재 세션/);
  assert.match(root.findById('active-sessions-table').fullText(), /Chrome \/ Windows/);
  assert.match(root.findById('active-sessions-table').fullText(), /Chrome \/ Android/);

  // Reject invalid below-minimum lifetime client-side without calling backend
  const ttlInput = root.findById('session-ttl-value');
  const unitSelect = root.findById('session-ttl-unit');
  const form = root.queryAll(n => n.tagName === 'FORM')[0];
  ttlInput.value = '10';
  unitSelect.value = 'minutes';
  await form.dispatch('submit');
  assert.equal(posted.length, 0);
  assert.match(root.findById('session-feedback').fullText(), /15분에서 30일/);

  // Save valid 2 hours (120 minutes)
  ttlInput.value = '2';
  unitSelect.value = 'hours';
  await form.dispatch('submit');
  await flush();
  assert.deepEqual(posted[0], { url: '/api/session/policy', body: { ttlMinutes: 120 } });
  assert.equal(root.findById('active-sessions-count').textContent, '활성 세션 1건');
  assert.match(root.findById('session-policy-meta').fullText(), /현재 절대 만료 시간: 2시간/);

  // Revoke remaining row
  const rowRevokeBtn = root.findById('active-sessions-table').queryAll(n => n.tagName === 'BUTTON')[0];
  await rowRevokeBtn.click();
  await flush();
  assert.deepEqual(posted[1], {
    url: '/api/session/revoke',
    body: { familyId: '11111111-1111-4111-8111-111111111111' },
  });
  assert.equal(root.findById('active-sessions-count').textContent, '활성 세션 0건');

  // Two-step revoke-all signs out cleanly
  const revokeAllBtn = root.findById('session-revoke-all');
  await revokeAllBtn.click();
  assert.equal(root.findById('session-revoke-all-cancel').hidden, false);
  await revokeAllBtn.click();
  await flush();
  assert.deepEqual(posted[2], { url: '/api/session/revoke-all', body: {} });
  assert.equal(assignedUrl, '/signed-out');
});

test('renderSessionsView retries policy save after step-up reauth on OWNER_REAUTH_REQUIRED', async () => {
  currentLang = 'en';
  let stepUpDone = false;
  const posted = [];

  globalThis.fetch = async (url, opts = {}) => {
    const method = opts.method || 'GET';
    const body = opts.body ? JSON.parse(opts.body) : null;
    if (method === 'POST') posted.push({ url, body });
    if (url === '/api/session/policy' && method === 'GET') {
      return jsonResponse({ ttlMinutes: 1440, activeSessions: [] });
    }
    if (url === '/api/session/policy' && method === 'POST') {
      if (!stepUpDone) {
        return jsonResponse({ code: 'OWNER_REAUTH_REQUIRED', title: 'OWNER_REAUTH_REQUIRED' }, 403);
      }
      return jsonResponse({ ttlMinutes: body.ttlMinutes, activeSessions: [] });
    }
    if (url === '/api/session/reauth' && method === 'POST') {
      stepUpDone = true;
      return jsonResponse({ csrfToken: 'csrf-stepup' });
    }
    if (url === '/api/session') {
      return jsonResponse({ mode: 'token', authenticated: true, ttlMinutes: 10080 });
    }
    throw new Error(`Unexpected fetch: ${method} ${url}`);
  };

  const root = new FakeElement('div');
  await renderSessionsView(root, { session: { mode: 'token', ttlMinutes: 1440 } });

  root.findById('session-ttl-value').value = '7';
  root.findById('session-ttl-unit').value = 'days';
  await root.queryAll(n => n.tagName === 'FORM')[0].dispatch('submit');
  await flush();

  const feedback = root.findById('session-feedback');
  const pwdInput = feedback.queryAll(n => n.tagName === 'INPUT' && n.type === 'password')[0];
  assert.ok(pwdInput);
  pwdInput.value = 'admin-secret';
  await feedback.queryAll(n => n.tagName === 'BUTTON')[0].click();
  await flush();

  assert.deepEqual(posted, [
    { url: '/api/session/policy', body: { ttlMinutes: 10080 } },
    { url: '/api/session/reauth', body: { token: 'admin-secret' } },
    { url: '/api/session/policy', body: { ttlMinutes: 10080 } },
  ]);
  assert.match(root.findById('session-feedback').fullText(), /7 days/);
});
