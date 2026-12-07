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

export async function apiRequest(path, { method = 'GET', body = undefined, headers = {}, _retriedCsrf = false } = {}) {
  const upperMethod = method.toUpperCase();
  const reqHeaders = { ...headers };
  if (!reqHeaders['Accept-Language']) {
    reqHeaders['Accept-Language'] = getLang() === 'ko' ? 'ko-KR,ko;q=0.9,en;q=0.8' : 'en-US,en;q=0.9';
  }
  const isMutation = !['GET', 'HEAD', 'OPTIONS'].includes(upperMethod);

  const sentCsrf = reqHeaders['X-CSRF-TOKEN'] || state.csrfToken || null;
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
    if (isMutation && !_retriedCsrf && response.status === 403 && code === 'CSRF_REJECTED') {
      const refreshed = await probeSession().catch(() => null);
      if (refreshed?.authenticated && refreshed?.csrfToken && refreshed.csrfToken !== sentCsrf) {
        const retryHeaders = { ...headers, 'X-CSRF-TOKEN': refreshed.csrfToken };
        return apiRequest(path, { method: upperMethod, body, headers: retryHeaders, _retriedCsrf: true });
      }
      if (refreshed && refreshed.authenticated === false) {
        const unauthErr = new Error('UNAUTHENTICATED');
        unauthErr.status = 401;
        unauthErr.code = 'UNAUTHENTICATED';
        unauthErr.payload = refreshed;
        throw unauthErr;
      }
    }
    const detail = parsed?.detail || parsed?.message || '';
    const err = new Error(detail ? `${code}: ${detail}` : code);
    err.status = response.status;
    err.code = code;
    err.payload = parsed;
    throw err;
  }

  if (typeof path === 'string' && path.startsWith('/api/') && contentType.toLowerCase().includes('text/html')) {
    const reloadErr = new Error('SESSION_RELOAD_REQUIRED');
    reloadErr.status = 401;
    reloadErr.code = 'SESSION_RELOAD_REQUIRED';
    throw reloadErr;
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
