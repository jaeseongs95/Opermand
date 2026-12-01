import { getLang } from './i18n.js';

const state = {
  csrfToken: null,
};

export function setCsrfToken(token) {
  state.csrfToken = token || null;
}

export function getCsrfToken() {
  return state.csrfToken;
}

export async function apiRequest(path, { method = 'GET', body = undefined, headers = {} } = {}) {
  const upperMethod = method.toUpperCase();
  const reqHeaders = { ...headers };
  if (!reqHeaders['Accept-Language']) {
    reqHeaders['Accept-Language'] = getLang() === 'ko' ? 'ko-KR,ko;q=0.9,en;q=0.8' : 'en-US,en;q=0.9';
  }
  const isMutation = !['GET', 'HEAD', 'OPTIONS'].includes(upperMethod);

  if (isMutation && state.csrfToken && !reqHeaders['X-CSRF-TOKEN']) {
    reqHeaders['X-CSRF-TOKEN'] = state.csrfToken;
  }

  let payload = body;
  if (body !== undefined && typeof body !== 'string' && !(body instanceof URLSearchParams)) {
    if (!reqHeaders['Content-Type']) {
      reqHeaders['Content-Type'] = 'application/json';
    }
    payload = JSON.stringify(body);
  }

  const response = await fetch(path, {
    method: upperMethod,
    credentials: 'same-origin',
    headers: reqHeaders,
    body: payload,
  });

  const contentType = response.headers.get('content-type') || '';
  const isJson = contentType.includes('json');
  const parsed = isJson ? await response.json().catch(() => null) : await response.text().catch(() => '');

  if (!response.ok) {
    const code = parsed?.code || parsed?.title || `HTTP_${response.status}`;
    const detail = parsed?.detail || parsed?.message || '';
    const err = new Error(detail ? `${code}: ${detail}` : code);
    err.status = response.status;
    err.code = code;
    err.payload = parsed;
    throw err;
  }

  return parsed;
}

export async function probeSession() {
  const session = await apiRequest('/api/session');
  setCsrfToken(session?.csrfToken ?? null);
  return session;
}

export async function submitTokenLogin(token) {
  const body = new URLSearchParams({ token });
  const response = await fetch('/login/token', {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body,
    redirect: 'manual',
  });
  if (response.type === 'opaqueredirect' || (response.status >= 300 && response.status < 400) || response.ok) {
    return { ok: true };
  }
  const problem = await response.json().catch(() => null);
  const code = problem?.code || `HTTP_${response.status}`;
  const err = new Error(code);
  err.status = response.status;
  err.code = code;
  throw err;
}

export async function signOut() {
  const headers = {};
  if (state.csrfToken) {
    headers['X-CSRF-TOKEN'] = state.csrfToken;
  }
  const response = await fetch('/logout', {
    method: 'POST',
    credentials: 'same-origin',
    headers,
    redirect: 'manual',
  });
  setCsrfToken(null);
  return response;
}
