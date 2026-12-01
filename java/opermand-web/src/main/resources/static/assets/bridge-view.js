import { apiRequest, probeSession } from './api.js';
import { alertBox, el, runLocked } from './dom.js';
import { formatDateTime, t } from './i18n.js';

export async function renderBridgeView(root, { registerCleanup } = {}) {
  const feedbackSlot = el('div');
  const versionSlot = el('div');
  const formSlot = el('div');
  let pollTimer = null;

  function stopPolling() {
    if (pollTimer) {
      globalThis.clearInterval(pollTimer);
      pollTimer = null;
    }
  }
  registerCleanup?.(stopPolling);

  root.replaceChildren(
    el('section', { className: 'card' },
      el('h1', { textContent: t('envTitle') }),
      feedbackSlot,
      versionSlot
    ),
    el('section', { className: 'card' }, formSlot)
  );

  async function loadVersion(refresh = false) {
    try {
      const v = await apiRequest(`/api/version${refresh ? '?refresh=1' : ''}`);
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
      versionSlot.replaceChildren(
        el('div', { className: 'row' },
          el('div', {},
            el('strong', { textContent: t('versionCardTitle') }),
            el('p', {
              className: 'muted',
              textContent: `${summary} · ${t('versionCheckedLabel', { time: formatDateTime(v.checkedAt) })}`,
            })
          ),
          el('div', { className: 'actions inline-controls' },
            checkBtn,
            v.releaseUrl ? el('a', {
              className: 'link',
              href: v.releaseUrl,
              target: '_blank',
              rel: 'noopener noreferrer',
              textContent: t('releaseNotes'),
            }) : null
          )
        )
      );
    } catch {
      versionSlot.replaceChildren(el('p', { className: 'muted', textContent: t('versionUnavailable') }));
    }
  }

  function startReadinessPoll() {
    stopPolling();
    let attempts = 0;
    feedbackSlot.replaceChildren(alertBox('info', t('restartPolling')));
    pollTimer = globalThis.setInterval(async () => {
      attempts++;
      if (!root.isConnected || attempts > 30) {
        stopPolling();
        return;
      }
      try {
        const s = await probeSession();
        if (s && typeof s.authenticated === 'boolean') {
          stopPolling();
          feedbackSlot.replaceChildren(alertBox('success', t('restartOnline')));
          await loadEnv();
        }
      } catch {
        // Still restarting; keep polling cleanly.
      }
    }, 2000);
  }

  async function loadEnv() {
    try {
      const state = await apiRequest('/api/environment');
      const inputs = new Map();
      const ack = el('input', { type: 'checkbox' });
      const rows = [];
      for (const entry of state.entries ?? []) {
        if (!entry.editable) {
          const statusText = entry.secret
            ? (entry.configured ? t('secretConfigured') : t('secretUnset'))
            : t('terminalOnly');
          rows.push(el('div', { className: 'row env-readonly-row' },
            el('code', { textContent: entry.key }),
            el('span', { className: 'muted', textContent: statusText })
          ));
          continue;
        }
        const input = el('input', {
          type: entry.secret ? 'password' : 'text',
          value: entry.secret ? '' : (entry.value ?? ''),
          placeholder: entry.secret && entry.configured ? t('secretKeepPlaceholder') : '',
        });
        inputs.set(entry.key, { input, original: entry.value ?? '', secret: entry.secret });
        rows.push(el('label', { className: 'field' }, entry.key, input));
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
              if (res.restartRequested) {
                startReadinessPoll();
              } else {
                feedbackSlot.replaceChildren(alertBox('info', res.message));
              }
            } catch (err) {
              feedbackSlot.replaceChildren(alertBox('error', err.message));
            }
          });
        },
      });

      const form = el('form', {
        onSubmit: async ev => {
          ev.preventDefault();
          feedbackSlot.replaceChildren();
          const changes = {};
          for (const [key, info] of inputs.entries()) {
            if (info.secret ? info.input.value !== '' : info.input.value !== info.original) {
              changes[key] = info.input.value;
            }
          }
          await runLocked(saveBtn, async () => {
            try {
              const res = await apiRequest('/api/environment', {
                method: 'POST',
                body: { expectedRevision: state.revision, changes, acknowledged: ack.checked },
              });
              feedbackSlot.replaceChildren(
                alertBox('success', res.message || t('restartHintAfterSave')),
                alertBox('info', t('restartHintAfterSave'))
              );
              await loadEnv();
            } catch (err) {
              feedbackSlot.replaceChildren(alertBox('error', err.message));
            }
          });
        },
      },
      el('p', { className: 'muted', textContent: t('envRevision', { revision: state.revision }) }),
      ...rows,
      el('label', { className: 'inline-check' }, ack, ` ${t('acknowledgeEnvRestart')}`),
      el('div', { className: 'actions' }, saveBtn, restartBtn));

      formSlot.replaceChildren(form);
    } catch (err) {
      if (err.status === 404) {
        formSlot.replaceChildren(alertBox('info', t('envUnavailable')));
      } else {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  await Promise.all([loadVersion(false), loadEnv()]);
}
