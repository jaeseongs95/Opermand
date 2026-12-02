import { apiRequest } from './api.js';
import { COMMAND_IMPORT_DRAFT_KEY } from './command-line-import.js';
import { renderCommandPolicyPanel } from './command-policy.js';
import {
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  makePageHeader,
  makeStatusPill,
  runLocked,
  showToast,
} from './dom.js';
import { formatDateTime, formatOpState, t } from './i18n.js';

function hasImportDraft() {
  try {
    return Boolean(globalThis.sessionStorage?.getItem?.(COMMAND_IMPORT_DRAFT_KEY));
  } catch {
    return false;
  }
}

export async function renderServersView(root, { isStale = () => false } = {}) {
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

  const agentCliCard = el('section', {
    className: 'card',
    role: 'tabpanel',
    id: 'servers-panel-agent-cli',
    'aria-labelledby': 'servers-tab-agent-cli',
  }, createLoadingState());

  const tabSpecs = [
    { key: 'targets', label: t('sectionTargets'), panel: targetsCard },
    { key: 'policy', label: t('sectionPolicy'), panel: policyCard },
    { key: 'capacity', label: t('sectionCapacity'), panel: capacityCard },
    { key: 'desktop', label: t('sectionDesktop'), panel: desktopCard },
    { key: 'agent-cli', label: t('sectionAgentCli'), panel: agentCliCard },
  ];

  let activeTab = hasImportDraft() ? 'policy' : 'targets';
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
    desktopCard,
    agentCliCard
  );

  function renderTargetsInventory(targets) {
    if (!targets.length) {
      targetsSlot.replaceChildren(createEmptyState({ title: t('noneText') }));
      return;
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
          textContent: `${tgt.platform || 'linux'}${tgt.revision ? ` · ${t('targetRevisionLabel', { rev: tgt.revision.slice(0, 12) })}` : ''}`,
        }),
        caps ? el('small', { className: 'muted', textContent: caps }) : null
      ));
    }
    targetsSlot.replaceChildren(
      el('p', { className: 'muted small-meta', textContent: t('registeredTargets', { count: targets.length }) }),
      cards
    );
  }

  function renderCapacityPanel(cap, targets) {
    let capacityVersion = cap.version;
    const capStatus = el('div', { 'aria-live': 'polite' });
    const queueInput = el('input', { type: 'number', min: 1, value: String(cap.queueCapacity) });
    const concInput = el('input', { type: 'number', min: 1, value: String(cap.maxConcurrency) });
    const saveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('saveCapacity') });

    const existingMap = new Map((cap.targets ?? []).map(entry => [entry.targetId, entry]));
    const overrideInputs = new Map();
    const tableBody = el('tbody');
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
      overrideInputs.set(tgt.id, { qOv, cOv });
      tableBody.append(el('tr', {},
        el('td', {}, el('code', { textContent: tgt.id })),
        el('td', {}, qOv),
        el('td', {}, cOv)
      ));
    }

    const overridesBlock = targets.length
      ? el('div', { className: 'table-wrap' },
        el('h3', { textContent: t('targetCapacityOverridesTitle') }),
        el('table', { 'aria-label': t('targetCapacityOverridesTitle') },
          el('thead', {}, el('tr', {},
            el('th', { scope: 'col', textContent: t('colTarget') }),
            el('th', { scope: 'col', textContent: t('queueCapacity') }),
            el('th', { scope: 'col', textContent: t('maxConcurrency') })
          )),
          tableBody
        )
      )
      : null;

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
                queueCapacity: Number(queueInput.value),
                maxConcurrency: Number(concInput.value),
                targets: targetOverrides,
              },
            });
            if (isStale()) return;
            capacityVersion = updated.version;
            const msg = t('capacityUpdated', { version: updated.version });
            capStatus.replaceChildren(alertBox('success', msg));
            showToast(msg, 'success');
          } catch (err) {
            if (!isStale()) {
              capStatus.replaceChildren(alertBox('error', err.message));
            }
          }
        });
      },
    },
    capStatus,
    el('div', { className: 'grid-two' },
      el('label', { className: 'field' }, t('queueCapacity'), queueInput),
      el('label', { className: 'field' }, t('maxConcurrency'), concInput)
    ),
    overridesBlock,
    el('div', { className: 'actions' }, saveBtn));

    capacityCard.replaceChildren(
      el('div', { className: 'section-header' }, el('h2', { textContent: t('capacityTitle') })),
      capForm
    );
  }

  function renderDesktopPanel(targets) {
    const desktopTargets = targets.filter(tgt => tgt.capabilities?.desktop || tgt.gui);
    const selectableTargets = desktopTargets.length ? desktopTargets : targets;
    const targetSelect = el('select', { 'aria-label': t('desktopTargetLabel') },
      ...selectableTargets.map(tgt => el('option', {
        value: tgt.id,
        textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id,
      }))
    );
    const dStatus = el('div', { 'aria-live': 'polite' });
    const frameMeta = el('p', { className: 'muted small-meta', textContent: t('desktopNoSessionHint') });
    const frameImg = el('img', { className: 'desktop-frame', alt: t('desktopPanelTitle'), hidden: true });
    const canvasWrap = el('div', { className: 'desktop-canvas-wrap', tabindex: '0', 'aria-label': t('desktopClickHint'), hidden: true }, frameImg);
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

    let session = null;
    let lastFrame = null;
    let desktopInFlight = false;

    const openBtn = el('button', { type: 'button', className: 'btn small', textContent: t('desktopOpenBtn') });
    const observeBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopObserveBtn') });
    const closeBtn = el('button', { type: 'button', className: 'btn danger small', textContent: t('desktopCloseBtn') });
    const sendTextBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopSendTextBtn') });
    const authBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopAuthBtn') });
    const sasBtn = el('button', { type: 'button', className: 'btn secondary small', textContent: t('desktopSasBtn') });

    function syncSessionButtons() {
      const hasSession = Boolean(session);
      const hasFrame = Boolean(session && lastFrame);
      openBtn.disabled = selectableTargets.length === 0 || desktopInFlight;
      observeBtn.disabled = !hasSession || desktopInFlight;
      closeBtn.disabled = !hasSession || desktopInFlight;
      sendTextBtn.disabled = !hasFrame || desktopInFlight;
      authBtn.disabled = !hasFrame || desktopInFlight;
      sasBtn.disabled = !hasFrame || desktopInFlight;
      textInput.disabled = !hasFrame;
      authInput.disabled = !hasFrame;
    }

    function updateFrameView(res, detailObj) {
      session = res;
      if (detailObj && detailObj.frameId) {
        lastFrame = detailObj;
        frameMeta.textContent = t('desktopSessionState', {
          id: res.sessionId,
          state: formatOpState(res.state) || res.state,
          width: detailObj.width,
          height: detailObj.height,
          geo: detailObj.geometryRevision,
        });
        if (detailObj.data) {
          frameImg.src = `data:${detailObj.mimeType || 'image/png'};base64,${detailObj.data}`;
          frameImg.hidden = false;
          canvasWrap.hidden = false;
        }
      } else {
        frameMeta.textContent = t('desktopSessionHeader', {
          id: res.sessionId,
          state: formatOpState(res.state) || res.state,
        });
      }
      syncSessionButtons();
    }

    async function callDesktop(action, payload) {
      if (desktopInFlight) return false;
      desktopInFlight = true;
      syncSessionButtons();
      dStatus.replaceChildren();
      try {
        const res = await apiRequest(`/api/desktop/${action}`, { method: 'POST', body: payload });
        if (isStale()) return false;
        let parsedDetail = null;
        if (res.detail && res.detail.startsWith('{')) {
          try { parsedDetail = JSON.parse(res.detail); } catch { /* ignore */ }
        }
        updateFrameView(res, parsedDetail);
        return true;
      } catch (err) {
        if (isStale()) return false;
        if (err.status === 404) {
          desktopCard.replaceChildren(
            el('div', { className: 'section-header' }, el('h2', { textContent: t('desktopPanelTitle') })),
            alertBox('info', t('desktopUnavailable'))
          );
          return false;
        }
        dStatus.replaceChildren(alertBox('error', err.message));
        return false;
      } finally {
        desktopInFlight = false;
        syncSessionButtons();
      }
    }

    frameImg.addEventListener('click', ev => {
      if (desktopInFlight || !session || !lastFrame || !frameImg.clientWidth || !frameImg.clientHeight) return;
      const rect = frameImg.getBoundingClientRect();
      const x = Math.round(((ev.clientX - rect.left) / rect.width) * lastFrame.width);
      const y = Math.round(((ev.clientY - rect.top) / rect.height) * lastFrame.height);
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      void callDesktop('input', {
        sessionId: session.sessionId,
        epoch: session.epoch,
        frameId: lastFrame.frameId,
        geometryRevision: lastFrame.geometryRevision,
        sequence: seq,
        requestKey: `click-${Date.now()}-${seq}`,
        actions: [
          { type: 'pointer', x, y, buttons: 1 },
          { type: 'pointer', x, y, buttons: 0 },
        ],
      }).then(ok => ok && callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch }));
    });

    openBtn.addEventListener('click', () => {
      const chosen = selectableTargets.find(tgt => tgt.id === targetSelect.value);
      if (!chosen?.revision) return;
      void runLocked(openBtn, () => callDesktop('open', { target: chosen.id, expectedTargetRevision: chosen.revision }), { syncDisabled: syncSessionButtons });
    });
    observeBtn.addEventListener('click', () => {
      if (!session) return;
      void runLocked(observeBtn, () => callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch }), { syncDisabled: syncSessionButtons });
    });
    closeBtn.addEventListener('click', () => {
      if (!session) return;
      void runLocked(closeBtn, async () => {
        const ok = await callDesktop('close', { sessionId: session.sessionId, epoch: session.epoch });
        if (ok) {
          session = null;
          lastFrame = null;
          frameImg.hidden = true;
          canvasWrap.hidden = true;
          frameMeta.textContent = t('desktopNoSessionHint');
          syncSessionButtons();
        }
      }, { syncDisabled: syncSessionButtons });
    });

    async function handleSendText() {
      if (!session || !lastFrame || !textInput.value) return;
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      await runLocked(sendTextBtn, async () => {
        const ok = await callDesktop('input', {
          sessionId: session.sessionId,
          epoch: session.epoch,
          frameId: lastFrame.frameId,
          geometryRevision: lastFrame.geometryRevision,
          sequence: seq,
          requestKey: `text-${Date.now()}-${seq}`,
          actions: [{ type: 'text', text: textInput.value }],
        });
        if (ok) {
          textInput.value = '';
          await callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch });
        }
      }, { syncDisabled: syncSessionButtons });
    }

    async function handleAuthenticate() {
      if (!session || !lastFrame) return;
      const secret = authInput.value;
      if (!secret) {
        dStatus.replaceChildren(alertBox('error', t('desktopAuthEmptyError')));
        return;
      }
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      await runLocked(authBtn, async () => {
        const ok = await callDesktop('authenticate', {
          sessionId: session.sessionId,
          epoch: session.epoch,
          frameId: lastFrame.frameId,
          geometryRevision: lastFrame.geometryRevision,
          sequence: seq,
          requestKey: `auth-${Date.now()}-${seq}`,
          action: 'credential',
          confirmed: true,
          value: secret,
        });
        if (ok) {
          authInput.value = '';
          await callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch });
        }
      }, { syncDisabled: syncSessionButtons });
    }

    async function handleSas() {
      if (!session || !lastFrame) return;
      const seq = Number(lastFrame.nextInputSequence ?? 1);
      await runLocked(sasBtn, async () => {
        const ok = await callDesktop('authenticate', {
          sessionId: session.sessionId,
          epoch: session.epoch,
          frameId: lastFrame.frameId,
          geometryRevision: lastFrame.geometryRevision,
          sequence: seq,
          requestKey: `sas-${Date.now()}-${seq}`,
          action: 'sas',
          confirmed: true,
          value: null,
        });
        if (ok) {
          await callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch });
        }
      }, { syncDisabled: syncSessionButtons });
    }

    sendTextBtn.addEventListener('click', () => void handleSendText());
    authBtn.addEventListener('click', () => void handleAuthenticate());
    sasBtn.addEventListener('click', () => void handleSas());
    attachImeSafeEnter(textInput, () => void handleSendText());
    attachImeSafeEnter(authInput, () => void handleAuthenticate());

    syncSessionButtons();
    desktopCard.replaceChildren(
      el('div', { className: 'section-header' }, el('h2', { textContent: t('desktopPanelTitle') })),
      dStatus,
      el('div', { className: 'row' },
        el('label', { className: 'field inline-field' }, t('desktopTargetLabel'), targetSelect),
        el('div', { className: 'actions inline-controls' }, openBtn, observeBtn, closeBtn)
      ),
      frameMeta,
      canvasWrap,
      el('p', { className: 'muted small-meta', textContent: t('desktopClickHint') }),
      el('div', { className: 'grid-two' },
        el('div', { className: 'actions inline-controls' }, textInput, sendTextBtn),
        el('div', { className: 'actions inline-controls' }, authInput, authBtn, sasBtn)
      )
    );
  }

  async function renderAgentCliPanel() {
    try {
      const overview = await apiRequest('/api/agent-cli');
      if (isStale()) return;
      const providers = overview?.providers ?? [];
      const eligibleTargets = overview?.targets ?? [];
      const cStatus = el('div', { 'aria-live': 'polite' });
      const resultSlot = el('div');

      const targetSelect = el('select', { 'aria-label': t('colTarget') },
        ...eligibleTargets.map(id => el('option', { value: id, textContent: id }))
      );
      const providerSelect = el('select', { 'aria-label': t('agentCliProviderLabel') },
        ...providers.map(p => el('option', { value: p.id, textContent: `${p.id} (${p.command})` }))
      );
      const lookupInput = el('input', {
        type: 'text',
        placeholder: t('agentCliLookupKeyLabel'),
        'aria-label': t('agentCliLookupLabel'),
      });

      const historyBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('agentCliLoadHistoryBtn'),
        onClick: () => void runLocked(historyBtn, async () => {
          cStatus.replaceChildren();
          if (!targetSelect.value || !providerSelect.value) {
            cStatus.replaceChildren(alertBox('info', t('agentCliNoHistory')));
            return;
          }
          try {
            const page = await apiRequest(
              `/api/agent-cli/history?targetId=${encodeURIComponent(targetSelect.value)}&provider=${encodeURIComponent(providerSelect.value)}`
            );
            if (isStale()) return;
            const entries = page?.entries ?? [];
            if (!entries.length) {
              resultSlot.replaceChildren(createEmptyState({ title: t('agentCliNoHistory') }));
              return;
            }
            resultSlot.replaceChildren(el('div', { className: 'table-wrap' }, el('table', { 'aria-label': t('agentCliTitle') },
              el('thead', {}, el('tr', {},
                el('th', { scope: 'col', textContent: t('colId') }),
                el('th', { scope: 'col', textContent: t('agentCliProviderLabel') }),
                el('th', { scope: 'col', textContent: t('colState') }),
                el('th', { scope: 'col', textContent: t('colCreated') })
              )),
              el('tbody', {}, ...entries.map(item => {
                const state = item.job?.state || item.install.remoteState || '';
                return el('tr', {},
                  el('td', {}, el('code', { title: item.install.operationId, textContent: item.install.operationId.slice(0, 12) + '...' })),
                  el('td', { textContent: `${item.install.provider} ${item.install.version || ''}`.trim() }),
                  el('td', {}, makeStatusPill(state, formatOpState(state) || state)),
                  el('td', { textContent: formatDateTime(item.job?.createdAt) })
                );
              }))
            )));
          } catch (err) {
            if (!isStale()) {
              cStatus.replaceChildren(alertBox('error', err.message));
            }
          }
        }),
      });

      const lookupBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('agentCliLookupBtn'),
      });

      async function runLookup() {
        cStatus.replaceChildren();
        const key = lookupInput.value.trim();
        if (!key) {
          cStatus.replaceChildren(alertBox('error', t('agentCliEmptyInput')));
          lookupInput.focus();
          return;
        }
        if (!targetSelect.value || !providerSelect.value) {
          return;
        }
        await runLocked(lookupBtn, async () => {
          try {
            const res = await apiRequest(
              `/api/agent-cli/lookup?key=${encodeURIComponent(key)}&targetId=${encodeURIComponent(targetSelect.value)}&provider=${encodeURIComponent(providerSelect.value)}`
            );
            if (isStale()) return;
            if (!res.found) {
              resultSlot.replaceChildren(createEmptyState({ title: t('agentCliLookupNotFound') }));
              return;
            }
            resultSlot.replaceChildren(el('pre', { className: 'code-block', textContent: JSON.stringify(res, null, 2) }));
          } catch (err) {
            if (!isStale()) {
              cStatus.replaceChildren(alertBox('error', err.message));
            }
          }
        });
      }

      lookupBtn.addEventListener('click', () => void runLookup());
      attachImeSafeEnter(lookupInput, () => void runLookup());

      agentCliCard.replaceChildren(
        el('div', { className: 'section-header' }, el('h2', { textContent: t('agentCliTitle') })),
        cStatus,
        el('p', { className: 'muted small-meta', textContent: t('agentCliProvidersLabel', { providers: providers.map(p => p.id).join(', ') || t('noneText') }) }),
        el('div', { className: 'grid-two' },
          el('label', { className: 'field' }, t('colTarget'), targetSelect),
          el('label', { className: 'field' }, t('agentCliProviderLabel'), providerSelect)
        ),
        el('div', { className: 'actions' }, historyBtn),
        el('div', { className: 'actions inline-controls' }, lookupInput, lookupBtn),
        resultSlot
      );
    } catch (err) {
      if (isStale()) return;
      if (err.status === 404) {
        agentCliCard.replaceChildren(
          el('div', { className: 'section-header' }, el('h2', { textContent: t('agentCliTitle') })),
          alertBox('info', t('agentCliUnavailable'))
        );
      } else {
        agentCliCard.replaceChildren(
          el('div', { className: 'section-header' }, el('h2', { textContent: t('agentCliTitle') })),
          alertBox('error', err.message)
        );
      }
    }
  }

  const [targetsRes, capRes, policyRes] = await Promise.allSettled([
    apiRequest('/api/targets'),
    apiRequest('/api/capacity'),
    apiRequest('/api/command-policy'),
  ]);
  if (isStale()) return;

  const targets = targetsRes.status === 'fulfilled' ? (targetsRes.value?.targets ?? []) : [];
  if (targetsRes.status === 'fulfilled') {
    renderTargetsInventory(targets);
  } else {
    targetsSlot.replaceChildren(alertBox('error', targetsRes.reason?.message || 'Failed to load targets'));
  }

  if (capRes.status === 'fulfilled') {
    renderCapacityPanel(capRes.value, targets);
  } else {
    capacityCard.replaceChildren(
      el('div', { className: 'section-header' }, el('h2', { textContent: t('capacityTitle') })),
      alertBox('error', capRes.reason?.message || 'Failed to load capacity')
    );
  }

  if (policyRes.status === 'fulfilled') {
    policyCard.replaceChildren(
      el('div', { className: 'section-header' }, el('h2', { textContent: t('commandPolicyTitle') })),
      el('div')
    );
    renderCommandPolicyPanel(policyCard.lastElementChild, { targets, policySnapshot: policyRes.value });
  } else {
    policyCard.replaceChildren(
      el('div', { className: 'section-header' }, el('h2', { textContent: t('commandPolicyTitle') })),
      alertBox('error', policyRes.reason?.message || 'Failed to load command policy')
    );
  }

  renderDesktopPanel(targets);
  await renderAgentCliPanel();
}
