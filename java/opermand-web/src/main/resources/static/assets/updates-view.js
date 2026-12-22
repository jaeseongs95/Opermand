import {
  API_ERROR_CODE,
  OPERATION_STATE,
  RELEASE_CHECK_STATUS,
  apiRequest,
  createLinkedAbortController,
  isAbortError,
  probeSession,
  reauthWithToken,
} from './api.js';
import {
  ALERT_TONE,
  READINESS_POLL_STATE,
  alertBox,
  createLoadingState,
  createReadinessPoller,
  el,
  isSafeHttpOrRelativeUrl,
  makePageHeader,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showErrorFeedback,
} from './dom.js';
import { formatDateTime, t } from './i18n.js';

const isSafeReleaseUrl = url => typeof url === 'string' && !url.startsWith('/') && isSafeHttpOrRelativeUrl(url);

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

/**
 * @param {any} root
 * @param {{
 *   registerCleanup?: (fn: () => void) => void,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   onVersionUpdated?: ((version: any) => void) | null,
 * }} [options]
 */
export async function renderUpdatesView(
  root,
  { registerCleanup, isStale = () => false, signal = undefined, session = null, onSessionUpdated = null, onVersionUpdated = null } = {}
) {
  let loadSeq = 0;
  let loadAbort = null;
  const feedbackSlot = el('div', { className: 'card-feedback' });
  const statusCardSlot = el('div', {}, createLoadingState());
  const poller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession,
    onOnline: () => loadVersion(false),
    onError: msg => showErrorFeedback(feedbackSlot, msg),
    isStale,
  });
  registerCleanup?.(() => {
    loadAbort?.controller.abort();
    loadAbort = null;
    poller.stop();
  });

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

  function showStepUpPrompt(retryFn, lockButtons = []) {
    return mountLiveStepUp(feedbackSlot, {
      session,
      onSessionUpdated,
      probeSession,
      reauth: reauthWithToken,
      retryFn,
      lockButtons,
      isStale,
    });
  }

  async function loadVersion(refresh = false) {
    const seq = ++loadSeq;
    loadAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    loadAbort = linked;
    try {
      /**
       * @type {{
       *   updateAvailable?: boolean,
       *   latestVersion?: string,
       *   currentVersion?: string,
       *   status?: string,
       *   selfUpdateSupported?: boolean,
       *   selfUpdateReason?: string,
       *   releaseUrl?: string,
       *   checkedAt?: string,
       * }}
       */
      const v = await apiRequest(`/api/version${refresh ? '?refresh=1' : ''}`, { signal: linked.signal });
      if (isStale() || seq !== loadSeq) return;
      onVersionUpdated?.(v);

      const summary = v.updateAvailable && v.latestVersion
        ? t('versionAvailable', { current: v.currentVersion, latest: v.latestVersion })
        : v.status === RELEASE_CHECK_STATUS.UNAVAILABLE
          ? t('versionUnavailableCheck', { current: v.currentVersion })
          : t('versionUpToDate', { current: v.currentVersion });
      const statusPill = v.updateAvailable
        ? makeStatusPill(OPERATION_STATE.PENDING, summary)
        : v.status === RELEASE_CHECK_STATUS.UNAVAILABLE
          ? el('span', { className: 'pill', textContent: summary })
          : makeStatusPill(OPERATION_STATE.COMPLETED, summary);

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
            feedbackSlot.replaceChildren(alertBox(ALERT_TONE.INFO, t('versionUpdating')));
            try {
              /** @type {{ restartScheduled?: boolean, toVersion?: string, message?: string }} */
              const res = await apiRequest('/api/version/update', {
                method: 'POST',
                body: { acknowledged: true, expectedTag },
              });
              if (isStale()) return;
              if (res?.restartScheduled) {
                confirming = false;
                updateBtn.textContent = t('versionUpdateNow');
                cancelBtn.hidden = true;
                const targetVersion = res.toVersion || v.latestVersion;
                let sawDowntime = false;
                poller.start({
                  initialMessage: t('versionUpdateTriggered', { version: targetVersion }),
                  onlineMessage: t('versionUpdateCompleted', { version: targetVersion }),
                  onPollError: () => {
                    sawDowntime = true;
                  },
                  verifyReady: async () => {
                    const ver = await apiRequest('/api/version?refresh=1', { signal });
                    if (ver?.currentVersion === targetVersion) {
                      return { state: READINESS_POLL_STATE.READY };
                    }
                    const actualVersion = ver?.currentVersion || v.currentVersion || '';
                    if (sawDowntime && actualVersion) {
                      return {
                        state: READINESS_POLL_STATE.FAILED,
                        message: t('versionUpdateRollback', { expected: targetVersion, actual: actualVersion }),
                      };
                    }
                    return {
                      state: READINESS_POLL_STATE.PENDING,
                      timeoutMessage: actualVersion
                        ? t('versionUpdateRollback', { expected: targetVersion, actual: actualVersion })
                        : null,
                    };
                  },
                });
              } else {
                feedbackSlot.replaceChildren(alertBox(ALERT_TONE.INFO, res?.message || t('versionUpdating')));
              }
            } catch (err) {
              if (isStale()) return;
              if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
                await showStepUpPrompt(performUpdate, [updateBtn, cancelBtn]);
              } else if (err.code === API_ERROR_CODE.RESTART_BUSY) {
                showErrorFeedback(feedbackSlot, t('versionUpdateBusy'));
              } else {
                showErrorFeedback(feedbackSlot, t('versionUpdateFailed', { error: err.message }));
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
          updateHint = alertBox(ALERT_TONE.INFO, unsupportedReasonText(v.selfUpdateReason));
        }
      }

      const currentLabel = v.currentVersion ? `v${v.currentVersion}` : '—';
      const latestLabel = v.latestVersion ? `v${v.latestVersion}` : (v.status === RELEASE_CHECK_STATUS.UNAVAILABLE ? '—' : currentLabel);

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
    } catch (err) {
      if (!isAbortError(err) && !isStale() && seq === loadSeq) {
        onVersionUpdated?.({ __error: true });
        statusCardSlot.replaceChildren(
          el('section', { className: 'card' }, alertBox(ALERT_TONE.ERROR, t('versionUnavailable')))
        );
      }
    } finally {
      linked.dispose();
    }
  }

  await loadVersion(false);
}
