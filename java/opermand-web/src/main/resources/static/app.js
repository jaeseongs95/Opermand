import { apiRequest, probeSession, signOut } from './assets/api.js';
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
  renderSignedOutView,
  renderWorkView,
} from './assets/views.js';

const viewRoot = document.getElementById('view-root');
const sidebar = document.getElementById('sidebar');
const brandName = document.getElementById('brand-name');
const brandTarget = document.getElementById('brand-target');
const connectionStatus = document.getElementById('connection-status');
const topbarLang = document.getElementById('topbar-lang');
const logoutBtn = document.getElementById('logout-btn');
const sourceOfferLink = document.getElementById('source-offer-link');
const versionBadge = document.getElementById('version-badge');
const versionRefreshBtn = document.getElementById('version-refresh-btn');
const versionNotesLink = document.getElementById('version-notes-link');
const reconciliationBanner = document.getElementById('reconciliation-banner');
const reconciliationBannerText = document.getElementById('reconciliation-banner-text');

let currentSession = null;
let lastVersionData = null;
let lastReconciliationData = null;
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
  if (!currentSession?.authenticated) {
    return;
  }
  if (!ver) {
    return;
  }
  if (ver.__error) {
    versionBadge.textContent = t('versionUnavailable');
    versionBadge.className = 'pill';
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
  if (ver.releaseUrl) {
    versionNotesLink.href = ver.releaseUrl;
    versionNotesLink.hidden = false;
  }
}

function renderReconciliationBanner(rec) {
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

function updateChrome(session) {
  currentSession = session;
  document.body.dataset.authMode = session?.mode || 'token';
  brandName.textContent = session?.bridgeDisplayName || 'Opermand';
  brandTarget.textContent = session?.targetDisplayName || '';
  if (session?.sourceUrl) {
    sourceOfferLink.href = session.sourceUrl;
  }
  const authed = Boolean(session?.authenticated);
  sidebar.hidden = !authed;
  versionBadge.hidden = !authed;
  versionRefreshBtn.hidden = !authed;
  connectionStatus.textContent = authed
    ? t('connectedMode', { mode: session.mode })
    : t('notSignedIn');
  connectionStatus.className = authed ? 'pill ok' : 'pill';
  if (!authed) {
    lastReconciliationData = null;
    lastVersionData = null;
    versionNotesLink.hidden = true;
    reconciliationBanner.hidden = true;
  }
}

async function refreshReconciliationBanner() {
  if (!currentSession?.authenticated) {
    lastReconciliationData = null;
    reconciliationBanner.hidden = true;
    return;
  }
  try {
    const rec = await apiRequest('/api/operations/reconciliation');
    lastReconciliationData = rec;
    renderReconciliationBanner(rec);
  } catch {
    lastReconciliationData = null;
    reconciliationBanner.hidden = true;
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

async function renderCurrentRoute() {
  const seq = ++renderSeq;
  applyPreferences();
  const pathname = globalThis.location.pathname;
  const search = new URLSearchParams(globalThis.location.search);
  highlightNav(pathname);

  if (pathname === '/signed-out') {
    renderSignedOutView(viewRoot, navigate);
    return;
  }

  if (!currentSession?.authenticated || pathname === '/login') {
    if (currentSession?.authenticated && pathname === '/login') {
      navigate('/');
      return;
    }
    renderLoginView(viewRoot, currentSession, {
      hasError: search.has('error'),
      onAuthenticated: async () => {
        const refreshed = await probeSession();
        if (seq !== renderSeq) {
          return;
        }
        updateChrome(refreshed);
        void refreshVersion(false);
        navigate('/');
      },
    });
    return;
  }

  await refreshReconciliationBanner();
  if (seq !== renderSeq) {
    return;
  }

  if (typeof globalThis.__opermandViewCleanup === 'function') {
    globalThis.__opermandViewCleanup();
    globalThis.__opermandViewCleanup = null;
  }
  const registerCleanup = fn => {
    globalThis.__opermandViewCleanup = fn;
  };

  switch (pathname) {
    case '/history':
      await renderHistoryView(viewRoot, { navigate });
      break;
    case '/devices':
      await renderDevicesView(viewRoot);
      break;
    case '/reconciliation':
      await renderReconciliationView(viewRoot, { onRefreshBanner: refreshReconciliationBanner });
      break;
    case '/servers':
    case '/settings':
      await renderServersView(viewRoot);
      break;
    case '/bridge':
      await renderBridgeView(viewRoot, { registerCleanup });
      break;
    case '/preferences':
      renderPreferencesView(viewRoot, { onPreferenceChange: () => void renderCurrentRoute() });
      break;
    default:
      await renderWorkView(viewRoot, { onRefreshBanner: refreshReconciliationBanner, registerCleanup });
      break;
  }
}

function navigate(path) {
  if (globalThis.location.pathname !== path || globalThis.location.search) {
    globalThis.history.pushState(null, '', path);
  }
  void renderCurrentRoute();
}

document.addEventListener('click', ev => {
  const anchor = ev.target?.closest?.('a[data-nav-path]');
  if (!anchor || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey) {
    return;
  }
  ev.preventDefault();
  navigate(anchor.getAttribute('data-nav-path'));
});

globalThis.addEventListener('popstate', () => {
  void renderCurrentRoute();
});

globalThis.addEventListener('languagechange', () => {
  if (getLangPreference() === 'auto') {
    void renderCurrentRoute();
  }
});

if (topbarLang) {
  topbarLang.addEventListener('change', () => {
    setLangPreference(topbarLang.value);
    void renderCurrentRoute();
  });
}

logoutBtn.addEventListener('click', async () => {
  await signOut();
  const refreshed = await probeSession().catch(() => ({ mode: currentSession?.mode || 'token', authenticated: false }));
  updateChrome(refreshed);
  navigate('/signed-out');
});

versionRefreshBtn.addEventListener('click', () => {
  void refreshVersion(true);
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
  await renderCurrentRoute();
}

void bootstrap();
