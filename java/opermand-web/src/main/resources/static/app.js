import { apiRequest, probeSession, signOut } from './assets/api.js';
import { clearToasts, createLoadingState, el, runLocked } from './assets/dom.js';
import {
  detectBrowserLang,
  getLang,
  getLangPreference,
  setLangPreference,
  t,
} from './assets/i18n.js';
import {
  renderBridgeView,
  renderDevicesView,
  renderHistoryView,
  renderLoginView,
  renderPreferencesView,
  renderReconciliationView,
  renderServersView,
  renderSessionsView,
  renderSignedOutView,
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
const versionUpdateBtn = document.getElementById('version-update-btn');
const versionRefreshBtn = document.getElementById('version-refresh-btn');
const versionNotesLink = document.getElementById('version-notes-link');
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

function detectedLanguageLabel(lang) {
  return detectBrowserLang() === 'ko' ? t('langNameKo', {}, lang) : t('langNameEn', {}, lang);
}

function syncLangSelect(selectEl) {
  if (!selectEl) {
    return;
  }
  const activeLang = getLang();
  const options = [
    { value: 'auto', text: t('langAuto', { detected: detectedLanguageLabel(activeLang) }, activeLang) },
    { value: 'ko', text: t('langKo', {}, activeLang) },
    { value: 'en', text: t('langEn', {}, activeLang) },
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

function renderVersionBadge(ver) {
  if (!currentSession?.authenticated || !ver) {
    return;
  }
  if (ver.__error) {
    versionBadge.textContent = t('versionUnavailable');
    versionBadge.className = 'pill';
    if (versionUpdateBtn) versionUpdateBtn.hidden = true;
    return;
  }
  if (ver.updateAvailable && ver.latestVersion) {
    versionBadge.textContent = t('versionAvailable', { current: ver.currentVersion, latest: ver.latestVersion });
    versionBadge.className = 'pill warn';
  } else if (ver.status === 'unavailable') {
    versionBadge.textContent = t('versionUnavailableCheck', { current: ver.currentVersion });
    versionBadge.className = 'pill';
  } else {
    versionBadge.textContent = t('versionUpToDate', { current: ver.currentVersion });
    versionBadge.className = 'pill ok';
  }
  if (versionUpdateBtn) {
    versionUpdateBtn.hidden = !(ver.updateAvailable && ver.selfUpdateSupported);
  }
  if (ver.releaseUrl) {
    versionNotesLink.href = ver.releaseUrl;
    versionNotesLink.hidden = false;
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

function routeTitleFor(pathname, authed) {
  if (pathname === '/signed-out') return t('signedOutTitle');
  if (!authed || pathname === '/login') return t('signInTitle');
  switch (pathname) {
    case '/history': return t('historyTitle');
    case '/servers':
    case '/settings': return t('serversTitle');
    case '/devices': return t('devicesTitle');
    case '/sessions': return t('sessionsTitle');
    case '/reconciliation': return t('reconciliationTitle');
    case '/bridge': return t('envTitle');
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
  const theme = localStorage.getItem('opermand.theme') || 'system';
  if (theme === 'light' || theme === 'dark') {
    document.documentElement.dataset.theme = theme;
  } else {
    delete document.documentElement.dataset.theme;
  }
  applyChromeTranslations();
}

function localizedAuthMode(mode, lang = getLang()) {
  if (mode === 'oidc') return t('authModeOidc', {}, lang);
  if (mode === 'token') return t('authModeToken', {}, lang);
  return mode || '';
}

function updateChrome(session) {
  currentSession = session;
  document.body.dataset.authMode = session?.mode || 'token';
  brandName.textContent = session?.bridgeDisplayName || 'Opermand';
  brandTarget.textContent = session?.targetDisplayName || '';
  if (session?.sourceUrl) {
    sourceOfferLink.href = session.sourceUrl;
  }
  const authed = Boolean(session?.authenticated);
  document.body.classList.toggle('is-unauthenticated', !authed);
  sidebar.hidden = !authed;
  versionBadge.hidden = !authed;
  versionRefreshBtn.hidden = !authed;
  connectionStatus.textContent = authed
    ? t('connectedMode', { mode: localizedAuthMode(session.mode) })
    : t('notSignedIn');
  connectionStatus.className = authed ? 'pill status-pill ok' : 'pill';
  if (!authed) {
    lastReconciliationData = null;
    lastVersionData = null;
    if (versionUpdateBtn) versionUpdateBtn.hidden = true;
    versionNotesLink.hidden = true;
    reconciliationBanner.hidden = true;
    updatePendingBadge(0);
    updateUnknownBadge(null);
  }
}

async function refreshReconciliationBanner() {
  if (!currentSession?.authenticated) {
    lastReconciliationData = null;
    reconciliationBanner.hidden = true;
    updateUnknownBadge(null);
    return;
  }
  try {
    const rec = await apiRequest('/api/operations/reconciliation');
    lastReconciliationData = rec;
    renderReconciliationBanner(rec);
  } catch {
    lastReconciliationData = null;
    reconciliationBanner.hidden = true;
    updateUnknownBadge(null);
  }
}

async function refreshVersion(force = false) {
  if (!currentSession?.authenticated) {
    return;
  }
  try {
    const ver = await apiRequest(`/api/version${force ? '?refresh=1' : ''}`);
    lastVersionData = ver;
    renderVersionBadge(ver);
  } catch {
    lastVersionData = { __error: true };
    renderVersionBadge(lastVersionData);
  }
}

function highlightNav(pathname) {
  const effective = pathname === '/settings' ? '/servers' : pathname;
  for (const link of document.querySelectorAll('[data-nav-path]')) {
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
  runRegisteredCleanup();
  applyPreferences();

  const pathname = globalThis.location.pathname;
  const search = new URLSearchParams(globalThis.location.search);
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
        const refreshed = await probeSession();
        if (isStale()) {
          return;
        }
        updateChrome(refreshed);
        void refreshVersion(false);
        navigate('/', { moveFocus: true });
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
  await refreshReconciliationBanner();
  if (isStale()) {
    return;
  }

  const registerCleanup = fn => {
    globalThis.__opermandViewCleanup = fn;
  };

  switch (pathname) {
    case '/history':
      await renderHistoryView(viewRoot, { navigate, registerCleanup, isStale });
      break;
    case '/devices':
      await renderDevicesView(viewRoot, { isStale });
      break;
    case '/sessions':
      await renderSessionsView(viewRoot, {
        session: currentSession,
        onSessionUpdated: updated => updateChrome(updated),
        isStale,
      });
      break;
    case '/reconciliation':
      await renderReconciliationView(viewRoot, { onRefreshBanner: refreshReconciliationBanner, isStale });
      break;
    case '/servers':
    case '/settings':
      await renderServersView(viewRoot, { isStale, session: currentSession });
      break;
    case '/bridge':
      await renderBridgeView(viewRoot, { registerCleanup, isStale, session: currentSession });
      break;
    case '/preferences':
      await renderPreferencesView(viewRoot, {
        onPreferenceChange: () => void renderCurrentRoute({ moveFocus: false }),
        isStale,
      });
      break;
    default:
      await renderWorkView(viewRoot, {
        onRefreshBanner: refreshReconciliationBanner,
        onPendingCountChange: updatePendingBadge,
        registerCleanup,
        isStale,
      });
      break;
  }
  if (!isStale() && moveFocus) {
    mainContent?.focus();
  }
}

function navigate(path, { moveFocus = true } = {}) {
  if (globalThis.location.pathname !== path || globalThis.location.search) {
    globalThis.history.pushState(null, '', path);
  }
  void renderCurrentRoute({ moveFocus });
}

document.addEventListener('click', ev => {
  const anchor = ev.target?.closest?.('a[data-nav-path]');
  if (!anchor || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey) {
    return;
  }
  ev.preventDefault();
  navigate(anchor.getAttribute('data-nav-path'), { moveFocus: true });
});

globalThis.addEventListener('popstate', () => {
  void renderCurrentRoute({ moveFocus: true });
});

globalThis.addEventListener('languagechange', () => {
  if (getLangPreference() === 'auto') {
    void renderCurrentRoute({ moveFocus: false });
  }
});

if (topbarLang) {
  topbarLang.addEventListener('change', () => {
    clearToasts();
    setLangPreference(topbarLang.value);
    void renderCurrentRoute({ moveFocus: false });
  });
}

async function handleSignOut(triggerBtn) {
  await runLocked(triggerBtn, async () => {
    await signOut();
    const refreshed = await probeSession().catch(() => ({ mode: currentSession?.mode || 'token', authenticated: false }));
    updateChrome(refreshed);
    navigate('/signed-out', { moveFocus: true });
  });
}

logoutBtn?.addEventListener('click', () => void handleSignOut(logoutBtn));
logoutBtnMobile?.addEventListener('click', () => void handleSignOut(logoutBtnMobile));

versionRefreshBtn?.addEventListener('click', () => {
  void runLocked(versionRefreshBtn, () => refreshVersion(true));
});

versionUpdateBtn?.addEventListener('click', () => {
  navigate('/bridge', { moveFocus: true });
});

async function bootstrap() {
  applyPreferences();
  try {
    const [session, offer] = await Promise.all([
      probeSession(),
      apiRequest('/api/source-offer').catch(() => null),
    ]);
    updateChrome(offer?.url ? { ...session, sourceUrl: offer.url } : session);
    if (session?.authenticated) {
      void refreshVersion(false);
    }
  } catch {
    updateChrome({ mode: 'token', authenticated: false });
  }
  await renderCurrentRoute({ moveFocus: false });
}

void bootstrap();
