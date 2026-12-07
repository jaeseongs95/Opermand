import { apiRequest, probeSession, setCsrfToken } from './api.js';
import {
  alertBox,
  createLoadingState,
  createReadinessPoller,
  el,
  makePageHeader,
  makeStatusPill,
  mountStepUpPrompt,
  runLocked,
} from './dom.js';
import { formatDateTime, t } from './i18n.js';

function isSafeReleaseUrl(url) {
  if (typeof url !== 'string' || !url.trim()) return false;
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'https:' || parsed.protocol === 'http:';
  } catch {
    return false;
  }
}

function unsupportedReasonText(reason) {
  switch (reason) {
    case 'NO_SUPERVISOR':
      return t('versionUpdateUnsupportedNoSupervisor');
    case 'WINDOWS_SERVICE_MANUAL_UPDATE':
      return t('versionUpdateUnsupportedWindows');
    case 'TARGET_JAR_NOT_WRITABLE':
      return t('versionUpdateUnsupportedNotWritable');
    default:
      return t('versionUpdateUnsupportedGeneric', { reason: reason || 'UNAVAILABLE' });
  }
}

export async function renderUpdatesView(
  root,
  { registerCleanup, isStale = () => false, session = null, onVersionUpdated = null } = {}
) {
  const feedbackSlot = el('div', { 'aria-live': 'polite' });
  const statusCardSlot = el('div', {}, createLoadingState());
  const poller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession,
    onOnline: () => loadVersion(false),
    isStale,
  });
  registerCleanup?.(poller.stop);

  const checkBtn = el('button', {
    id: 'updates-check-btn',
    type: 'button',
    className: 'btn secondary small',
    textContent: t('versionCheckNow'),
    onClick: () => void runLocked(checkBtn, () => loadVersion(true)),
  });

  const guideCard = el('section', { className: 'card' },
    el('div', { className: 'section-header' },
      el('h2', { textContent: t('updatesHowItWorksTitle') })
    ),
    el('ul', { className: 'updates-guide-list' },
      el('li', { textContent: t('updatesGuideVerify') }),
      el('li', { textContent: t('updatesGuideSession') }),
      el('li', { textContent: t('updatesGuideRollback') })
    )
  );

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({
        title: t('updatesTitle'),
        subtitle: t('updatesSubtitle'),
        actions: el('div', { className: 'actions inline-controls' }, checkBtn),
      }),
      feedbackSlot
    ),
    statusCardSlot,
    guideCard
  );

  function showStepUpPrompt(retryFn) {
    mountStepUpPrompt(feedbackSlot, {
      authMode: session?.mode || 'token',
      reauth: async token => {
        const reauthRes = await apiRequest('/api/session/reauth', { method: 'POST', body: { token } });
        if (reauthRes?.csrfToken) setCsrfToken(reauthRes.csrfToken);
      },
      retryFn,
      isStale,
    });
  }

  async function loadVersion(refresh = false) {
    try {
      const v = await apiRequest(`/api/version${refresh ? '?refresh=1' : ''}`);
      if (isStale()) return;
      onVersionUpdated?.(v);

      const summary = v.updateAvailable && v.latestVersion
        ? t('versionAvailable', { current: v.currentVersion, latest: v.latestVersion })
        : v.status === 'unavailable'
          ? t('versionUnavailableCheck', { current: v.currentVersion })
          : t('versionUpToDate', { current: v.currentVersion });
      const statusPill = v.updateAvailable
        ? makeStatusPill('pending', summary)
        : v.status === 'unavailable'
          ? el('span', { className: 'pill', textContent: summary })
          : makeStatusPill('completed', summary);

      let updateControls = null;
      let updateHint = null;
      if (v.updateAvailable && v.latestVersion) {
        if (v.selfUpdateSupported) {
          let confirming = false;
          const expectedTag = `v${v.latestVersion}`;
          const cancelBtn = el('button', {
            id: 'updates-cancel-btn',
            type: 'button',
            className: 'btn secondary',
            textContent: t('cancelAction'),
            hidden: true,
            onClick: () => {
              confirming = false;
              updateBtn.textContent = t('versionUpdateNow');
              cancelBtn.hidden = true;
            },
          });
          async function performUpdate() {
            cancelBtn.disabled = true;
            feedbackSlot.replaceChildren(alertBox('info', t('versionUpdating')));
            try {
              const res = await apiRequest('/api/version/update', {
                method: 'POST',
                body: { acknowledged: true, expectedTag },
              });
              if (isStale()) return;
              if (res?.restartScheduled) {
                confirming = false;
                updateBtn.textContent = t('versionUpdateNow');
                cancelBtn.hidden = true;
                poller.start({
                  initialMessage: t('versionUpdateTriggered', { version: v.latestVersion }),
                  onlineMessage: t('versionUpdateCompleted', { version: res.toVersion || v.latestVersion }),
                });
              } else {
                feedbackSlot.replaceChildren(alertBox('info', res?.message || t('versionUpdating')));
              }
            } catch (err) {
              if (isStale()) return;
              if (err.code === 'OWNER_REAUTH_REQUIRED') {
                showStepUpPrompt(performUpdate);
              } else if (err.code === 'RESTART_BUSY') {
                feedbackSlot.replaceChildren(alertBox('error', t('versionUpdateBusy')));
              } else {
                feedbackSlot.replaceChildren(alertBox('error', t('versionUpdateFailed', { error: err.message })));
              }
            } finally {
              cancelBtn.disabled = false;
            }
          }
          const updateBtn = el('button', {
            id: 'updates-apply-btn',
            type: 'button',
            className: 'btn',
            textContent: t('versionUpdateNow'),
            onClick: () => {
              if (!confirming) {
                confirming = true;
                updateBtn.textContent = t('versionUpdateConfirm', { version: v.latestVersion });
                cancelBtn.hidden = false;
                return;
              }
              void runLocked(updateBtn, performUpdate);
            },
          });
          updateControls = [updateBtn, cancelBtn];
        } else {
          updateHint = alertBox('info', unsupportedReasonText(v.selfUpdateReason));
        }
      }

      const currentLabel = v.currentVersion ? `v${v.currentVersion}` : '—';
      const latestLabel = v.latestVersion ? `v${v.latestVersion}` : (v.status === 'unavailable' ? '—' : currentLabel);

      statusCardSlot.replaceChildren(
        el('section', { className: 'card updates-status-card' },
          el('div', { className: 'section-header' },
            el('div', { className: 'actions inline-controls' },
              el('h2', { textContent: t('versionCardTitle') }),
              statusPill
            ),
            isSafeReleaseUrl(v.releaseUrl) ? el('a', {
              id: 'updates-notes-link',
              className: 'link small-link',
              href: v.releaseUrl,
              target: '_blank',
              rel: 'noopener noreferrer',
              textContent: t('releaseNotes'),
            }) : null
          ),
          el('div', { className: 'grid-two updates-version-tiles' },
            el('div', { className: 'capacity-stat-tile' },
              el('span', { className: 'muted small-meta', textContent: t('updatesCurrentVersionLabel') }),
              el('strong', { className: 'capacity-stat-value', textContent: currentLabel })
            ),
            el('div', { className: 'capacity-stat-tile' },
              el('span', { className: 'muted small-meta', textContent: t('updatesLatestVersionLabel') }),
              el('strong', { className: 'capacity-stat-value', textContent: latestLabel })
            )
          ),
          el('p', {
            className: 'muted small-meta updates-checked-meta',
            textContent: t('versionCheckedLabel', { time: formatDateTime(v.checkedAt) }),
          }),
          updateHint,
          updateControls ? el('div', { className: 'actions inline-controls updates-cta-row' }, ...updateControls) : null
        )
      );
    } catch {
      if (!isStale()) {
        onVersionUpdated?.({ __error: true });
        statusCardSlot.replaceChildren(
          el('section', { className: 'card' }, alertBox('error', t('versionUnavailable')))
        );
      }
    }
  }

  await loadVersion(false);
}
