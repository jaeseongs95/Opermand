import {
  API_ERROR_CODE,
  DESKTOP_ADMIN_ACTION,
  DESKTOP_ERROR_CODE,
  DESKTOP_INPUT_ACTION,
  OPERATION_STATE,
  TARGET_OS,
  apiRequest,
  createLinkedAbortController,
  isAbortError,
  probeSession,
  reauthWithToken,
} from './api.js';
import { COMMAND_IMPORT_DRAFT_KEY } from './command-line-import.js';
import { renderCommandPolicyPanel } from './command-policy.js';
import { renderManagedTargetsPanel } from './targets-manage.js';
import {
  ALERT_TONE,
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  makePageHeader,
  mountLiveStepUp,
  runLocked,
  showToast,
} from './dom.js';
import { formatNumber, formatOpState, t } from './i18n.js';

export const SERVER_TAB = Object.freeze({
  TARGETS: 'targets',
  POLICY: 'policy',
  CAPACITY: 'capacity',
  DESKTOP: 'desktop',
});

function hasImportDraft() {
  try {
    return Boolean(globalThis.sessionStorage?.getItem?.(COMMAND_IMPORT_DRAFT_KEY));
  } catch {
    return false;
  }
}

const SPECIAL_KEYSYMS = {
  Enter: 0xff0d,
  Backspace: 0xff08,
  Tab: 0xff09,
  Escape: 0xff1b,
  Delete: 0xffff,
  Insert: 0xff63,
  Home: 0xff50,
  End: 0xff57,
  PageUp: 0xff55,
  PageDown: 0xff56,
  ArrowLeft: 0xff51,
  ArrowUp: 0xff52,
  ArrowRight: 0xff53,
  ArrowDown: 0xff54,
  F1: 0xffbe,
  F2: 0xffbf,
  F3: 0xffc0,
  F4: 0xffc1,
  F5: 0xffc2,
  F6: 0xffc3,
  F7: 0xffc4,
  F8: 0xffc5,
  F9: 0xffc6,
  F10: 0xffc7,
  F11: 0xffc8,
  F12: 0xffc9,
  ' ': 0x0020,
};

const MODIFIER_ONLY_KEYS = new Set([
  'Control', 'Alt', 'Shift', 'Meta', 'CapsLock', 'NumLock', 'ScrollLock', 'Dead', 'Process', 'Unidentified',
]);

const TERMINAL_DESKTOP_STATES = new Set(['closed', OPERATION_STATE.EXPIRED, 'terminated']);
const TERMINAL_DESKTOP_ERROR_CODES = new Set([
  DESKTOP_ERROR_CODE.DESKTOP_EXPIRED,
  DESKTOP_ERROR_CODE.DESKTOP_CLOSED,
  DESKTOP_ERROR_CODE.DESKTOP_STALE_LEASE,
  DESKTOP_ERROR_CODE.DESKTOP_NOT_FOUND,
  DESKTOP_ERROR_CODE.DESKTOP_TRANSPORT_CLOSED,
]);

function domKeyToX11Keysym(key) {
  if (!key || MODIFIER_ONLY_KEYS.has(key)) return null;
  if (Object.hasOwn(SPECIAL_KEYSYMS, key)) return SPECIAL_KEYSYMS[key];
  const chars = [...key];
  if (chars.length !== 1) return null;
  const cp = chars[0].codePointAt(0);
  if ((cp >= 0x20 && cp <= 0x7e) || (cp >= 0xa0 && cp <= 0xff)) return cp;
  if (cp > 0xff && cp <= 0x10ffff) return 0x01000000 | cp;
  return null;
}

function buildKeyboardActions(ev) {
  if (!ev || ev.isComposing || ev.keyCode === 229) return null;
  const keysym = domKeyToX11Keysym(ev.key);
  if (!keysym) return null;
  const mods = [];
  if (ev.ctrlKey) mods.push(0xffe3);
  if (ev.altKey) mods.push(0xffe9);
  if (ev.metaKey) mods.push(0xffeb);
  const isSpecial = ev.key.length > 1;
  if (ev.shiftKey && (isSpecial || ev.ctrlKey || ev.altKey || ev.metaKey)) {
    mods.push(0xffe1);
  }
  const actions = [];
  for (const mod of mods) actions.push({ type: DESKTOP_INPUT_ACTION.KEY, keysym: mod, down: true });
  actions.push({ type: DESKTOP_INPUT_ACTION.KEY, keysym, down: true });
  actions.push({ type: DESKTOP_INPUT_ACTION.KEY, keysym, down: false });
  for (let i = mods.length - 1; i >= 0; i--) actions.push({ type: DESKTOP_INPUT_ACTION.KEY, keysym: mods[i], down: false });
  return actions;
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
export async function renderServersView(
  root,
  { registerCleanup = () => {}, isStale = () => false, signal = undefined, session = null, onSessionUpdated = null, initialTab = null } = {}
) {
  const feedbackSlot = el('div', { 'aria-live': 'polite' });
  const targetsSlot = el('div', {}, createLoadingState());

  const targetsCard = el('section', {
    className: 'card',
    role: 'tabpanel',
    id: 'servers-panel-targets',
    'aria-labelledby': 'servers-tab-targets',
  },
  el('div', { className: 'section-header' }, el('h2', { textContent: t('sectionTargets') })),
  targetsSlot);

  const policyCard = el('section', {
    className: 'card',
    role: 'tabpanel',
    id: 'servers-panel-policy',
    'aria-labelledby': 'servers-tab-policy',
  }, createLoadingState());

  const capacityCard = el('section', {
    className: 'card',
    role: 'tabpanel',
    id: 'servers-panel-capacity',
    'aria-labelledby': 'servers-tab-capacity',
  }, createLoadingState());

  const desktopCard = el('section', {
    className: 'card',
    role: 'tabpanel',
    id: 'servers-panel-desktop',
    'aria-labelledby': 'servers-tab-desktop',
  }, createLoadingState());

  const tabSpecs = [
    { key: SERVER_TAB.TARGETS, label: t('sectionTargets'), panel: targetsCard },
    { key: SERVER_TAB.POLICY, label: t('sectionPolicy'), panel: policyCard },
    { key: SERVER_TAB.CAPACITY, label: t('sectionCapacity'), panel: capacityCard },
    { key: SERVER_TAB.DESKTOP, label: t('sectionDesktop'), panel: desktopCard },
  ];

  const validTabs = new Set(tabSpecs.map(spec => spec.key));
  let activeTab = hasImportDraft()
    ? SERVER_TAB.POLICY
    : (initialTab && validTabs.has(initialTab) ? initialTab : SERVER_TAB.TARGETS);
  const tabButtons = new Map();

  function selectTab(nextKey, { focusTab = false } = {}) {
    activeTab = nextKey;
    for (const spec of tabSpecs) {
      const selected = spec.key === nextKey;
      const btn = tabButtons.get(spec.key);
      if (btn) {
        btn.setAttribute('aria-selected', String(selected));
        btn.tabIndex = selected ? 0 : -1;
        if (selected && focusTab) {
          btn.focus();
        }
      }
      spec.panel.hidden = !selected;
    }
  }

  const tablist = el('div', {
    className: 'servers-tablist',
    role: 'tablist',
    'aria-label': t('serversTitle'),
  }, ...tabSpecs.map((spec, idx) => {
    const btn = el('button', {
      type: 'button',
      role: 'tab',
      className: 'tab-btn',
      id: `servers-tab-${spec.key}`,
      'aria-controls': `servers-panel-${spec.key}`,
      textContent: spec.label,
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
    });
    tabButtons.set(spec.key, btn);
    return btn;
  }));

  selectTab(activeTab);

  root.replaceChildren(
    el('section', { className: 'card' },
      makePageHeader({ title: t('serversTitle'), subtitle: t('serversSubtitle') }),
      feedbackSlot
    ),
    tablist,
    targetsCard,
    policyCard,
    capacityCard,
    desktopCard
  );

  function buildReadOnlyTargetsView(targets) {
    if (!targets.length) {
      return createEmptyState({ title: t('noneText') });
    }
    const cards = el('div', { className: 'target-chip-grid' });
    for (const tgt of targets) {
      const caps = Object.entries(tgt.capabilities || {})
        .filter(([, enabled]) => Boolean(enabled))
        .map(([name]) => name)
        .join(', ');
      cards.append(el('article', { className: 'target-chip' },
        el('div', { className: 'row' },
          el('strong', { textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id }),
          el('span', { className: `pill status-pill ${tgt.enabled ? 'ok' : ''}`, textContent: tgt.enabled ? t('targetEnabledBadge') : t('targetDisabledBadge') })
        ),
        el('p', {
          className: 'muted small-meta',
          textContent: `${tgt.platform || TARGET_OS.LINUX}${tgt.revision ? ` · ${t('targetRevisionLabel', { rev: tgt.revision.slice(0, 12) })}` : ''}`,
        }),
        caps ? el('small', { className: 'muted', textContent: caps }) : null
      ));
    }
    return el('div', {},
      el('p', { className: 'muted small-meta', textContent: t('registeredTargets', { count: targets.length }) }),
      cards
    );
  }

  function renderCapacityPanel(cap, targets) {
    let capacityVersion = cap.version;
    let metricsSeq = 0;
    let metricsAbort = null;
    const capStatus = el('div', { 'aria-live': 'polite' });
    const saveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('saveCapacity') });
    const refreshLiveBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('capacityRefreshLive'),
    });

    const existingMap = new Map((cap.targets ?? []).map(entry => [entry.targetId, entry]));
    const overrideInputs = new Map();
    const liveCells = new Map();
    const lastMetricsByTarget = new Map();
    const tableBody = el('tbody');

    function effectiveLimit(rawInput, fallbackGlobal) {
      const trimmed = rawInput.value.trim();
      const parsed = trimmed === '' ? Number(fallbackGlobal) : Number(trimmed);
      return Number.isFinite(parsed) && parsed > 0 ? parsed : (fallbackGlobal ?? '—');
    }

    function updateLiveCell(targetId) {
      const cell = liveCells.get(targetId);
      const pair = overrideInputs.get(targetId);
      if (!cell || !pair) return;
      const metrics = lastMetricsByTarget.get(targetId);
      const queueLimit = effectiveLimit(pair.qOv, cap.queueCapacity);
      const concurrencyLimit = effectiveLimit(pair.cOv, cap.maxConcurrency);
      if (!metrics) {
        cell.textContent = '—';
        return;
      }
      cell.textContent = t('capacityLiveCounts', {
        queued: formatNumber(metrics.queued ?? 0),
        queueLimit: typeof queueLimit === 'number' ? formatNumber(queueLimit) : String(queueLimit),
        running: formatNumber(metrics.running ?? 0),
        concurrencyLimit: typeof concurrencyLimit === 'number' ? formatNumber(concurrencyLimit) : String(concurrencyLimit),
      });
    }

    async function loadLiveTargetMetrics() {
      if (!targets.length) return;
      const seq = ++metricsSeq;
      metricsAbort?.controller.abort();
      const linked = createLinkedAbortController(signal);
      metricsAbort = linked;
      try {
        const settled = await Promise.allSettled(
          targets.map(tgt => apiRequest(`/api/automation-metrics?target=${encodeURIComponent(tgt.id)}`, { signal: linked.signal }))
        );
        if (isStale() || seq !== metricsSeq) return;
        targets.forEach((tgt, idx) => {
          const res = settled[idx];
          if (res.status === 'fulfilled' && res.value) {
            lastMetricsByTarget.set(tgt.id, res.value);
          }
          updateLiveCell(tgt.id);
        });
      } finally {
        linked.dispose();
      }
    }

    for (const tgt of targets) {
      const current = existingMap.get(tgt.id) || {};
      const qOv = el('input', {
        type: 'number',
        min: 1,
        placeholder: t('targetOverrideInherit'),
        'aria-label': t('capacityTargetLabel', { field: t('queueCapacity'), target: tgt.id }),
        value: current.queueCapacity ?? '',
      });
      const cOv = el('input', {
        type: 'number',
        min: 1,
        placeholder: t('targetOverrideInherit'),
        'aria-label': t('capacityTargetLabel', { field: t('maxConcurrency'), target: tgt.id }),
        value: current.maxConcurrency ?? '',
      });
      const liveCell = el('td', {
        className: 'capacity-live-cell',
        'data-label': t('capacityLiveCol'),
        'data-target-metrics': tgt.id,
        textContent: '…',
      });
      overrideInputs.set(tgt.id, { qOv, cOv });
      liveCells.set(tgt.id, liveCell);
      qOv.addEventListener('input', () => updateLiveCell(tgt.id));
      cOv.addEventListener('input', () => updateLiveCell(tgt.id));
      tableBody.append(el('tr', {},
        el('td', { 'data-label': t('colTarget') }, el('code', { textContent: tgt.id })),
        liveCell,
        el('td', { 'data-label': t('queueCapacity') }, qOv),
        el('td', { 'data-label': t('maxConcurrency') }, cOv)
      ));
    }

    refreshLiveBtn.addEventListener('click', () => void runLocked(refreshLiveBtn, loadLiveTargetMetrics));

    const overridesBlock = targets.length
      ? el('div', { className: 'table-wrap' },
        el('div', { className: 'section-header' },
          el('h3', { textContent: t('targetCapacityOverridesTitle') }),
          refreshLiveBtn
        ),
        el('table', { className: 'responsive-table', 'aria-label': t('targetCapacityOverridesTitle') },
          el('thead', {}, el('tr', {},
            el('th', { scope: 'col', textContent: t('colTarget') }),
            el('th', { scope: 'col', textContent: t('capacityLiveCol') }),
            el('th', { scope: 'col', textContent: t('queueCapacity') }),
            el('th', { scope: 'col', textContent: t('maxConcurrency') })
          )),
          tableBody
        )
      )
      : null;

    const globalSummary = el('div', { className: 'capacity-global-box' },
      el('div', { className: 'capacity-global-head' },
        el('span', { className: 'muted small-meta', textContent: t('capacityGlobalReadonlyHint') }),
        el('a', {
          className: 'link small-link',
          href: '/bridge?tab=capacity',
          'data-nav-path': '/bridge?tab=capacity',
          textContent: t('capacityEditGlobalLink'),
        })
      ),
      el('div', { className: 'grid-two' },
        el('div', { className: 'capacity-stat-tile' },
          el('span', { className: 'muted small-meta', textContent: t('queueCapacity') }),
          el('strong', { className: 'capacity-stat-value', textContent: String(cap.queueCapacity) })
        ),
        el('div', { className: 'capacity-stat-tile' },
          el('span', { className: 'muted small-meta', textContent: t('maxConcurrency') }),
          el('strong', { className: 'capacity-stat-value', textContent: String(cap.maxConcurrency) })
        )
      )
    );

    const capForm = el('form', {
      onSubmit: async ev => {
        ev.preventDefault();
        capStatus.replaceChildren();
        await runLocked(saveBtn, async () => {
          try {
            const targetOverrides = [];
            for (const [targetId, pair] of overrideInputs.entries()) {
              const qVal = pair.qOv.value.trim();
              const cVal = pair.cOv.value.trim();
              if (qVal !== '' || cVal !== '') {
                targetOverrides.push({
                  targetId,
                  queueCapacity: qVal === '' ? null : Number(qVal),
                  maxConcurrency: cVal === '' ? null : Number(cVal),
                });
              }
            }
            const updated = await apiRequest('/api/capacity', {
              method: 'POST',
              body: {
                expectedVersion: capacityVersion,
                queueCapacity: cap.queueCapacity,
                maxConcurrency: cap.maxConcurrency,
                targets: targetOverrides,
              },
            });
            if (isStale()) return;
            capacityVersion = updated.version;
            const msg = t('capacityUpdated', { version: updated.version });
            capStatus.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
            showToast(msg, ALERT_TONE.SUCCESS);
            await loadLiveTargetMetrics();
          } catch (err) {
            if (!isStale()) {
              capStatus.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
              capStatus.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
              showToast(err.message, ALERT_TONE.ERROR, 4500);
            }
          }
        });
      },
    },
    capStatus,
    globalSummary,
    overridesBlock,
    targets.length ? el('div', { className: 'actions' }, saveBtn) : null);

    capacityCard.replaceChildren(
      el('div', { className: 'section-header' }, el('h2', { textContent: t('capacityTitle') })),
      capForm
    );
    void loadLiveTargetMetrics();
  }

  function createDesktopPanel() {
    let selectableTargets = [];
    let desktopSession = null;
    let lastFrame = null;
    let desktopInFlight = false;
    let desktopUnavailable = false;
    let mounted = false;

    const desktopHintId = 'desktop-canvas-hint';
    const targetSelect = el('select', { 'aria-label': t('desktopTargetLabel') });
    const dStatus = el('div', { 'aria-live': 'polite' });
    const frameMeta = el('p', { className: 'muted small-meta', textContent: t('desktopNoSessionHint') });
    const frameImg = el('img', { className: 'desktop-frame', alt: t('desktopPanelTitle'), hidden: true });
    const canvasWrap = el('div', {
      className: 'desktop-canvas-wrap',
      tabindex: '0',
      'aria-label': t('desktopPanelTitle'),
      'aria-describedby': desktopHintId,
      hidden: true,
    }, frameImg);
    const canvasHint = el('p', { id: desktopHintId, className: 'muted small-meta', textContent: t('desktopClickHint') });
    const textInput = el('input', {
      type: 'text',
      placeholder: t('desktopTextLabel'),
      'aria-label': t('desktopInputLabel'),
    });
    const authInput = el('input', {
      type: 'password',
      placeholder: t('desktopAuthValueLabel'),
      'aria-label': t('desktopAuthLabel'),
    });

    function syncTopbarLangLock(locked) {
      const langEl = document.getElementById?.('topbar-lang');
      if (!langEl) return;
      langEl.disabled = Boolean(locked);
      if (locked) {
        langEl.setAttribute('aria-disabled', 'true');
        langEl.setAttribute('title', t('desktopLangLockedHint'));
      } else {
        langEl.removeAttribute('aria-disabled');
        langEl.removeAttribute('title');
      }
    }

    function closeDesktopOnLeave() {
      const active = desktopSession;
      if (active?.sessionId && active?.epoch != null) {
        clearDesktopSession(t('desktopNoSessionHint'));
        syncSessionButtons();
        void apiRequest(`/api/desktop/${DESKTOP_ADMIN_ACTION.CLOSE}`, {
          method: 'POST',
          body: { sessionId: active.sessionId, epoch: active.epoch },
          keepalive: true,
        }).catch(() => null);
      } else {
        syncTopbarLangLock(false);
      }
    }

    const onPageHide = () => closeDesktopOnLeave();
    globalThis.addEventListener?.('pagehide', onPageHide);
    registerCleanup(() => {
      globalThis.removeEventListener?.('pagehide', onPageHide);
      closeDesktopOnLeave();
    });

    const openBtn = el('button', { type: 'button', className: 'btn small', textContent: t('desktopOpenBtn') });
    const statusBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopStatusBtn') });
    const observeBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopObserveBtn') });
    const closeBtn = el('button', { type: 'button', className: 'btn danger small', textContent: t('desktopCloseBtn') });
    const sendTextBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopSendTextBtn') });
    const authBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopAuthBtn') });
    const sasBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopSasBtn') });

    const shortcutSpecs = [
      { label: 'Esc', actions: [{ type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xff1b, down: true }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xff1b, down: false }] },
      { label: 'Tab', actions: [{ type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xff09, down: true }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xff09, down: false }] },
      { label: 'Ctrl+C', actions: [{ type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xffe3, down: true }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0x0063, down: true }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0x0063, down: false }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xffe3, down: false }] },
      { label: 'Ctrl+V', actions: [{ type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xffe3, down: true }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0x0076, down: true }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0x0076, down: false }, { type: DESKTOP_INPUT_ACTION.KEY, keysym: 0xffe3, down: false }] },
    ];
    const shortcutBtns = shortcutSpecs.map(spec => {
      const btn = el('button', { type: 'button', className: 'btn secondary small', textContent: spec.label });
      btn.addEventListener('click', () => void sendDesktopKeyActions(spec.actions, 'shortcut'));
      return btn;
    });

    function syncTargetOptions() {
      const preferred = desktopSession?.targetId || targetSelect.value || '';
      const options = selectableTargets.map(tgt => el('option', {
        value: tgt.id,
        textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id,
      }));
      if (desktopSession?.targetId && !selectableTargets.some(tgt => tgt.id === desktopSession.targetId)) {
        options.push(el('option', {
          value: desktopSession.targetId,
          textContent: desktopSession.targetId,
        }));
      }
      targetSelect.replaceChildren(...options);
      if (preferred && options.some(opt => opt.value === preferred)) {
        targetSelect.value = preferred;
      } else {
        targetSelect.value = options[0]?.value ?? '';
      }
    }

    function syncSessionButtons() {
      if (isStale()) {
        syncTopbarLangLock(false);
        return;
      }
      const hasSession = Boolean(desktopSession);
      const hasFrame = Boolean(desktopSession && lastFrame);
      targetSelect.disabled = hasSession || selectableTargets.length === 0 || desktopInFlight;
      openBtn.disabled = hasSession || selectableTargets.length === 0 || desktopInFlight;
      statusBtn.disabled = !hasSession || desktopInFlight;
      observeBtn.disabled = !hasSession || desktopInFlight;
      closeBtn.disabled = !hasSession || desktopInFlight;
      for (const btn of shortcutBtns) {
        btn.disabled = !hasFrame || desktopInFlight;
      }
      sendTextBtn.disabled = !hasFrame || desktopInFlight;
      authBtn.disabled = !hasFrame || desktopInFlight;
      sasBtn.disabled = !hasFrame || desktopInFlight;
      textInput.disabled = !hasFrame;
      authInput.disabled = !hasFrame;
      syncTopbarLangLock(hasSession);
    }

    function clearDesktopSession(metaText) {
      desktopSession = null;
      lastFrame = null;
      frameImg.hidden = true;
      canvasWrap.hidden = true;
      frameMeta.textContent = metaText;
      syncTargetOptions();
    }

    function updateFrameView(res, detailObj, action) {
      const stateText = formatOpState(res.state) || res.state;
      if (action !== DESKTOP_ADMIN_ACTION.CLOSE && TERMINAL_DESKTOP_STATES.has(String(res.state || '').toLowerCase())) {
        clearDesktopSession(t('desktopSessionEnded', { id: res.sessionId, state: stateText }));
        syncSessionButtons();
        return;
      }
      desktopSession = res;
      if (detailObj && detailObj.frameId) {
        lastFrame = detailObj;
        frameMeta.textContent = t('desktopSessionState', {
          id: res.sessionId,
          state: stateText,
          width: detailObj.width,
          height: detailObj.height,
          geo: detailObj.geometryRevision,
        });
        if (detailObj.data) {
          frameImg.src = `data:${detailObj.mimeType || 'image/png'};base64,${detailObj.data}`;
          frameImg.hidden = false;
          canvasWrap.hidden = false;
        }
      } else if (lastFrame) {
        const plainDetail = res.detail && !res.detail.startsWith('{') ? res.detail : '';
        frameMeta.textContent = plainDetail
          ? t('desktopSessionStatus', {
            id: res.sessionId,
            state: stateText,
            detail: plainDetail,
            width: lastFrame.width,
            height: lastFrame.height,
            geo: lastFrame.geometryRevision,
          })
          : t('desktopSessionState', {
            id: res.sessionId,
            state: stateText,
            width: lastFrame.width,
            height: lastFrame.height,
            geo: lastFrame.geometryRevision,
          });
      } else {
        const plainDetail = res.detail && !res.detail.startsWith('{') ? res.detail : '';
        frameMeta.textContent = plainDetail
          ? t('desktopSessionHeaderDetail', { id: res.sessionId, state: stateText, detail: plainDetail })
          : t('desktopSessionHeader', { id: res.sessionId, state: stateText });
      }
      syncSessionButtons();
    }

    /**
     * @param {string} action
     * @param {any} payload
     * @param {{ onRetrySuccess?: (() => any) | null }} [options]
     */
    async function callDesktop(action, payload, { onRetrySuccess = null } = {}) {
      if (desktopInFlight || desktopUnavailable) return false;
      desktopInFlight = true;
      syncSessionButtons();
      dStatus.replaceChildren();
      try {
        const reqOpts = { method: 'POST', body: payload };
        if (action === DESKTOP_ADMIN_ACTION.STATUS || action === DESKTOP_ADMIN_ACTION.OBSERVE) {
          reqOpts.signal = signal;
        }
        const res = await apiRequest(`/api/desktop/${action}`, reqOpts);
        if (isStale()) {
          if (action === DESKTOP_ADMIN_ACTION.OPEN && res?.sessionId) {
            const closeBody = res.epoch != null
              ? { sessionId: res.sessionId, epoch: res.epoch }
              : { sessionId: res.sessionId };
            void apiRequest(`/api/desktop/${DESKTOP_ADMIN_ACTION.CLOSE}`, {
              method: 'POST',
              body: closeBody,
              keepalive: true,
            }).catch(() => null);
          }
          syncTopbarLangLock(false);
          return false;
        }
        let parsedDetail = null;
        if (res.detail && res.detail.startsWith('{')) {
          try {
            parsedDetail = JSON.parse(res.detail);
          } catch {
            parsedDetail = null;
          }
        }
        updateFrameView(res, parsedDetail, action);
        if ((action === DESKTOP_ADMIN_ACTION.INPUT || action === DESKTOP_ADMIN_ACTION.AUTHENTICATE) && payload?.sequence != null && lastFrame) {
          lastFrame.nextInputSequence = Math.max(Number(lastFrame.nextInputSequence ?? 1), Number(payload.sequence) + 1);
        }
        return true;
      } catch (err) {
        if (isAbortError(err) || isStale()) {
          syncTopbarLangLock(false);
          return false;
        }
        if (err.status === 404 && !String(err.code || '').startsWith('DESKTOP_')) {
          desktopUnavailable = true;
          desktopSession = null;
          lastFrame = null;
          syncTopbarLangLock(false);
          desktopCard.replaceChildren(
            el('div', { className: 'section-header' }, el('h2', { textContent: t('desktopPanelTitle') })),
            alertBox(ALERT_TONE.INFO, t('desktopUnavailable'))
          );
          return false;
        }
        if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
          desktopInFlight = false;
          syncSessionButtons();
          await mountLiveStepUp(dStatus, {
            session,
            onSessionUpdated,
            probeSession,
            reauth: reauthWithToken,
            retryFn: async () => {
              if (isStale()) return;
              const ok = await callDesktop(action, payload, { onRetrySuccess });
              if (ok && onRetrySuccess && !isStale()) {
                await onRetrySuccess();
              }
            },
            isStale,
          });
          return false;
        }
        if (desktopSession && (TERMINAL_DESKTOP_ERROR_CODES.has(err.code) || err.status === 410)) {
          const endedId = desktopSession.sessionId;
          const stateLabel = err.code === DESKTOP_ERROR_CODE.DESKTOP_EXPIRED
            ? formatOpState(OPERATION_STATE.EXPIRED)
            : (err.code || formatOpState(OPERATION_STATE.EXPIRED));
          clearDesktopSession(t('desktopSessionEnded', { id: endedId, state: stateLabel }));
        }
        dStatus.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
        dStatus.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
        showToast(err.message, ALERT_TONE.ERROR, 4500);
        return false;
      } finally {
        desktopInFlight = false;
        if (isStale()) {
          syncTopbarLangLock(false);
        } else if (!desktopUnavailable) {
          syncSessionButtons();
        }
      }
    }

    async function sendDesktopKeyActions(actions, prefix) {
      if (desktopInFlight || !desktopSession || !lastFrame || !actions?.length) return;
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      const observeAfter = () => (
        desktopSession && !isStale()
          ? callDesktop(DESKTOP_ADMIN_ACTION.OBSERVE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch })
          : Promise.resolve(false)
      );
      const ok = await callDesktop(DESKTOP_ADMIN_ACTION.INPUT, {
        sessionId: desktopSession.sessionId,
        epoch: desktopSession.epoch,
        frameId: lastFrame.frameId,
        geometryRevision: lastFrame.geometryRevision,
        sequence: seq,
        requestKey: `${prefix}-${Date.now()}-${seq}`,
        actions,
      }, { onRetrySuccess: observeAfter });
      if (ok) {
        await observeAfter();
      }
    }

    canvasWrap.addEventListener('keydown', ev => {
      if (!ev.ctrlKey && !ev.altKey && !ev.metaKey) {
        if (ev.key === 'Tab') {
          return;
        }
        if (ev.key === 'Escape') {
          canvasWrap.blur?.();
          if (!closeBtn.disabled) {
            closeBtn.focus?.();
          } else {
            tabButtons.get(SERVER_TAB.DESKTOP)?.focus?.();
          }
          return;
        }
      }
      if (desktopInFlight || !desktopSession || !lastFrame) return;
      const actions = buildKeyboardActions(ev);
      if (!actions) return;
      ev.preventDefault?.();
      void sendDesktopKeyActions(actions, 'key');
    });

    frameImg.addEventListener('click', ev => {
      if (desktopInFlight || !desktopSession || !lastFrame || !frameImg.clientWidth || !frameImg.clientHeight) return;
      canvasWrap.focus?.();
      const rect = frameImg.getBoundingClientRect();
      const x = Math.round(((ev.clientX - rect.left) / rect.width) * lastFrame.width);
      const y = Math.round(((ev.clientY - rect.top) / rect.height) * lastFrame.height);
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      const observeAfter = () => (
        desktopSession && !isStale()
          ? callDesktop(DESKTOP_ADMIN_ACTION.OBSERVE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch })
          : Promise.resolve(false)
      );
      void callDesktop(DESKTOP_ADMIN_ACTION.INPUT, {
        sessionId: desktopSession.sessionId,
        epoch: desktopSession.epoch,
        frameId: lastFrame.frameId,
        geometryRevision: lastFrame.geometryRevision,
        sequence: seq,
        requestKey: `click-${Date.now()}-${seq}`,
        actions: [
          { type: DESKTOP_INPUT_ACTION.POINTER, x, y, buttons: 1 },
          { type: DESKTOP_INPUT_ACTION.POINTER, x, y, buttons: 0 },
        ],
      }, { onRetrySuccess: observeAfter }).then(ok => ok && observeAfter());
    });

    openBtn.addEventListener('click', () => {
      const chosen = selectableTargets.find(tgt => tgt.id === targetSelect.value);
      if (!chosen?.revision) return;
      void runLocked(openBtn, () => callDesktop(DESKTOP_ADMIN_ACTION.OPEN, { target: chosen.id, expectedTargetRevision: chosen.revision }), { syncDisabled: syncSessionButtons });
    });
    statusBtn.addEventListener('click', () => {
      if (!desktopSession) return;
      void runLocked(statusBtn, () => callDesktop(DESKTOP_ADMIN_ACTION.STATUS, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch }), { syncDisabled: syncSessionButtons });
    });
    observeBtn.addEventListener('click', () => {
      if (!desktopSession) return;
      void runLocked(observeBtn, () => callDesktop(DESKTOP_ADMIN_ACTION.OBSERVE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch }), { syncDisabled: syncSessionButtons });
    });
    closeBtn.addEventListener('click', () => {
      if (!desktopSession) return;
      void runLocked(closeBtn, async () => {
        const ok = await callDesktop(DESKTOP_ADMIN_ACTION.CLOSE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch });
        if (ok && !isStale()) {
          clearDesktopSession(t('desktopNoSessionHint'));
          syncSessionButtons();
        }
      }, { syncDisabled: syncSessionButtons });
    });

    async function handleSendText() {
      if (!desktopSession || !lastFrame || !textInput.value) return;
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      const afterText = async () => {
        textInput.value = '';
        if (desktopSession && !isStale()) {
          await callDesktop(DESKTOP_ADMIN_ACTION.OBSERVE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch });
        }
      };
      await runLocked(sendTextBtn, async () => {
        const ok = await callDesktop(DESKTOP_ADMIN_ACTION.INPUT, {
          sessionId: desktopSession.sessionId,
          epoch: desktopSession.epoch,
          frameId: lastFrame.frameId,
          geometryRevision: lastFrame.geometryRevision,
          sequence: seq,
          requestKey: `text-${Date.now()}-${seq}`,
          actions: [{ type: DESKTOP_INPUT_ACTION.TEXT, text: textInput.value }],
        }, { onRetrySuccess: afterText });
        if (ok) {
          await afterText();
        }
      }, { syncDisabled: syncSessionButtons });
    }

    async function handleAuthenticate() {
      if (!desktopSession || !lastFrame) return;
      const secret = authInput.value;
      if (!secret) {
        dStatus.replaceChildren(alertBox(ALERT_TONE.ERROR, t('desktopAuthEmptyError')));
        return;
      }
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      const afterAuth = async () => {
        authInput.value = '';
        if (desktopSession && !isStale()) {
          await callDesktop(DESKTOP_ADMIN_ACTION.OBSERVE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch });
        }
      };
      await runLocked(authBtn, async () => {
        const ok = await callDesktop(DESKTOP_ADMIN_ACTION.AUTHENTICATE, {
          sessionId: desktopSession.sessionId,
          epoch: desktopSession.epoch,
          frameId: lastFrame.frameId,
          geometryRevision: lastFrame.geometryRevision,
          sequence: seq,
          requestKey: `auth-${Date.now()}-${seq}`,
          action: 'credential',
          confirmed: true,
          value: secret,
        }, { onRetrySuccess: afterAuth });
        if (ok) {
          await afterAuth();
        }
      }, { syncDisabled: syncSessionButtons });
    }

    async function handleSas() {
      if (!desktopSession || !lastFrame) return;
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      const afterSas = async () => {
        if (desktopSession && !isStale()) {
          await callDesktop(DESKTOP_ADMIN_ACTION.OBSERVE, { sessionId: desktopSession.sessionId, epoch: desktopSession.epoch });
        }
      };
      await runLocked(sasBtn, async () => {
        const ok = await callDesktop(DESKTOP_ADMIN_ACTION.AUTHENTICATE, {
          sessionId: desktopSession.sessionId,
          epoch: desktopSession.epoch,
          frameId: lastFrame.frameId,
          geometryRevision: lastFrame.geometryRevision,
          sequence: seq,
          requestKey: `sas-${Date.now()}-${seq}`,
          action: 'sas',
          confirmed: true,
          value: null,
        }, { onRetrySuccess: afterSas });
        if (ok) {
          await afterSas();
        }
      }, { syncDisabled: syncSessionButtons });
    }

    sendTextBtn.addEventListener('click', () => void handleSendText());
    authBtn.addEventListener('click', () => void handleAuthenticate());
    sasBtn.addEventListener('click', () => void handleSas());
    attachImeSafeEnter(textInput, () => void handleSendText());
    attachImeSafeEnter(authInput, () => void handleAuthenticate());

    function updateTargets(targets) {
      if (desktopUnavailable) return;
      const desktopTargets = targets.filter(tgt => tgt.capabilities?.desktop || tgt.gui);
      selectableTargets = desktopTargets.length ? desktopTargets : targets;
      syncTargetOptions();
      syncSessionButtons();
      if (!mounted) {
        mounted = true;
        desktopCard.replaceChildren(
          el('div', { className: 'section-header' }, el('h2', { textContent: t('desktopPanelTitle') })),
          dStatus,
          el('div', { className: 'row' },
            el('label', { className: 'field inline-field' }, t('desktopTargetLabel'), targetSelect),
            el('div', { className: 'actions inline-controls' }, openBtn, statusBtn, observeBtn, closeBtn)
          ),
          frameMeta,
          canvasWrap,
          el('div', { className: 'actions inline-controls desktop-shortcuts', 'aria-label': t('desktopShortcutsLabel') }, ...shortcutBtns),
          canvasHint,
          el('div', { className: 'grid-two' },
            el('div', { className: 'actions inline-controls' }, textInput, sendTextBtn),
            el('div', { className: 'actions inline-controls' }, authInput, authBtn, sasBtn)
          )
        );
      }
    }

    return { updateTargets };
  }

  const desktopPanel = createDesktopPanel();
  let siblingAbort = null;
  let siblingSeq = 0;

  async function refreshSiblingPanels() {
    const seq = ++siblingSeq;
    siblingAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    siblingAbort = linked;
    let targetsRes;
    let capRes;
    let policyRes;
    try {
      [targetsRes, capRes, policyRes] = await Promise.allSettled([
        apiRequest('/api/targets', { signal: linked.signal }),
        apiRequest('/api/capacity', { signal: linked.signal }),
        apiRequest('/api/command-policy', { signal: linked.signal }),
      ]);
    } finally {
      linked.dispose();
    }
    if (isStale() || seq !== siblingSeq) return { targetsRes, targets: [] };

    const targets = targetsRes.status === 'fulfilled' ? (targetsRes.value?.targets ?? []) : [];

    if (capRes.status === 'fulfilled') {
      renderCapacityPanel(capRes.value, targets);
    } else if (!isAbortError(capRes.reason)) {
      capacityCard.replaceChildren(
        el('div', { className: 'section-header' }, el('h2', { textContent: t('capacityTitle') })),
        alertBox(ALERT_TONE.ERROR, capRes.reason?.message || t('serversCapacityLoadFailed'))
      );
    }

    if (policyRes.status === 'fulfilled') {
      policyCard.replaceChildren(
        el('div', { className: 'section-header' }, el('h2', { textContent: t('commandPolicyTitle') })),
        el('div')
      );
      renderCommandPolicyPanel(policyCard.lastElementChild, {
        targets,
        policySnapshot: policyRes.value,
        session,
        onSessionUpdated,
        isStale,
        signal,
      });
    } else if (!isAbortError(policyRes.reason)) {
      policyCard.replaceChildren(
        el('div', { className: 'section-header' }, el('h2', { textContent: t('commandPolicyTitle') })),
        alertBox(ALERT_TONE.ERROR, policyRes.reason?.message || t('serversPolicyLoadFailed'))
      );
    }

    desktopPanel.updateTargets(targets);
    return { targetsRes, targets };
  }

  const [{ targetsRes, targets }] = await Promise.all([
    refreshSiblingPanels(),
  ]);
  if (isStale()) return;

  await renderManagedTargetsPanel(targetsSlot, {
    isStale,
    signal,
    session,
    onSessionUpdated,
    onOpenCapacityTab: () => selectTab(SERVER_TAB.CAPACITY, { focusTab: true }),
    onTargetsChanged: async () => {
      await refreshSiblingPanels();
    },
    loadFallbackTargets: () => (
      targetsRes.status === 'fulfilled'
        ? buildReadOnlyTargetsView(targets)
        : alertBox(ALERT_TONE.ERROR, targetsRes.reason?.message || t('serversTargetsLoadFailed'))
    ),
  });
}
