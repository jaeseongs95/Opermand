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

const ENV_GROUP_ORDER = [
  { id: 'general', titleKey: 'envGroupGeneral' },
  { id: 'security', titleKey: 'envGroupSecurity' },
  { id: 'transfer', titleKey: 'envGroupTransfer' },
  { id: 'capacity', titleKey: 'envGroupCapacity' },
  { id: 'other', titleKey: 'envGroupOther' },
];

const ENV_FIELD_META = {
  BRIDGE_DISPLAY_NAME: { group: 'general', kind: 'text', defaultVal: '' },
  BRIDGE_TARGET_DISPLAY_NAME: { group: 'general', kind: 'text', defaultVal: '' },
  BRIDGE_DEFAULT_TARGET: { group: 'general', kind: 'text', defaultVal: '' },
  BRIDGE_UI_ENABLED: { group: 'general', kind: 'bool', defaultVal: 'false' },
  BRIDGE_UI_TOOL_PREFIX: { group: 'general', kind: 'text', defaultVal: 'opermand_' },
  BRIDGE_SOURCE_URL: { group: 'general', kind: 'url', defaultVal: '' },

  BRIDGE_HOST_KEY_MODE: { group: 'security', kind: 'hostKey', defaultVal: 'strict' },
  BRIDGE_STEP_UP_WINDOW_SECONDS: { group: 'security', kind: 'seconds', defaultVal: '900' },
  BRIDGE_ADMIN_SESSION_IDLE_SECONDS: { group: 'security', kind: 'seconds', defaultVal: '1800' },
  BRIDGE_ADMIN_SESSION_MAX_SECONDS: { group: 'security', kind: 'seconds', defaultVal: '86400' },

  BRIDGE_TRANSFER_MAX_BYTES: { group: 'transfer', kind: 'bytes', defaultVal: '67108864' },
  BRIDGE_TRANSFER_BUDGET_BYTES: { group: 'transfer', kind: 'bytes', defaultVal: '536870912' },
  BRIDGE_UPLOAD_SOURCE_HOSTS: { group: 'transfer', kind: 'text', defaultVal: '' },

  BRIDGE_REQUEST_CAPACITY: { group: 'capacity', kind: 'int', defaultVal: '100' },
  BRIDGE_QUEUE_CAPACITY: { group: 'capacity', kind: 'int', defaultVal: '' },
  BRIDGE_MAX_CONCURRENCY: { group: 'capacity', kind: 'int', defaultVal: '' },
};

function formatSecondsHint(raw) {
  if (raw == null || String(raw).trim() === '') return '';
  const n = Number(raw);
  if (!Number.isFinite(n) || !Number.isInteger(n) || n < 0) return '';
  if (n < 60) return t('envDurationSec', { n });
  if (n < 3600) {
    const m = Math.floor(n / 60);
    const s = n % 60;
    return s === 0 ? t('envDurationMin', { m }) : t('envDurationMinSec', { m, s });
  }
  if (n < 86400) {
    const h = Math.floor(n / 3600);
    const m = Math.floor((n % 3600) / 60);
    return m === 0 ? t('envDurationHour', { h }) : t('envDurationHourMin', { h, m });
  }
  const d = Math.floor(n / 86400);
  const h = Math.floor((n % 86400) / 3600);
  return h === 0 ? t('envDurationDay', { d }) : t('envDurationDayHour', { d, h });
}

function formatBytesHint(raw) {
  if (raw == null || String(raw).trim() === '') return '';
  const n = Number(raw);
  if (!Number.isFinite(n) || n <= 0) return '';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  let value = n;
  let idx = 0;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx++;
  }
  const formatted = idx === 0 || Number.isInteger(value) ? String(value) : value.toFixed(1);
  return `${formatted} ${units[idx]}`;
}

function formatUnitHint(kind, raw) {
  if (kind === 'seconds') return formatSecondsHint(raw);
  if (kind === 'bytes') return formatBytesHint(raw);
  return '';
}

function fieldLabel(key) {
  const i18nKey = `envKey_${key}_label`;
  const val = t(i18nKey);
  return val === i18nKey ? key : val;
}

function fieldDesc(key) {
  const i18nKey = `envKey_${key}_desc`;
  const val = t(i18nKey);
  return val === i18nKey ? '' : val;
}

function defaultPlaceholder(meta) {
  if (!meta?.defaultVal) return '';
  const unit = formatUnitHint(meta.kind, meta.defaultVal);
  const display = unit ? `${meta.defaultVal} (${unit})` : meta.defaultVal;
  return t('envDefaultHint', { value: display });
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

export async function renderBridgeView(root, { registerCleanup, isStale = () => false, session = null } = {}) {
  const feedbackSlot = el('div', { 'aria-live': 'polite' });
  const versionSlot = el('div', {}, createLoadingState());
  const editorSlot = el('div', {}, createLoadingState());
  let activeTabKey = 'general';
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
    editorSlot
  );

  function showStepUpPrompt(retryFn) {
    const authMode = session?.mode || 'token';
    if (authMode === 'oidc') {
      feedbackSlot.replaceChildren(
        el('div', { className: 'alert error', role: 'alert' },
          el('p', { textContent: t('stepUpOidcHint') }),
          el('a', { className: 'btn small', href: '/oauth2/authorization/oidc?stepUp=1', textContent: t('stepUpOidcAction') })
        )
      );
      feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
      return;
    }
    const tokenInput = el('input', {
      type: 'password',
      placeholder: t('stepUpTokenPlaceholder'),
      'aria-label': t('stepUpTokenPlaceholder'),
    });
    attachImeSafeEnter(tokenInput);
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
    feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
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
                showStepUpPrompt(performUpdate);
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
        el('div', { className: 'row env-version-row' },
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

  function buildControl(entry, meta) {
    const original = entry.secret ? '' : (entry.value ?? '');
    if (meta.kind === 'bool') {
      const select = el('select', { className: 'env-control' },
        el('option', { value: '', textContent: t('envInheritDefaultOption', { value: meta.defaultVal }) }),
        el('option', { value: 'true', textContent: t('envBoolTrue') }),
        el('option', { value: 'false', textContent: t('envBoolFalse') })
      );
      select.value = original === 'true' || original === 'false' ? original : '';
      return { control: select, original: select.value };
    }
    if (meta.kind === 'hostKey') {
      const normalized = original.toLowerCase();
      const select = el('select', { className: 'env-control' },
        el('option', { value: '', textContent: t('envInheritDefaultOption', { value: meta.defaultVal }) }),
        el('option', { value: 'strict', textContent: t('envHostKeyStrict') }),
        el('option', { value: 'tofu', textContent: t('envHostKeyTofu') })
      );
      select.value = normalized === 'strict' || normalized === 'tofu' ? normalized : '';
      return { control: select, original: select.value };
    }
    const isNumeric = meta.kind === 'seconds' || meta.kind === 'bytes' || meta.kind === 'int';
    const input = el('input', {
      className: 'env-control',
      type: entry.secret ? 'password' : (meta.kind === 'url' ? 'url' : 'text'),
      inputMode: isNumeric ? 'numeric' : undefined,
      value: original,
      placeholder: entry.secret && entry.configured ? t('secretKeepPlaceholder') : defaultPlaceholder(meta),
      spellcheck: false,
      autocomplete: 'off',
    });
    attachImeSafeEnter(input);
    return { control: input, original };
  }

  async function loadEnv() {
    try {
      const state = await apiRequest('/api/environment');
      if (isStale()) return;

      const inputs = new Map();
      const groupedEntries = new Map(ENV_GROUP_ORDER.map(g => [g.id, []]));
      const readonlyEntries = [];

      for (const entry of state.entries ?? []) {
        if (!entry.editable) {
          readonlyEntries.push(entry);
          continue;
        }
        const meta = ENV_FIELD_META[entry.key] ?? { group: 'other', kind: 'text', defaultVal: '' };
        const bucket = groupedEntries.get(meta.group) ?? groupedEntries.get('other');
        bucket.push({ entry, meta });
      }

      const ack = el('input', { type: 'checkbox' });
      const dirtyBadge = el('span', { className: 'pill warn', hidden: true });
      const tabDirtyCounts = new Map();

      const discardBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('envDiscardChanges'),
        hidden: true,
        onClick: () => {
          for (const info of inputs.values()) {
            info.control.value = info.original;
            info.syncFieldUi();
          }
          updateDirtyState();
        },
      });

      function computeChanges() {
        const changes = {};
        for (const [key, info] of inputs.entries()) {
          if (info.secret ? info.control.value !== '' : info.control.value !== info.original) {
            changes[key] = info.control.value;
          }
        }
        return changes;
      }

      function updateDirtyState() {
        const changes = computeChanges();
        const count = Object.keys(changes).length;
        if (count > 0) {
          dirtyBadge.textContent = t('unsavedChanges', { count });
          dirtyBadge.hidden = false;
          discardBtn.hidden = false;
        } else {
          dirtyBadge.hidden = true;
          discardBtn.hidden = true;
        }
        const perGroup = new Map();
        for (const key of Object.keys(changes)) {
          const info = inputs.get(key);
          if (info) {
            perGroup.set(info.groupId, (perGroup.get(info.groupId) ?? 0) + 1);
          }
        }
        for (const [groupId, badge] of tabDirtyCounts.entries()) {
          const n = perGroup.get(groupId) ?? 0;
          badge.textContent = String(n);
          badge.hidden = n === 0;
        }
      }

      const fieldRecords = [];
      const tabSpecs = [];

      for (const group of ENV_GROUP_ORDER) {
        const items = groupedEntries.get(group.id) ?? [];
        if (items.length === 0) continue;

        const grid = el('div', { className: 'env-grid' });
        const groupCards = [];

        for (const { entry, meta } of items) {
          const title = fieldLabel(entry.key);
          const desc = fieldDesc(entry.key);
          const { control, original } = buildControl(entry, meta);
          const modPill = el('span', { className: 'pill warn env-mod-pill', textContent: t('envModifiedBadge'), hidden: true });
          const liveHint = el('span', { className: 'env-live-hint' });

          function syncFieldUi() {
            const dirty = entry.secret ? control.value !== '' : control.value !== original;
            card.classList.toggle('is-dirty', dirty);
            modPill.hidden = !dirty;
            const effectiveRaw = control.value !== '' ? control.value : meta.defaultVal;
            const formatted = formatUnitHint(meta.kind, effectiveRaw);
            liveHint.textContent = formatted ? `≈ ${formatted}` : '';
            liveHint.hidden = !formatted;
          }

          const card = el('div', { className: 'env-field-card' },
            el('label', { className: 'field env-field' },
              el('span', { className: 'env-field-head' },
                el('span', { className: 'env-field-title', textContent: title }),
                modPill
              ),
              el('span', { className: 'env-field-meta' },
                el('code', { className: 'env-field-key', textContent: entry.key }),
                liveHint
              ),
              control,
              desc ? el('span', { className: 'env-field-desc', textContent: desc }) : null
            )
          );

          const evtName = control.tagName === 'SELECT' ? 'change' : 'input';
          control.addEventListener(evtName, () => {
            syncFieldUi();
            updateDirtyState();
          });

          syncFieldUi();
          inputs.set(entry.key, { control, original, secret: entry.secret, groupId: group.id, syncFieldUi });
          const searchText = `${entry.key} ${title} ${desc}`.toLowerCase();
          fieldRecords.push({ card, searchText, groupId: group.id });
          groupCards.push(card);
          grid.append(card);
        }

        const panel = el('div', {
          className: 'env-tabpanel',
          id: `env-panel-${group.id}`,
          role: 'tabpanel',
          'aria-labelledby': `env-tab-${group.id}`,
        },
        el('h3', { className: 'env-panel-heading', textContent: t(group.titleKey) }),
        grid);

        tabSpecs.push({
          key: group.id,
          label: t(group.titleKey),
          panel,
          cards: groupCards,
          editable: true,
        });
      }

      if (readonlyEntries.length > 0) {
        const configuredSecrets = readonlyEntries.filter(e => e.secret && e.configured).length;
        const readonlyGrid = el('div', { className: 'env-readonly-grid' },
          ...readonlyEntries.map(entry => {
            let pill;
            if (entry.secret) {
              pill = entry.configured
                ? makeStatusPill('completed', t('secretConfigured'))
                : el('span', { className: 'pill', textContent: t('secretUnset') });
            } else {
              pill = el('span', { className: 'pill env-terminal-pill', textContent: t('terminalOnly') });
            }
            return el('div', { className: 'env-readonly-item' },
              el('code', { className: 'env-readonly-key', textContent: entry.key }),
              pill
            );
          })
        );
        const readonlyPanel = el('div', {
          className: 'env-tabpanel',
          id: 'env-panel-readonly',
          role: 'tabpanel',
          'aria-labelledby': 'env-tab-readonly',
        },
        el('div', { className: 'env-readonly-header' },
          el('h3', { className: 'env-panel-heading', textContent: t('envReadonlySection') }),
          el('span', {
            className: 'muted small-meta',
            textContent: t('envReadonlySummary', { total: readonlyEntries.length, configuredSecrets }),
          })
        ),
        readonlyGrid);

        tabSpecs.push({
          key: 'readonly',
          label: t('envReadonlySection'),
          panel: readonlyPanel,
          cards: [],
          editable: false,
        });
      }

      if (!tabSpecs.some(spec => spec.key === activeTabKey)) {
        activeTabKey = tabSpecs[0]?.key ?? 'general';
      }

      const emptyFilterSlot = el('div', { className: 'env-filter-empty', hidden: true });
      const filterInput = el('input', {
        type: 'search',
        className: 'env-filter-input',
        placeholder: t('envFilterPlaceholder'),
        'aria-label': t('envFilterLabel'),
      });
      attachImeSafeEnter(filterInput);

      const tabButtons = new Map();

      function syncPanelVisibility() {
        const query = filterInput.value.trim().toLowerCase();
        if (!query) {
          emptyFilterSlot.hidden = true;
          emptyFilterSlot.replaceChildren();
          for (const rec of fieldRecords) {
            rec.card.hidden = false;
          }
          for (const spec of tabSpecs) {
            const selected = spec.key === activeTabKey;
            spec.panel.hidden = !selected;
          }
          return;
        }
        let visibleCount = 0;
        for (const rec of fieldRecords) {
          const match = rec.searchText.includes(query);
          rec.card.hidden = !match;
          if (match) visibleCount++;
        }
        for (const spec of tabSpecs) {
          if (!spec.editable) {
            spec.panel.hidden = true;
          } else {
            spec.panel.hidden = spec.cards.every(c => c.hidden);
          }
        }
        if (visibleCount === 0) {
          const clearBtn = el('button', {
            type: 'button',
            className: 'btn secondary small',
            textContent: t('envFilterClear'),
            onClick: () => {
              filterInput.value = '';
              syncPanelVisibility();
              filterInput.focus();
            },
          });
          emptyFilterSlot.replaceChildren(
            alertBox('info', t('envFilterEmpty', { query: filterInput.value.trim() })),
            el('div', { className: 'actions' }, clearBtn)
          );
          emptyFilterSlot.hidden = false;
        } else {
          emptyFilterSlot.hidden = true;
          emptyFilterSlot.replaceChildren();
        }
      }

      function selectTab(nextKey, { focusTab = false } = {}) {
        activeTabKey = nextKey;
        if (filterInput.value.trim()) {
          filterInput.value = '';
        }
        for (const spec of tabSpecs) {
          const selected = spec.key === nextKey;
          const btn = tabButtons.get(spec.key);
          if (btn) {
            btn.setAttribute('aria-selected', selected ? 'true' : 'false');
            btn.tabIndex = selected ? 0 : -1;
            if (selected && focusTab) btn.focus();
          }
        }
        syncPanelVisibility();
      }

      const tablist = el('div', {
        className: 'servers-tablist env-tablist',
        role: 'tablist',
        'aria-label': t('envEditableSection'),
      }, ...tabSpecs.map((spec, idx) => {
        const countBadge = spec.editable
          ? el('span', { className: 'env-tab-count', hidden: true })
          : null;
        if (countBadge) {
          tabDirtyCounts.set(spec.key, countBadge);
        }
        const btn = el('button', {
          type: 'button',
          role: 'tab',
          className: 'tab-btn env-tab-btn',
          id: `env-tab-${spec.key}`,
          'aria-controls': `env-panel-${spec.key}`,
          onClick: () => selectTab(spec.key),
          onKeydown: ev => {
            let nextIdx = null;
            if (ev.key === 'ArrowRight') nextIdx = (idx + 1) % tabSpecs.length;
            else if (ev.key === 'ArrowLeft') nextIdx = (idx - 1 + tabSpecs.length) % tabSpecs.length;
            else if (ev.key === 'Home') nextIdx = 0;
            else if (ev.key === 'End') nextIdx = tabSpecs.length - 1;
            if (nextIdx !== null) {
              ev.preventDefault();
              selectTab(tabSpecs[nextIdx].key, { focusTab: true });
            }
          },
        }, el('span', { textContent: spec.label }), countBadge);
        tabButtons.set(spec.key, btn);
        return btn;
      }));

      filterInput.addEventListener('input', syncPanelVisibility);
      selectTab(activeTabKey);

      async function performRestart() {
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
          if (isStale()) return;
          if (err.code === 'OWNER_REAUTH_REQUIRED') {
            showStepUpPrompt(performRestart);
          } else {
            feedbackSlot.replaceChildren(alertBox('error', err.message));
          }
        }
      }

      const saveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('save') });
      const restartBtn = el('button', {
        type: 'button',
        className: 'btn secondary',
        textContent: t('restart'),
        onClick: async () => {
          feedbackSlot.replaceChildren();
          await runLocked(restartBtn, performRestart);
        },
      });

      async function performSave(changes) {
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
          if (isStale()) return;
          if (err.code === 'OWNER_REAUTH_REQUIRED') {
            showStepUpPrompt(() => performSave(changes));
          } else {
            feedbackSlot.replaceChildren(alertBox('error', err.message));
          }
        }
      }

      const revShort = state.revision ? state.revision.slice(0, 12) : '—';
      const form = el('form', {
        className: 'env-form',
        onSubmit: async ev => {
          ev.preventDefault();
          feedbackSlot.replaceChildren();
          const changes = computeChanges();
          if (Object.keys(changes).length === 0) {
            feedbackSlot.replaceChildren(alertBox('info', t('noChangesToSave')));
            return;
          }
          await runLocked(saveBtn, () => performSave(changes));
        },
      },
      el('div', { className: 'env-toolbar' },
        el('div', { className: 'env-toolbar-heading' },
          el('div', { className: 'actions inline-controls' },
            el('h2', { className: 'env-section-title', textContent: t('envEditableSection') }),
            el('code', {
              className: 'env-rev-badge',
              title: t('envRevision', { revision: state.revision }),
              textContent: t('envRevisionShort', { short: revShort }),
            }),
            dirtyBadge
          ),
          el('p', { className: 'muted small-meta env-section-sub', textContent: t('envEditableSubtitle') })
        ),
        el('div', { className: 'env-toolbar-search' }, filterInput)
      ),
      emptyFilterSlot,
      ...tabSpecs.map(s => s.panel),
      el('div', { className: 'env-sticky-bar' },
        el('label', { className: 'inline-check env-ack-check' }, ack, ` ${t('acknowledgeEnvRestart')}`),
        el('div', { className: 'actions env-sticky-actions' }, discardBtn, saveBtn, restartBtn)
      ));

      editorSlot.replaceChildren(
        tablist,
        el('section', { className: 'card env-editor-card' }, form)
      );
    } catch (err) {
      if (isStale()) return;
      if (err.status === 404) {
        editorSlot.replaceChildren(el('section', { className: 'card' }, alertBox('info', t('envUnavailable'))));
      } else {
        feedbackSlot.replaceChildren(alertBox('error', err.message));
      }
    }
  }

  await Promise.all([loadVersion(false), loadEnv()]);
}
