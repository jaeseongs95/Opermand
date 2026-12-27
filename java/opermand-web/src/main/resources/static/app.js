import { API_ERROR_CODE, RELEASE_CHECK_STATUS, apiRequest, getSessionSeq, probeSession, signOut } from './assets/api.js';
import { isSafeHttpOrRelativeUrl, ADMIN_AUTH_MODE, ALERT_TONE, clearToasts, createLoadingState, el, makeReloadButton, runLocked, showToast } from './assets/dom.js';
import {
  UI_LOCALE,
  UI_THEME,
  detectBrowserLang,
  getLang,
  getLangPreference,
  getThemePreference,
  setLangPreference,
  t,
} from './assets/i18n.js';
import {
  renderBridgeView,
  renderDevicesView,
  renderHistoryView,
  renderLoginView,
  renderOAuthView,
  renderPreferencesView,
  renderReconciliationView,
  renderServersView,
  renderSessionsView,
  renderSignedOutView,
  renderUpdatesView,
  renderWorkView,
} from './assets/views.js';

const viewRoot = document.getElementById('view-root');
const mainContent = document.getElementById('main-content');
const routeAnnouncer = document.getElementById('route-announcer');
const sidebar = document.getElementById('sidebar');
const brandName = document.getElementById('brand-name');
const brandTarget = document.getElementById('brand-target');
const connectionStatus = document.getElementById('connection-status');
const topbarLang = document.getElementById('topbar-lang');
const logoutBtn = document.getElementById('logout-btn');
const logoutBtnMobile = document.getElementById('logout-btn-mobile');
const sourceOfferLink = document.getElementById('source-offer-link');
const versionBadge = document.getElementById('version-badge');
const navUpdateBadge = document.getElementById('nav-update-badge');
const reconciliationBanner = document.getElementById('reconciliation-banner');
const reconciliationBannerText = document.getElementById('reconciliation-banner-text');
const navPendingBadge = document.getElementById('nav-pending-badge');
const navReconciliationLink = document.getElementById('nav-reconciliation-link');
const navUnknownBadge = document.getElementById('nav-unknown-badge');

let currentSession = null;
let lastVersionData = null;
let lastReconciliationData = null;
let lastPendingCount = 0;
let renderSeq = 0;
let routeAbortController = null;

function detectedLanguageLabel(lang) {
  return detectBrowserLang() === UI_LOCALE.KO ? t('langNameKo', {}, lang) : t('langNameEn', {}, lang);
}

function syncLangSelect(selectEl) {
  if (!selectEl) {
    return;
  }
  const activeLang = getLang();
  const options = [
    { value: UI_LOCALE.AUTO, text: t('langAuto', { detected: detectedLanguageLabel(activeLang) }, activeLang) },
    { value: UI_LOCALE.KO, text: t('langKo', {}, activeLang) },
    { value: UI_LOCALE.EN, text: t('langEn', {}, activeLang) },
  ];
  selectEl.replaceChildren(...options.map(opt => {
    const node = document.createElement('option');
    node.value = opt.value;
    node.textContent = opt.text;
    return node;
  }));
  selectEl.value = getLangPreference();
  selectEl.setAttribute('aria-label', t('languageLabel', {}, activeLang));
}

/**
 * @param {{
 *   __error?: boolean,
 *   updateAvailable?: boolean,
 *   latestVersion?: string,
 *   currentVersion?: string,
 *   status?: string,
 * } | null} ver
 */
function renderVersionBadge(ver) {
  const updatesLink = document.querySelector('.sidebar nav a[data-nav-path="/updates"]');
  if (!currentSession?.authenticated || !ver) {
    if (navUpdateBadge) navUpdateBadge.hidden = true;
    updatesLink?.removeAttribute('aria-label');
    return;
  }
  if (ver.__error) {
    versionBadge.textContent = t('versionUnavailable');
    versionBadge.className = 'pill version-badge-link';
    if (navUpdateBadge) navUpdateBadge.hidden = true;
    updatesLink?.removeAttribute('aria-label');
    return;
  }
  if (ver.updateAvailable && ver.latestVersion) {
    versionBadge.textContent = t('versionAvailable', { current: ver.currentVersion, latest: ver.latestVersion });
    versionBadge.className = 'pill warn version-badge-link';
    if (navUpdateBadge) {
      navUpdateBadge.textContent = '1';
      navUpdateBadge.hidden = false;
    }
    updatesLink?.setAttribute('aria-label', t('navUpdateAria', { latest: ver.latestVersion }));
  } else if (ver.status === RELEASE_CHECK_STATUS.UNAVAILABLE) {
    versionBadge.textContent = t('versionUnavailableCheck', { current: ver.currentVersion });
    versionBadge.className = 'pill version-badge-link';
    if (navUpdateBadge) navUpdateBadge.hidden = true;
    updatesLink?.removeAttribute('aria-label');
  } else {
    versionBadge.textContent = t('versionUpToDate', { current: ver.currentVersion });
    versionBadge.className = 'pill ok version-badge-link';
    if (navUpdateBadge) navUpdateBadge.hidden = true;
    updatesLink?.removeAttribute('aria-label');
  }
}

function updatePendingBadge(count) {
  const numeric = Number(count) || 0;
  lastPendingCount = numeric;
  const workLink = document.querySelector('a[data-nav-path="/"]');
  if (navPendingBadge) {
    if (currentSession?.authenticated && numeric > 0) {
      navPendingBadge.textContent = String(numeric);
      navPendingBadge.hidden = false;
      workLink?.setAttribute('aria-label', t('navPendingAria', { count: numeric }));
    } else {
      navPendingBadge.hidden = true;
      workLink?.removeAttribute('aria-label');
    }
  }
}

function updateUnknownBadge(rec) {
  const count = Number(rec?.unknownCount ?? 0) || 0;
  const authed = Boolean(currentSession?.authenticated);
  const onRecRoute = globalThis.location.pathname === '/reconciliation';
  if (navReconciliationLink) {
    navReconciliationLink.hidden = !(authed && (count > 0 || onRecRoute));
    if (authed && count > 0) {
      navReconciliationLink.setAttribute('aria-label', t('navUnknownAria', { count }));
    } else {
      navReconciliationLink.removeAttribute('aria-label');
    }
  }
  if (navUnknownBadge) {
    if (authed && count > 0) {
      navUnknownBadge.textContent = String(count);
      navUnknownBadge.hidden = false;
    } else {
      navUnknownBadge.hidden = true;
    }
  }
}

function renderReconciliationBanner(rec) {
  updateUnknownBadge(rec);
  if (!currentSession?.authenticated || !rec) {
    reconciliationBanner.hidden = true;
    return;
  }
  const budget = rec?.budget ?? 0;
  const count = rec?.unknownCount ?? 0;
  const saturated = Boolean(rec?.saturated) || (budget > 0 && count >= budget);
  const high = budget > 0 && count * 100 >= budget * 80;
  if (saturated) {
    reconciliationBanner.hidden = false;
    reconciliationBanner.className = 'banner saturated';
    reconciliationBannerText.textContent = t('reconciliationBannerBlocked', { count, budget });
  } else if (high) {
    reconciliationBanner.hidden = false;
    reconciliationBanner.className = 'banner';
    reconciliationBannerText.textContent = t('reconciliationBannerWarn', {
      count,
      budget,
      percent: Math.round((count * 100) / budget),
    });
  } else {
    reconciliationBanner.hidden = true;
  }
}

const SAFE_POST_LOGIN_PATHS = new Set([
  '/',
  '/history',
  '/devices',
  '/oauth',
  '/sessions',
  '/reconciliation',
  '/servers',
  '/settings',
  '/bridge',
  '/updates',
  '/preferences',
]);

function resolvePostLoginPath(pathname, rawSearch, hasPendingOAuthConsent) {
  if (hasPendingOAuthConsent) {
    return '/oauth';
  }
  if (!SAFE_POST_LOGIN_PATHS.has(pathname)) {
    return '/';
  }
  const suffix = typeof rawSearch === 'string' && rawSearch.startsWith('?') ? rawSearch : '';
  return `${pathname}${suffix}`;
}

function routeTitleFor(pathname, authed) {
  if (pathname === '/signed-out') return t('signedOutTitle');
  if (!authed || pathname === '/login') return t('signInTitle');
  switch (pathname) {
    case '/history': return t('historyTitle');
    case '/servers':
    case '/settings': return t('serversTitle');
    case '/devices': return t('devicesTitle');
    case '/sessions': return t('sessionsTitle');
    case '/oauth': return t('oauthTitle');
    case '/reconciliation': return t('reconciliationTitle');
    case '/bridge': return t('envTitle');
    case '/updates': return t('updatesTitle');
    case '/preferences': return t('prefsTitle');
    default: return t('workTitle');
  }
}

function applyChromeTranslations() {
  const lang = getLang();
  document.documentElement.lang = lang;
  document.title = t('appTitle', {}, lang);

  for (const node of document.querySelectorAll('[data-i18n]')) {
    const key = node.getAttribute('data-i18n');
    if (key) {
      node.textContent = t(key, {}, lang);
    }
  }
  for (const node of document.querySelectorAll('[data-i18n-aria-label]')) {
    const key = node.getAttribute('data-i18n-aria-label');
    if (key) {
      node.setAttribute('aria-label', t(key, {}, lang));
    }
  }
  syncLangSelect(topbarLang);
  if (currentSession) {
    updateChrome(currentSession);
  }
  if (lastVersionData) {
    renderVersionBadge(lastVersionData);
  }
  if (lastReconciliationData) {
    renderReconciliationBanner(lastReconciliationData);
  }
  updatePendingBadge(lastPendingCount);
}

function applyPreferences() {
  const theme = getThemePreference();
  if (theme === UI_THEME.LIGHT || theme === UI_THEME.DARK) {
    document.documentElement.dataset.theme = theme;
  } else {
    delete document.documentElement.dataset.theme;
  }
  applyChromeTranslations();
}

function localizedAuthMode(mode, lang = getLang()) {
  if (mode === ADMIN_AUTH_MODE.OIDC) return t('authModeOidc', {}, lang);
  if (mode === ADMIN_AUTH_MODE.TOKEN) return t('authModeToken', {}, lang);
  return mode || '';
}

/**
 * @param {any} session
 */
function updateChrome(session) {
  currentSession = session;
  if (session?.mode) {
    document.body.dataset.authMode = session.mode;
  }
  brandName.textContent = session?.bridgeDisplayName || 'Opermand';
  brandTarget.textContent = session?.targetDisplayName || '';
  if (session?.sourceUrl && isSafeHttpOrRelativeUrl(session.sourceUrl)) {
    sourceOfferLink.href = session.sourceUrl;
  }
  const authed = Boolean(session?.authenticated);
  document.body.classList.toggle('is-unauthenticated', !authed);
  sidebar.hidden = !authed;
  versionBadge.hidden = !authed;
  connectionStatus.textContent = authed
    ? t('connectedMode', { mode: localizedAuthMode(session.mode) })
    : t('notSignedIn');
  connectionStatus.className = authed ? 'pill status-pill ok' : 'pill';
  if (!authed) {
    lastReconciliationData = null;
    lastVersionData = null;
    if (navUpdateBadge) navUpdateBadge.hidden = true;
    reconciliationBanner.hidden = true;
    updatePendingBadge(0);
    updateUnknownBadge(null);
  }
}

let recBannerSeq = 0;

async function refreshReconciliationBanner(isStale = () => false, signal = undefined) {
  const seq = ++recBannerSeq;
  if (!currentSession?.authenticated) {
    lastReconciliationData = null;
    reconciliationBanner.hidden = true;
    updateUnknownBadge(null);
    return;
  }
  try {
    const rec = await apiRequest('/api/operations/reconciliation', { signal });
    if (isStale() || seq !== recBannerSeq) return;
    lastReconciliationData = rec;
    renderReconciliationBanner(rec);
  } catch (err) {
    if (err?.name === 'AbortError' || isStale() || seq !== recBannerSeq) return;
    console.warn?.('Failed to refresh reconciliation banner:', err);
    lastReconciliationData = null;
    reconciliationBanner.hidden = true;
    updateUnknownBadge(null);
  }
}

let versionSeq = 0;

async function refreshVersion(force = false) {
  const seq = ++versionSeq;
  if (!currentSession?.authenticated) {
    return;
  }
  try {
    const ver = await apiRequest(`/api/version${force ? '?refresh=1' : ''}`);
    if (seq !== versionSeq || !currentSession?.authenticated) {
      return;
    }
    lastVersionData = ver;
    renderVersionBadge(ver);
  } catch {
    if (seq !== versionSeq || !currentSession?.authenticated) {
      return;
    }
    lastVersionData = { __error: true };
    renderVersionBadge(lastVersionData);
  }
}

function highlightNav(pathname) {
  const effective = pathname === '/settings' ? '/servers' : pathname;
  for (const link of document.querySelectorAll('.sidebar nav a[data-nav-path]')) {
    if (link.getAttribute('data-nav-path') === effective) {
      link.setAttribute('aria-current', 'page');
    } else {
      link.removeAttribute('aria-current');
    }
  }
}

function runRegisteredCleanup() {
  if (typeof globalThis.__opermandViewCleanup === 'function') {
    globalThis.__opermandViewCleanup();
    globalThis.__opermandViewCleanup = null;
  }
}

async function renderCurrentRoute({ moveFocus = false } = {}) {
  const seq = ++renderSeq;
  const isStale = () => seq !== renderSeq;
  routeAbortController?.abort();
  routeAbortController = new AbortController();
  const routeSignal = routeAbortController.signal;
  runRegisteredCleanup();
  applyPreferences();

  const pathname = globalThis.location.pathname;
  const rawSearch = globalThis.location.search || '';
  const search = new URLSearchParams(rawSearch);
  const authed = Boolean(currentSession?.authenticated);
  highlightNav(pathname);
  const routeTitle = routeTitleFor(pathname, authed);
  document.title = `${routeTitle} — Opermand`;
  if (routeAnnouncer) {
    routeAnnouncer.textContent = routeTitle;
  }

  if (pathname === '/signed-out') {
    document.body.classList.add('is-unauthenticated');
    renderSignedOutView(viewRoot, navigate);
    if (moveFocus) mainContent?.focus();
    return;
  }

  if (!authed || pathname === '/login') {
    if (authed && pathname === '/login') {
      navigate('/', { moveFocus });
      return;
    }
    document.body.classList.add('is-unauthenticated');
    renderLoginView(viewRoot, currentSession, {
      hasError: search.has('error'),
      onAuthenticated: async () => {
        const authSeq = getSessionSeq();
        /** @type {any} */
        const refreshed = await probeSession({ force: true });
        if (isStale() || authSeq !== getSessionSeq()) {
          return;
        }
        updateChrome(refreshed);
        void refreshVersion(false);
        navigate(resolvePostLoginPath(pathname, rawSearch, Boolean(refreshed?.hasPendingOAuthConsent)), { moveFocus: true });
      },
    });
    if (moveFocus) mainContent?.focus();
    return;
  }

  document.body.classList.remove('is-unauthenticated');
  if (moveFocus) {
    clearToasts();
    viewRoot.replaceChildren(el('section', { className: 'card' }, createLoadingState()));
    globalThis.scrollTo?.(0, 0);
  }
  const bannerPromise = refreshReconciliationBanner(isStale, routeSignal);

  const registerCleanup = fn => {
    globalThis.__opermandViewCleanup = fn;
  };

  switch (pathname) {
    case '/history':
      await renderHistoryView(viewRoot, { navigate, registerCleanup, isStale, signal: routeSignal });
      break;
    case '/devices':
      await renderDevicesView(viewRoot, {
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        isStale,
        signal: routeSignal,
      });
      break;
    case '/oauth':
      await renderOAuthView(viewRoot, {
        registerCleanup,
        isStale,
        signal: routeSignal,
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        initialTab: search.get('tab'),
      });
      break;
    case '/sessions':
      await renderSessionsView(viewRoot, {
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        isStale,
        signal: routeSignal,
      });
      break;
    case '/reconciliation':
      await renderReconciliationView(viewRoot, {
        onRefreshBanner: () => refreshReconciliationBanner(isStale, routeSignal),
        isStale,
        signal: routeSignal,
      });
      break;
    case '/servers':
    case '/settings':
      await renderServersView(viewRoot, {
        registerCleanup,
        isStale,
        signal: routeSignal,
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        initialTab: search.get('tab'),
      });
      break;
    case '/bridge':
      await renderBridgeView(viewRoot, {
        registerCleanup,
        isStale,
        signal: routeSignal,
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        initialTab: search.get('tab'),
      });
      break;
    case '/updates':
      await renderUpdatesView(viewRoot, {
        registerCleanup,
        isStale,
        signal: routeSignal,
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        onVersionUpdated: ver => {
          lastVersionData = ver;
          renderVersionBadge(ver);
        },
      });
      break;
    case '/preferences':
      await renderPreferencesView(viewRoot, {
        onPreferenceChange: () => void renderCurrentRoute({ moveFocus: false }),
        isStale,
      });
      break;
    default:
      await renderWorkView(viewRoot, {
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        onRefreshBanner: () => refreshReconciliationBanner(isStale, routeSignal),
        onPendingCountChange: updatePendingBadge,
        registerCleanup,
        isStale,
        signal: routeSignal,
      });
      break;
  }
  await bannerPromise;
  if (!isStale() && moveFocus) {
    mainContent?.focus();
  }
}

function navigate(path, { moveFocus = true } = {}) {
  if (typeof path !== 'string' || !path.startsWith('/') || path.startsWith('//')) {
    return;
  }
  const currentFull = `${globalThis.location.pathname}${globalThis.location.search}`;
  if (currentFull !== path) {
    globalThis.history.pushState(null, '', path);
  }
  void renderCurrentRoute({ moveFocus });
}

let lastHiddenAt = 0;
let listenersAbortController = null;

async function handleSignOut(triggerBtn) {
  await runLocked(triggerBtn, async () => {
    const preservedMode = currentSession?.mode || document.body?.dataset?.authMode || ADMIN_AUTH_MODE.TOKEN;
    try {
      await signOut();
    } catch (err) {
      showToast(err?.message || t('signOutFailed'), ALERT_TONE.ERROR, 4500);
      return;
    }
    const postOutSeq = getSessionSeq();
    const refreshed = await probeSession({ force: true }).catch(() => ({ mode: preservedMode, authenticated: false }));
    if (postOutSeq !== getSessionSeq()) {
      return;
    }
    if (refreshed?.authenticated) {
      updateChrome(refreshed);
      showToast(t('signOutFailed'), ALERT_TONE.ERROR, 4500);
      return;
    }
    updateChrome(refreshed);
    navigate('/signed-out', { moveFocus: true });
  });
}

function bindAppListeners() {
  dispose();
  listenersAbortController = new AbortController();
  const { signal } = listenersAbortController;

  document.addEventListener('click', ev => {
    const anchor = ev.target?.closest?.('a[data-nav-path]');
    if (!anchor || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey) {
      return;
    }
    ev.preventDefault();
    navigate(anchor.getAttribute('data-nav-path'), { moveFocus: true });
  }, { signal });

  globalThis.addEventListener('popstate', () => {
    void renderCurrentRoute({ moveFocus: true });
  }, { signal });

  globalThis.addEventListener('languagechange', () => {
    if (topbarLang?.disabled) {
      return;
    }
    if (getLangPreference() === UI_LOCALE.AUTO) {
      void renderCurrentRoute({ moveFocus: false });
    }
  }, { signal });

  globalThis.addEventListener('pageshow', ev => {
    if (ev.persisted) {
      lastHiddenAt = 0;
      void bootstrap();
    }
  }, { signal });

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      lastHiddenAt = Date.now();
      return;
    }
    if (!currentSession?.authenticated || !lastHiddenAt || Date.now() - lastHiddenAt < 30000) {
      return;
    }
    lastHiddenAt = 0;
    const seq = getSessionSeq();
    void probeSession()
      .then(refreshed => {
        if (seq !== getSessionSeq()) {
          return;
        }
        const wasAuthed = Boolean(currentSession?.authenticated);
        updateChrome(refreshed);
        if (wasAuthed && !refreshed?.authenticated) {
          void renderCurrentRoute({ moveFocus: false });
        }
      })
      .catch(err => {
        console.warn('Session refresh probe failed:', err);
      });
  }, { signal });

  if (topbarLang) {
    topbarLang.addEventListener('change', () => {
      if (topbarLang.disabled) {
        return;
      }
      clearToasts();
      setLangPreference(topbarLang.value);
      void renderCurrentRoute({ moveFocus: false });
    }, { signal });
  }

  logoutBtn?.addEventListener('click', () => void handleSignOut(logoutBtn), { signal });
  logoutBtnMobile?.addEventListener('click', () => void handleSignOut(logoutBtnMobile), { signal });
}

function renderReloadRequiredView(root) {
  root.replaceChildren(
    el('section', { className: 'card auth-card' },
      el('div', { className: 'auth-header' },
        el('h1', { textContent: t('signInTitle') })
      ),
      el('div', { className: 'alert error', role: 'alert' },
        el('p', { textContent: t('sessionReloadHint') }),
        el('div', { className: 'actions inline-controls' }, makeReloadButton())
      )
    )
  );
}

async function bootstrap() {
  const seq = getSessionSeq();
  applyPreferences();
  try {
    const [session, offer] = await Promise.all([
      probeSession(),
      apiRequest('/api/source-offer').catch(() => null),
    ]);
    if (seq !== getSessionSeq()) {
      return;
    }
    updateChrome(offer?.url ? { ...session, sourceUrl: offer.url } : session);
    if (session?.authenticated) {
      void refreshVersion(false);
    }
  } catch (err) {
    if (seq !== getSessionSeq()) {
      return;
    }
    const knownMode = currentSession?.mode || document.body?.dataset?.authMode || null;
    updateChrome({
      mode: knownMode,
      authenticated: false,
      bridgeDisplayName: currentSession?.bridgeDisplayName,
      targetDisplayName: currentSession?.targetDisplayName,
      sourceUrl: currentSession?.sourceUrl,
    });
    if (err?.code === API_ERROR_CODE.SESSION_RELOAD_REQUIRED || !knownMode) {
      document.body.classList.add('is-unauthenticated');
      renderReloadRequiredView(viewRoot);
      return;
    }
  }
  await renderCurrentRoute({ moveFocus: false });
}

export function dispose() {
  routeAbortController?.abort();
  routeAbortController = null;
  listenersAbortController?.abort();
  listenersAbortController = null;
}

export async function bootApp() {
  bindAppListeners();
  await bootstrap();
}

if (!globalThis.__OPERMAND_MANUAL_BOOT__) {
  void bootApp();
}
