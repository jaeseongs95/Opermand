import { apiRequest, probeSession, setCsrfToken } from './api.js';
import {
  alertBox,
  attachImeSafeEnter,
  createLoadingState,
  el,
  makePageHeader,
  makeStatusPill,
  runLocked,
  showToast,
} from './dom.js';
import { formatDateTime, t } from './i18n.js';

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

export async function renderBridgeView(root, { registerCleanup, isStale = () => false, session = null } = {}) {
  const feedbackSlot = el('div', { 'aria-live': 'polite' });
  const versionSlot = el('div', {}, createLoadingState());
  const formSlot = el('div', {}, createLoadingState());
  let pollTimer = null;
  let pollInFlight = false;

  function stopPolling() {
    if (pollTimer) {
      globalThis.clearInterval(pollTimer);
      pollTimer = null;
    }
    pollInFlight = false;
  }
  registerCleanup?.(stopPolling);

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({ title: t('envTitle'), subtitle: t('envSubtitle') }),
      feedbackSlot,
      versionSlot
    ),
    el('section', { className: 'card' }, formSlot)
  );

  function showStepUpForUpdate(retryFn) {
    const authMode = session?.mode || 'token';
    if (authMode === 'oidc') {
      feedbackSlot.replaceChildren(
        el('div', { className: 'alert error', role: 'alert' },
          el('p', { textContent: t('stepUpOidcHint') }),
          el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: t('stepUpOidcAction') })
        )
      );
      return;
    }
    const tokenInput = el('input', {
      type: 'password',
      placeholder: t('stepUpTokenPlaceholder'),
      'aria-label': t('stepUpTokenPlaceholder'),
    });
    const verifyBtn = el('button', {
      type: 'button',
      className: 'btn small',
      textContent: t('stepUpVerifyBtn'),
      onClick: () => void runLocked(verifyBtn, async () => {
        try {
          const reauthRes = await apiRequest('/api/session/reauth', { method: 'POST', body: { token: tokenInput.value } });
          if (reauthRes?.csrfToken) setCsrfToken(reauthRes.csrfToken);
          await retryFn();
        } catch (reauthErr) {
          if (!isStale()) {
            feedbackSlot.replaceChildren(alertBox('error', reauthErr.message));
          }
        }
      }),
    });
    feedbackSlot.replaceChildren(
      el('div', { className: 'alert error', role: 'alert' },
        el('p', { textContent: t('stepUpRequiredHint') }),
        el('div', { className: 'actions inline-controls' }, tokenInput, verifyBtn)
      )
    );
  }

  async function loadVersion(refresh = false) {
    try {
      const v = await apiRequest(`/api/version${refresh ? '?refresh=1' : ''}`);
      if (isStale()) return;
      const checkBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('versionCheckNow'),
        onClick: () => void runLocked(checkBtn, () => loadVersion(true)),
      });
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
            type: 'button',
            className: 'btn secondary small',
            textContent: t('cancelAction'),
            hidden: true,
            onClick: () => {
              confirming = false;
              updateBtn.textContent = t('versionUpdateNow');
              cancelBtn.hidden = true;
            },
          });
          async function performUpdate() {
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
                startReadinessPoll({
                  initialMessage: t('versionUpdateTriggered', { version: v.latestVersion }),
                  onlineMessage: t('versionUpdateCompleted', { version: res.toVersion || v.latestVersion }),
                });
              } else {
                feedbackSlot.replaceChildren(alertBox('info', res?.message || t('versionUpdating')));
              }
            } catch (err) {
              if (isStale()) return;
              if (err.code === 'OWNER_REAUTH_REQUIRED') {
                showStepUpForUpdate(performUpdate);
              } else if (err.code === 'RESTART_BUSY') {
                feedbackSlot.replaceChildren(alertBox('error', t('versionUpdateBusy')));
              } else {
                feedbackSlot.replaceChildren(alertBox('error', t('versionUpdateFailed', { error: err.message })));
              }
            }
          }
          const updateBtn = el('button', {
            id: 'bridge-update-btn',
            type: 'button',
            className: 'btn small',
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
          updateHint = el('p', {
            className: 'muted small-meta',
            textContent: unsupportedReasonText(v.selfUpdateReason),
          });
        }
      }

      versionSlot.replaceChildren(
        el('div', { className: 'row' },
          el('div', {},
            el('div', { className: 'actions inline-controls' },
              el('strong', { textContent: t('versionCardTitle') }),
              statusPill
            ),
            el('p', {
              className: 'muted small-meta',
              textContent: t('versionCheckedLabel', { time: formatDateTime(v.checkedAt) }),
            }),
            updateHint
          ),
          el('div', { className: 'actions inline-controls' },
            ...(updateControls ?? []),
            checkBtn,
            v.releaseUrl ? el('a', {
              className: 'link small-link',
              href: v.releaseUrl,
              target: '_blank',
              rel: 'noopener noreferrer',
              textContent: t('releaseNotes'),
            }) : null
          )
        )
      );
    } catch {
      if (!isStale()) {
        versionSlot.replaceChildren(el('p', { className: 'muted', textContent: t('versionUnavailable') }));
      }
    }
  }

  function startReadinessPoll({ initialMessage = t('restartPolling'), onlineMessage = t('restartOnline') } = {}) {
    stopPolling();
    let attempts = 0;
    const maxAttempts = 30;
    const statusMsg = alertBox('info', initialMessage);
    feedbackSlot.replaceChildren(statusMsg);

    pollTimer = globalThis.setInterval(async () => {
      if (pollInFlight) return;
      attempts++;
      if (!root.isConnected || isStale()) {
        stopPolling();
        return;
      }
      if (attempts > maxAttempts) {
        stopPolling();
        const retryBtn = el('button', {
          type: 'button',
          className: 'btn secondary small',
          textContent: t('checkReadinessAgain'),
          onClick: () => startReadinessPoll({ initialMessage, onlineMessage }),
        });
        feedbackSlot.replaceChildren(
          alertBox('error', t('restartTimeout')),
          el('div', { className: 'actions' }, retryBtn)
        );
        return;
      }
      statusMsg.textContent = t('readinessProgress', { attempt: attempts, max: maxAttempts });
      pollInFlight = true;
      try {
        const s = await probeSession();
        if (s && typeof s.authenticated === 'boolean' && !isStale()) {
          stopPolling();
          feedbackSlot.replaceChildren(alertBox('success', onlineMessage));
          showToast(onlineMessage, 'success');
          await Promise.all([loadVersion(false), loadEnv()]);
        }
      } catch {
        // Still restarting; keep polling cleanly.
      } finally {
        pollInFlight = false;
      }
    }, 2000);
  }

  async function loadEnv() {
    try {
      const state = await apiRequest('/api/environment');
      if (isStale()) return;
      const inputs = new Map();
      const ack = el('input', { type: 'checkbox' });
      const editableRows = [];
      const readonlyRows = [];
      const dirtyBadge = el('span', { className: 'pill warn', hidden: true });

      function computeChanges() {
        const changes = {};
        for (const [key, info] of inputs.entries()) {
          if (info.secret ? info.input.value !== '' : info.input.value !== info.original) {
            changes[key] = info.input.value;
          }
        }
        return changes;
      }

      function updateDirtyState() {
        const count = Object.keys(computeChanges()).length;
        if (count > 0) {
          dirtyBadge.textContent = t('unsavedChanges', { count });
          dirtyBadge.hidden = false;
        } else {
          dirtyBadge.hidden = true;
        }
      }

      for (const entry of state.entries ?? []) {
        if (!entry.editable) {
          const statusText = entry.secret
            ? (entry.configured ? t('secretConfigured') : t('secretUnset'))
            : t('terminalOnly');
          readonlyRows.push(el('div', { className: 'row env-readonly-row' },
            el('code', { textContent: entry.key }),
            el('span', { className: 'muted small-meta', textContent: statusText })
          ));
          continue;
        }
        const input = el('input', {
          type: entry.secret ? 'password' : 'text',
          value: entry.secret ? '' : (entry.value ?? ''),
          placeholder: entry.secret && entry.configured ? t('secretKeepPlaceholder') : '',
        });
        attachImeSafeEnter(input);
        input.addEventListener('input', updateDirtyState);
        inputs.set(entry.key, { input, original: entry.value ?? '', secret: entry.secret });
        editableRows.push(el('label', { className: 'field' }, entry.key, input));
      }

      const saveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('save') });
      const restartBtn = el('button', {
        type: 'button',
        className: 'btn secondary',
        textContent: t('restart'),
        onClick: async () => {
          feedbackSlot.replaceChildren();
          await runLocked(restartBtn, async () => {
            try {
              const res = await apiRequest('/api/environment/restart', {
                method: 'POST',
                body: { expectedRevision: state.revision, acknowledged: ack.checked },
              });
              if (isStale()) return;
              if (res.restartRequested) {
                startReadinessPoll();
              } else {
                feedbackSlot.replaceChildren(alertBox('info', res.message));
              }
            } catch (err) {
              if (!isStale()) {
                feedbackSlot.replaceChildren(alertBox('error', err.message));
              }
            }
          });
        },
      });

      const form = el('form', {
        onSubmit: async ev => {
          ev.preventDefault();
          feedbackSlot.replaceChildren();
          const changes = computeChanges();
          if (Object.keys(changes).length === 0) {
            feedbackSlot.replaceChildren(alertBox('info', t('noChangesToSave')));
            return;
          }
          await runLocked(saveBtn, async () => {
            try {
              const res = await apiRequest('/api/environment', {
                method: 'POST',
                body: { expectedRevision: state.revision, changes, acknowledged: ack.checked },
              });
              if (isStale()) return;
              const msg = res.message || t('restartHintAfterSave');
              feedbackSlot.replaceChildren(alertBox('success', msg));
              showToast(msg, 'success');
              await loadEnv();
            } catch (err) {
              if (!isStale()) {
                feedbackSlot.replaceChildren(alertBox('error', err.message));
              }
            }
          });
        },
      },
      el('div', { className: 'row' },
        el('p', { className: 'muted small-meta', textContent: t('envRevision', { revision: state.revision }) }),
        dirtyBadge
      ),
      editableRows.length ? el('h2', { className: 'env-section-title', textContent: t('envEditableSection') }) : null,
      ...editableRows,
      readonlyRows.length ? el('h3', { className: 'env-section-title', textContent: t('envReadonlySection') }) : null,
      ...readonlyRows,
      el('label', { className: 'inline-check' }, ack, ` ${t('acknowledgeEnvRestart')}`),
      el('div', { className: 'actions' }, saveBtn, restartBtn));

      formSlot.replaceChildren(form);
    } catch (err) {
      if (isStale()) return;
      if (err.status === 404) {
        formSlot.replaceChildren(alertBox('info', t('envUnavailable')));
      } else {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  await Promise.all([loadVersion(false), loadEnv()]);
}
