import { apiRequest, probeSession } from './api.js';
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

export async function renderBridgeView(root, { registerCleanup, isStale = () => false } = {}) {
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
            })
          ),
          el('div', { className: 'actions inline-controls' },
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

  function startReadinessPoll() {
    stopPolling();
    let attempts = 0;
    const maxAttempts = 30;
    const statusMsg = alertBox('info', t('restartPolling'));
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
          onClick: () => startReadinessPoll(),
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
          feedbackSlot.replaceChildren(alertBox('success', t('restartOnline')));
          showToast(t('restartOnline'), 'success');
          await loadEnv();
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
