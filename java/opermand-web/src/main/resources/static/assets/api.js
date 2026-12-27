import {
  OPERATION_KIND,
  OPERATION_STATE,
  RECONCILIATION_OUTCOME,
  UI_LOCALE,
  UI_STATUS_STATE,
  getLang,
} from './i18n.js';

export {
  OPERATION_KIND,
  OPERATION_STATE,
  RECONCILIATION_OUTCOME,
  UI_STATUS_STATE,
};

export const API_ERROR_CODE = Object.freeze({
  OWNER_REAUTH_REQUIRED: 'OWNER_REAUTH_REQUIRED',
  SESSION_RELOAD_REQUIRED: 'SESSION_RELOAD_REQUIRED',
  CSRF_REJECTED: 'CSRF_REJECTED',
  UNAUTHENTICATED: 'UNAUTHENTICATED',
  OAUTH_CONSENT_CHANGED: 'OAUTH_CONSENT_CHANGED',
  OAUTH_FORCED_OFF: 'OAUTH_FORCED_OFF',
  OAUTH_URLS_LOCKED: 'OAUTH_URLS_LOCKED',
  OAUTH_INVALID_URL: 'OAUTH_INVALID_URL',
  OAUTH_KEY_RING_UNAVAILABLE: 'OAUTH_KEY_RING_UNAVAILABLE',
  OAUTH_SETTINGS_NOT_SAVED: 'OAUTH_SETTINGS_NOT_SAVED',
  RESTART_BUSY: 'RESTART_BUSY',
});

export const DESKTOP_ADMIN_ACTION = Object.freeze({
  OPEN: 'open',
  STATUS: 'status',
  OBSERVE: 'observe',
  INPUT: 'input',
  AUTHENTICATE: 'authenticate',
  CLOSE: 'close',
});

export const DESKTOP_INPUT_ACTION = Object.freeze({
  KEY: 'key',
  POINTER: 'pointer',
  TEXT: 'text',
});

export const DESKTOP_ERROR_CODE = Object.freeze({
  DESKTOP_EXPIRED: 'DESKTOP_EXPIRED',
  DESKTOP_CLOSED: 'DESKTOP_CLOSED',
  DESKTOP_STALE_LEASE: 'DESKTOP_STALE_LEASE',
  DESKTOP_NOT_FOUND: 'DESKTOP_NOT_FOUND',
  DESKTOP_TRANSPORT_CLOSED: 'DESKTOP_TRANSPORT_CLOSED',
});

export const SOURCE_CONTRACT = Object.freeze({
  NONE: 'none',
  PYTHON_SOURCE_V1: 'python-source-v1',
});

export const OUTPUT_FORMAT = Object.freeze({
  TEXT: 'text',
  JSON: 'json',
});

export const TARGET_OS = Object.freeze({
  LINUX: 'linux',
  WINDOWS: 'windows',
});

export const PROFILE_MODE = Object.freeze({
  DIRECT: 'direct',
  EXISTING: 'existing',
});

export const AUTH_METHOD = Object.freeze({
  KEY: 'key',
  PASSWORD: 'password',
  AGENT: 'agent',
  KEYCHAIN: 'keychain',
});

export const SECRET_UPDATE_ACTION = Object.freeze({
  KEEP: 'keep',
  REPLACE: 'replace',
  CLEAR: 'clear',
});

export const RELEASE_CHECK_STATUS = Object.freeze({
  UNAVAILABLE: 'unavailable',
  UP_TO_DATE: 'up_to_date',
  UPDATE_AVAILABLE: 'update_available',
});

export const OAUTH_CONTROL_MODE = Object.freeze({
  ON: 'ON',
  PAUSED: 'PAUSED',
  OFF: 'OFF',
  MIXED: 'MIXED',
});

export const OAUTH_KEY_STATE = Object.freeze({
  ACTIVE: 'ACTIVE',
  VERIFY_ONLY: 'VERIFY_ONLY',
  RETIRED: 'RETIRED',
});

export const DECISION_ACTION = Object.freeze({
  APPROVE: 'approve',
  DENY: 'deny',
});

const state = {
  csrfToken: null,
  sessionSeq: 0,
  inFlightProbe: null,
  inFlightProbeSeq: -1,
};

export function setCsrfToken(token) {
  state.csrfToken = token || null;
}

export function getCsrfToken() {
  return state.csrfToken;
}

export function getSessionSeq() {
  return state.sessionSeq;
}

export function invalidateSessionState() {
  state.sessionSeq += 1;
  state.csrfToken = null;
  state.inFlightProbe = null;
  state.inFlightProbeSeq = -1;
  return state.sessionSeq;
}

export function isAbortError(err) {
  return Boolean(err && (err.name === 'AbortError' || err.code === 'ABORT_ERR'));
}

export function createLinkedAbortController(parentSignal) {
  const controller = new AbortController();
  if (!parentSignal) {
    return { controller, signal: controller.signal, dispose: () => {} };
  }
  if (parentSignal.aborted) {
    controller.abort(parentSignal.reason);
    return { controller, signal: controller.signal, dispose: () => {} };
  }
  const onParentAbort = () => controller.abort(parentSignal.reason);
  parentSignal.addEventListener('abort', onParentAbort, { once: true });
  const dispose = () => parentSignal.removeEventListener('abort', onParentAbort);
  controller.signal.addEventListener('abort', dispose, { once: true });
  return { controller, signal: controller.signal, dispose };
}

export async function apiRequest(path, { method = 'GET', body = undefined, headers = {}, signal = undefined, keepalive = false, _retriedCsrf = false } = {}) {
  const upperMethod = method.toUpperCase();
  const reqHeaders = { ...headers };
  if (!reqHeaders['Accept-Language']) {
    reqHeaders['Accept-Language'] = getLang() === UI_LOCALE.KO ? 'ko-KR,ko;q=0.9,en;q=0.8' : 'en-US,en;q=0.9';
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
    signal,
    ...(keepalive ? { keepalive: true } : {}),
  });

  const contentType = response.headers.get('content-type') || '';
  const isJson = contentType.includes('json');
  const parsed = isJson ? await response.json().catch(() => null) : await response.text().catch(() => '');

  if (!response.ok) {
    const code = parsed?.code || parsed?.title || `HTTP_${response.status}`;
    if (isMutation && !_retriedCsrf && !signal?.aborted && response.status === 403 && code === API_ERROR_CODE.CSRF_REJECTED) {
      const refreshed = await probeSession({ force: true }).catch(() => null);
      if (signal?.aborted) {
        const abortErr = new Error('The operation was aborted.');
        abortErr.name = 'AbortError';
        throw abortErr;
      }
      if (refreshed?.authenticated && refreshed?.csrfToken && refreshed.csrfToken !== sentCsrf) {
        const retryHeaders = { ...headers, 'X-CSRF-TOKEN': refreshed.csrfToken };
        return apiRequest(path, { method: upperMethod, body, headers: retryHeaders, signal, _retriedCsrf: true });
      }
      if (refreshed && refreshed.authenticated === false) {
        const unauthErr = new Error(API_ERROR_CODE.UNAUTHENTICATED);
        unauthErr.status = 401;
        unauthErr.code = API_ERROR_CODE.UNAUTHENTICATED;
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
    const reloadErr = new Error(API_ERROR_CODE.SESSION_RELOAD_REQUIRED);
    reloadErr.status = 401;
    reloadErr.code = API_ERROR_CODE.SESSION_RELOAD_REQUIRED;
    throw reloadErr;
  }

  return parsed;
}

export function probeSession({ force = false } = {}) {
  if (!force && state.inFlightProbe && state.inFlightProbeSeq === state.sessionSeq) {
    return state.inFlightProbe;
  }
  const mySeq = state.sessionSeq;
  const req = apiRequest('/api/session')
    .then(session => {
      if (mySeq === state.sessionSeq) {
        setCsrfToken(session?.csrfToken ?? null);
      }
      return session;
    })
    .finally(() => {
      if (state.inFlightProbe === req) {
        state.inFlightProbe = null;
        state.inFlightProbeSeq = -1;
      }
    });
  state.inFlightProbe = req;
  state.inFlightProbeSeq = mySeq;
  return req;
}

export async function reauthWithToken(token) {
  const res = await apiRequest('/api/session/reauth', { method: 'POST', body: { token } });
  if (res?.csrfToken) {
    state.sessionSeq += 1;
    state.inFlightProbe = null;
    state.inFlightProbeSeq = -1;
    setCsrfToken(res.csrfToken);
  }
  return res;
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
    state.sessionSeq += 1;
    state.inFlightProbe = null;
    state.inFlightProbeSeq = -1;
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
  if (!state.csrfToken) {
    const probed = await probeSession({ force: true }).catch(() => null);
    if (probed && !probed.authenticated) {
      invalidateSessionState();
      return { ok: true, status: 200 };
    }
  }
  const doLogout = async () => {
    const headers = {};
    if (state.csrfToken) {
      headers['X-CSRF-TOKEN'] = state.csrfToken;
    }
    return fetch('/logout', {
      method: 'POST',
      credentials: 'same-origin',
      headers,
      redirect: 'manual',
    });
  };
  const isLogoutSuccess = resp =>
    Boolean(resp) && (resp.type === 'opaqueredirect' || (resp.status >= 300 && resp.status < 400) || resp.ok);

  let response = await doLogout();
  if (response.status === 403) {
    const refreshed = await probeSession({ force: true }).catch(() => null);
    if (refreshed && !refreshed.authenticated) {
      invalidateSessionState();
      return { ok: true, status: 200 };
    }
    if (refreshed?.authenticated && state.csrfToken) {
      response = await doLogout();
    }
  }
  if (!isLogoutSuccess(response)) {
    const problem = await response.json?.().catch(() => null);
    const code = problem?.code || `HTTP_${response.status}`;
    const err = new Error(code);
    err.status = response.status;
    err.code = code;
    throw err;
  }
  invalidateSessionState();
  return response;
}
