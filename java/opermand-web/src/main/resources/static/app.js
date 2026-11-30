import { apiRequest, probeSession, signOut } from './assets/api.js';
import {
  getLang,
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
const logoutBtn = document.getElementById('logout-btn');
const sourceOfferLink = document.getElementById('source-offer-link');
const versionBadge = document.getElementById('version-badge');
const versionRefreshBtn = document.getElementById('version-refresh-btn');
const versionNotesLink = document.getElementById('version-notes-link');
const reconciliationBanner = document.getElementById('reconciliation-banner');
const reconciliationBannerText = document.getElementById('reconciliation-banner-text');

let currentSession = null;

function applyPreferences() {
  document.documentElement.lang = getLang();
  const theme = localStorage.getItem('opermand.theme') || 'system';
  if (theme === 'light' || theme === 'dark') {
    document.documentElement.dataset.theme = theme;
  } else {
    delete document.documentElement.dataset.theme;
  }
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
  connectionStatus.textContent = authed ? `Connected (${session.mode})` : 'Not signed in';
  connectionStatus.className = authed ? 'pill ok' : 'pill';
  if (!authed) {
    reconciliationBanner.hidden = true;
  }
}

async function refreshReconciliationBanner() {
  if (!currentSession?.authenticated) {
    reconciliationBanner.hidden = true;
    return;
  }
  try {
    const rec = await apiRequest('/api/operations/reconciliation');
    const budget = rec?.budget ?? 0;
    const count = rec?.unknownCount ?? 0;
    const saturated = Boolean(rec?.saturated) || (budget > 0 && count >= budget);
    const high = budget > 0 && count * 100 >= budget * 80;
    if (saturated) {
      reconciliationBanner.hidden = false;
      reconciliationBanner.className = 'banner saturated';
      reconciliationBannerText.textContent = `Blocked: ${count}/${budget} unknown operations require reconciliation.`;
    } else if (high) {
      reconciliationBanner.hidden = false;
      reconciliationBanner.className = 'banner';
      reconciliationBannerText.textContent = `Warning: ${count}/${budget} unknown operations (${Math.round((count * 100) / budget)}% of budget).`;
    } else {
      reconciliationBanner.hidden = true;
    }
  } catch {
    reconciliationBanner.hidden = true;
  }
}

async function refreshVersion(force = false) {
  if (!currentSession?.authenticated) {
    return;
  }
  try {
    const ver = await apiRequest(`/api/version${force ? '?refresh=1' : ''}`);
    if (ver.updateAvailable && ver.latestVersion) {
      versionBadge.textContent = `v${ver.currentVersion} → v${ver.latestVersion} available`;
      versionBadge.className = 'pill warn';
    } else if (ver.status === 'unavailable') {
      versionBadge.textContent = `v${ver.currentVersion} (check unavailable)`;
      versionBadge.className = 'pill';
    } else {
      versionBadge.textContent = `v${ver.currentVersion} (up to date)`;
      versionBadge.className = 'pill ok';
    }
    if (ver.releaseUrl) {
      versionNotesLink.href = ver.releaseUrl;
      versionNotesLink.hidden = false;
    }
  } catch {
    versionBadge.textContent = 'Version unavailable';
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
        updateChrome(refreshed);
        navigate('/');
      },
    });
    return;
  }

  await refreshReconciliationBanner();
  switch (pathname) {
    case '/history':
      await renderHistoryView(viewRoot);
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
      await renderBridgeView(viewRoot);
      break;
    case '/preferences':
      renderPreferencesView(viewRoot, { onPreferenceChange: () => renderCurrentRoute() });
      break;
    default:
      await renderWorkView(viewRoot, { onRefreshBanner: refreshReconciliationBanner });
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
