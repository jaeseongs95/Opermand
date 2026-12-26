import { API_ERROR_CODE, OPERATION_STATE, apiRequest, createLinkedAbortController, isAbortError, probeSession, reauthWithToken } from './api.js';
import {
  ALERT_TONE,
  HOST_KEY_MODE,
  alertBox,
  attachImeSafeEnter,
  createLoadingState,
  createReadinessPoller,
  createTabList,
  el,
  makePageHeader,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showErrorFeedback,
  showToast,
  syncTabSelection,
} from './dom.js';
import { t } from './i18n.js';

export const ENV_GROUP = Object.freeze({
  GENERAL: 'general',
  SECURITY: 'security',
  OAUTH: 'oauth',
  TRANSFER: 'transfer',
  CAPACITY: 'capacity',
  OTHER: 'other',
  READONLY: 'readonly',
});

export const ENV_FIELD_KIND = Object.freeze({
  TEXT: 'text',
  BOOL: 'bool',
  URL: 'url',
  HOST_KEY: 'hostKey',
  SECONDS: 'seconds',
  INT: 'int',
  BYTES: 'bytes',
});

const HIDDEN_DUPLICATE_KEYS = new Set([
  'BRIDGE_ADMIN_SESSION_MAX_SECONDS',
]);

const ENV_GROUP_ORDER = [
  { id: ENV_GROUP.GENERAL, titleKey: 'envGroupGeneral' },
  { id: ENV_GROUP.SECURITY, titleKey: 'envGroupSecurity' },
  { id: ENV_GROUP.OAUTH, titleKey: 'envGroupOAuth' },
  { id: ENV_GROUP.TRANSFER, titleKey: 'envGroupTransfer' },
  { id: ENV_GROUP.CAPACITY, titleKey: 'envGroupCapacity' },
  { id: ENV_GROUP.OTHER, titleKey: 'envGroupOther' },
];

const ENV_FIELD_META = {
  BRIDGE_DISPLAY_NAME: { group: ENV_GROUP.GENERAL, kind: ENV_FIELD_KIND.TEXT, defaultVal: '' },
  BRIDGE_TARGET_DISPLAY_NAME: { group: ENV_GROUP.GENERAL, kind: ENV_FIELD_KIND.TEXT, defaultVal: '' },
  BRIDGE_DEFAULT_TARGET: { group: ENV_GROUP.GENERAL, kind: ENV_FIELD_KIND.TEXT, defaultVal: '' },
  BRIDGE_UI_ENABLED: { group: ENV_GROUP.GENERAL, kind: ENV_FIELD_KIND.BOOL, defaultVal: 'false' },
  BRIDGE_UI_TOOL_PREFIX: { group: ENV_GROUP.GENERAL, kind: ENV_FIELD_KIND.TEXT, defaultVal: 'opermand_' },
  BRIDGE_SOURCE_URL: { group: ENV_GROUP.GENERAL, kind: ENV_FIELD_KIND.URL, defaultVal: '' },

  BRIDGE_HOST_KEY_MODE: { group: ENV_GROUP.SECURITY, kind: ENV_FIELD_KIND.HOST_KEY, defaultVal: HOST_KEY_MODE.STRICT },
  BRIDGE_STEP_UP_WINDOW_SECONDS: { group: ENV_GROUP.SECURITY, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '900' },
  BRIDGE_ADMIN_SESSION_IDLE_SECONDS: { group: ENV_GROUP.SECURITY, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '1800' },

  BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '900' },
  BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '2592000' },
  BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '120' },
  BRIDGE_OAUTH_HANDOFF_TTL_SECONDS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '300' },
  BRIDGE_OAUTH_DCR_ENABLED: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.BOOL, defaultVal: 'false' },
  BRIDGE_OAUTH_DCR_MAX_CLIENTS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.INT, defaultVal: '100' },
  BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.SECONDS, defaultVal: '604800' },
  BRIDGE_OAUTH_DCR_REDIRECT_HOSTS: { group: ENV_GROUP.OAUTH, kind: ENV_FIELD_KIND.TEXT, defaultVal: '' },

  BRIDGE_TRANSFER_MAX_BYTES: { group: ENV_GROUP.TRANSFER, kind: ENV_FIELD_KIND.BYTES, defaultVal: '67108864' },
  BRIDGE_TRANSFER_BUDGET_BYTES: { group: ENV_GROUP.TRANSFER, kind: ENV_FIELD_KIND.BYTES, defaultVal: '536870912' },
  BRIDGE_UPLOAD_SOURCE_HOSTS: { group: ENV_GROUP.TRANSFER, kind: ENV_FIELD_KIND.TEXT, defaultVal: '' },

  BRIDGE_REQUEST_CAPACITY: { group: ENV_GROUP.CAPACITY, kind: ENV_FIELD_KIND.INT, defaultVal: '100' },
  BRIDGE_QUEUE_CAPACITY: { group: ENV_GROUP.CAPACITY, kind: ENV_FIELD_KIND.INT, defaultVal: '' },
  BRIDGE_MAX_CONCURRENCY: { group: ENV_GROUP.CAPACITY, kind: ENV_FIELD_KIND.INT, defaultVal: '' },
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
  if (kind === ENV_FIELD_KIND.SECONDS) return formatSecondsHint(raw);
  if (kind === ENV_FIELD_KIND.BYTES) return formatBytesHint(raw);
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

const ENV_ERROR_KEYS = {
  ENV_ACKNOWLEDGEMENT_REQUIRED: 'envErrAckRequired',
  ENV_REVISION_CONFLICT: 'envErrRevisionConflict',
  ENV_KEY_REMOVED: 'envErrKeyRemoved',
  ENV_KEY_DISALLOWED: 'envErrKeyDisallowed',
  ENV_KEY_READ_ONLY: 'envErrKeyReadOnly',
  INVALID_OPERATION_INPUT: 'envErrInvalidInput',
};

function formatEnvError(err) {
  const code = typeof err?.code === 'string' ? err.code : '';
  if (code && Object.hasOwn(ENV_ERROR_KEYS, code)) {
    return t(ENV_ERROR_KEYS[code]);
  }
  return err?.message || t('requestFailed');
}

function defaultPlaceholder(meta) {
  if (!meta?.defaultVal) return '';
  const unit = formatUnitHint(meta.kind, meta.defaultVal);
  const display = unit ? `${meta.defaultVal} (${unit})` : meta.defaultVal;
  return t('envDefaultHint', { value: display });
}

/**
 * @param {any} root
 * @param {{
 *   registerCleanup?: (fn: () => void) => void,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   initialTab?: string | null,
 * }} [options]
 */
export async function renderBridgeView(
  root,
  { registerCleanup, isStale = () => false, signal = undefined, session = null, onSessionUpdated = null, initialTab = null } = {}
) {
  const feedbackSlot = el('div', { className: 'card-feedback' });
  const editorSlot = el('div', {}, createLoadingState());
  let activeTabKey = initialTab || ENV_GROUP.GENERAL;
  let loadSeq = 0;
  let loadAbort = null;
  const poller = createReadinessPoller({
    root,
    feedbackSlot,
    probeSession,
    onOnline: () => loadEnv(),
    onError: msg => showErrorFeedback(feedbackSlot, msg),
    isStale,
  });
  registerCleanup?.(() => {
    loadAbort?.controller.abort();
    loadAbort = null;
    poller.stop();
  });

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({ title: t('envTitle'), subtitle: t('envSubtitle') }),
      feedbackSlot
    ),
    editorSlot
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

  function startReadinessPoll(opts) {
    poller.start(opts);
  }

  /**
   * @param {{ key?: string, value?: string, secret?: boolean, configured?: boolean, editable?: boolean }} entry
   * @param {any} meta
   */
  function buildControl(entry, meta) {
    const original = entry.secret ? '' : (entry.value ?? '');
    if (meta.kind === ENV_FIELD_KIND.BOOL) {
      const select = el('select', { className: 'env-control' },
        el('option', { value: '', textContent: t('envInheritDefaultOption', { value: meta.defaultVal }) }),
        el('option', { value: 'true', textContent: t('envBoolTrue') }),
        el('option', { value: 'false', textContent: t('envBoolFalse') })
      );
      select.value = original === 'true' || original === 'false' ? original : '';
      return { control: select, original: select.value };
    }
    if (meta.kind === ENV_FIELD_KIND.HOST_KEY) {
      const normalized = original.toLowerCase();
      const select = el('select', { className: 'env-control' },
        el('option', { value: '', textContent: t('envInheritDefaultOption', { value: meta.defaultVal }) }),
        el('option', { value: HOST_KEY_MODE.STRICT, textContent: t('envHostKeyStrict') }),
        el('option', { value: HOST_KEY_MODE.TOFU, textContent: t('envHostKeyTofu') })
      );
      select.value = normalized === HOST_KEY_MODE.STRICT || normalized === HOST_KEY_MODE.TOFU ? normalized : '';
      return { control: select, original: select.value };
    }
    const isNumeric = meta.kind === ENV_FIELD_KIND.SECONDS || meta.kind === ENV_FIELD_KIND.BYTES || meta.kind === ENV_FIELD_KIND.INT;
    const input = el('input', {
      className: 'env-control',
      type: entry.secret ? 'password' : (meta.kind === ENV_FIELD_KIND.URL ? 'url' : 'text'),
      inputMode: isNumeric ? 'numeric' : undefined,
      value: original,
      placeholder: entry.secret && entry.configured ? t('secretKeepPlaceholder') : defaultPlaceholder(meta),
      spellcheck: false,
      autocomplete: entry.secret ? 'new-password' : 'off',
    });
    attachImeSafeEnter(input);
    return { control: input, original };
  }

  async function loadEnv() {
    const seq = ++loadSeq;
    loadAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    loadAbort = linked;
    try {
      const state = await apiRequest('/api/environment', { signal: linked.signal });
      if (isStale() || seq !== loadSeq) return;

      const inputs = new Map();
      const groupedEntries = new Map(ENV_GROUP_ORDER.map(g => [g.id, []]));
      /** @type {Array<{ key: string, value?: string, secret?: boolean, configured?: boolean, editable?: boolean }>} */
      const readonlyEntries = [];

      for (const entry of state.entries ?? []) {
        if (!entry.editable) {
          readonlyEntries.push(entry);
          continue;
        }
        if (HIDDEN_DUPLICATE_KEYS.has(entry.key)) {
          continue;
        }
        const meta = Object.hasOwn(ENV_FIELD_META, entry.key)
          ? ENV_FIELD_META[entry.key]
          : { group: ENV_GROUP.OTHER, kind: ENV_FIELD_KIND.TEXT, defaultVal: '' };
        const bucket = groupedEntries.get(meta.group) ?? groupedEntries.get(ENV_GROUP.OTHER);
        bucket.push({ entry, meta });
      }

      const ack = el('input', { type: 'checkbox' });
      const ackHint = el('span', { className: 'muted small-meta env-ack-hint', textContent: t('envAckRequiredHint') });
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

        let groupScopeNote = null;
        if (group.id === ENV_GROUP.SECURITY) {
          groupScopeNote = el('div', { className: 'env-scope-note' },
            el('span', { className: 'muted small-meta', textContent: t('envSessionMaxManagedBanner') }),
            el('a', {
              className: 'link small-link',
              href: '/sessions',
              'data-nav-path': '/sessions',
              textContent: t('envOpenSessionsLink'),
            })
          );
        } else if (group.id === ENV_GROUP.CAPACITY) {
          groupScopeNote = el('div', { className: 'env-scope-note' },
            el('span', { className: 'muted small-meta', textContent: t('envCapacityScopeBanner') }),
            el('a', {
              className: 'link small-link',
              href: '/servers?tab=capacity',
              'data-nav-path': '/servers?tab=capacity',
              textContent: t('envOpenTargetCapacityLink'),
            })
          );
        }

        const panel = el('div', {
          className: 'env-tabpanel',
          id: `env-panel-${group.id}`,
          role: 'tabpanel',
          'aria-labelledby': `env-tab-${group.id}`,
        },
        el('h3', { className: 'env-panel-heading', textContent: t(group.titleKey) }),
        groupScopeNote,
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
                ? makeStatusPill(OPERATION_STATE.COMPLETED, t('secretConfigured'))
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
          key: ENV_GROUP.READONLY,
          label: t('envReadonlySection'),
          panel: readonlyPanel,
          cards: [],
          editable: false,
        });
      }

      if (!tabSpecs.some(spec => spec.key === activeTabKey)) {
        activeTabKey = tabSpecs[0]?.key ?? ENV_GROUP.GENERAL;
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
            alertBox(ALERT_TONE.INFO, t('envFilterEmpty', { query: filterInput.value.trim() })),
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
        syncTabSelection(tabSpecs, tabButtons, nextKey, { focusTab, togglePanels: false });
        syncPanelVisibility();
      }

      const { tablist, buttons: builtTabButtons } = createTabList({
        specs: tabSpecs,
        label: t('envEditableSection'),
        idPrefix: 'env',
        className: 'servers-tablist env-tablist',
        buttonClassName: 'tab-btn env-tab-btn',
        onSelect: selectTab,
        renderButtonChildren: spec => {
          const countBadge = spec.editable
            ? el('span', { className: 'env-tab-count', hidden: true })
            : null;
          if (countBadge) {
            tabDirtyCounts.set(spec.key, countBadge);
          }
          return [el('span', { textContent: spec.label }), countBadge];
        },
      });
      for (const [k, btn] of builtTabButtons) {
        tabButtons.set(k, btn);
      }

      filterInput.addEventListener('input', syncPanelVisibility);
      selectTab(activeTabKey);

      async function performRestart() {
        try {
          /** @type {{ restartRequested?: boolean, message?: string }} */
          const res = await apiRequest('/api/environment/restart', {
            method: 'POST',
            body: { expectedRevision: state.revision, acknowledged: ack.checked },
          });
          if (isStale()) return;
          if (res.restartRequested) {
            startReadinessPoll();
          } else {
            feedbackSlot.replaceChildren(alertBox(ALERT_TONE.INFO, res.message));
          }
        } catch (err) {
          if (isStale()) return;
          if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
            await showStepUpPrompt(performRestart, [restartBtn, saveBtn]);
          } else {
            showErrorFeedback(feedbackSlot, formatEnvError(err));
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
          if (!ack.checked) {
            feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('envErrAckRequired')));
            ack.focus?.();
            return;
          }
          await runLocked(restartBtn, performRestart, { syncDisabled: syncActionAvailability });
        },
      });

      function syncActionAvailability() {
        const ready = ack.checked;
        saveBtn.disabled = !ready;
        restartBtn.disabled = !ready;
        ackHint.hidden = ready;
      }

      ack.addEventListener('change', syncActionAvailability);
      syncActionAvailability();

      async function performSave(changes) {
        try {
          const res = await apiRequest('/api/environment', {
            method: 'POST',
            body: { expectedRevision: state.revision, changes, acknowledged: ack.checked },
          });
          if (isStale()) return;
          const msg = res.message || t('restartHintAfterSave');
          feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
          showToast(msg, ALERT_TONE.SUCCESS);
          await loadEnv();
        } catch (err) {
          if (isStale()) return;
          if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
            await showStepUpPrompt(() => performSave(changes), [saveBtn, restartBtn]);
          } else {
            showErrorFeedback(feedbackSlot, formatEnvError(err));
          }
        }
      }

      const revShort = state.revision ? state.revision.slice(0, 12) : '—';
      const form = el('form', {
        className: 'env-form',
        onSubmit: async ev => {
          ev.preventDefault();
          feedbackSlot.replaceChildren();
          if (!ack.checked) {
            feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('envErrAckRequired')));
            ack.focus?.();
            return;
          }
          const changes = computeChanges();
          if (Object.keys(changes).length === 0) {
            feedbackSlot.replaceChildren(alertBox(ALERT_TONE.INFO, t('noChangesToSave')));
            return;
          }
          await runLocked(saveBtn, () => performSave(changes), { syncDisabled: syncActionAvailability });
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
        el('div', { className: 'env-ack-group' },
          el('label', { className: 'inline-check env-ack-check' }, ack, ` ${t('acknowledgeEnvRestart')}`),
          ackHint
        ),
        el('div', { className: 'actions env-sticky-actions' }, discardBtn, saveBtn, restartBtn)
      ));

      editorSlot.replaceChildren(
        tablist,
        el('section', { className: 'card env-editor-card' }, form)
      );
    } catch (err) {
      if (isAbortError(err) || isStale() || seq !== loadSeq) return;
      if (err.status === 404) {
        editorSlot.replaceChildren(el('section', { className: 'card' }, alertBox(ALERT_TONE.INFO, t('envUnavailable'))));
      } else {
        const msg = formatEnvError(err);
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, msg));
        const retryBtn = el('button', {
          type: 'button',
          className: 'btn secondary',
          textContent: t('refresh'),
          onClick: () => void runLocked(retryBtn, loadEnv),
        });
        editorSlot.replaceChildren(el('section', { className: 'card' },
          alertBox(ALERT_TONE.ERROR, msg),
          el('div', { className: 'actions inline-controls' }, retryBtn)
        ));
      }
    } finally {
      linked.dispose();
    }
  }

  await loadEnv();
}
