import { apiRequest } from './api.js';
import { renderCommandPolicyPanel } from './command-policy.js';
import { alertBox, el, runLocked } from './dom.js';
import { formatDateTime, t } from './i18n.js';

export async function renderServersView(root) {
  const feedbackSlot = el('div');
  const targetsSlot = el('div');
  const capacityCard = el('section', { className: 'card' });
  const policyCard = el('section', { className: 'card' });
  const desktopCard = el('section', { className: 'card' });
  const agentCliCard = el('section', { className: 'card' });

  root.replaceChildren(
    el('section', { className: 'card' },
      el('h1', { textContent: t('serversTitle') }),
      feedbackSlot,
      targetsSlot
    ),
    capacityCard,
    policyCard,
    el('div', { className: 'grid-two' }, desktopCard, agentCliCard)
  );

  function renderTargetsInventory(targets) {
    if (!targets.length) {
      targetsSlot.replaceChildren(el('p', { className: 'muted', textContent: t('noneText') }));
      return;
    }
    const listText = targets.map(x => x.id).join(', ');
    const cards = el('div', { className: 'target-chip-grid' });
    for (const tgt of targets) {
      const caps = Object.entries(tgt.capabilities || {})
        .filter(([, enabled]) => Boolean(enabled))
        .map(([name]) => name)
        .join(', ');
      cards.append(el('article', { className: 'target-chip' },
        el('div', { className: 'row' },
          el('strong', { textContent: tgt.displayName ? `${tgt.displayName} (${tgt.id})` : tgt.id }),
          el('span', { className: `pill ${tgt.enabled ? 'ok' : ''}`, textContent: tgt.enabled ? t('targetEnabledBadge') : t('targetDisabledBadge') })
        ),
        el('p', {
          className: 'muted',
          textContent: `${tgt.platform || 'linux'}${tgt.revision ? ` · ${t('targetRevisionLabel', { rev: tgt.revision.slice(0, 12) })}` : ''}`,
        }),
        caps ? el('small', { className: 'muted', textContent: caps }) : null
      ));
    }
    targetsSlot.replaceChildren(
      el('p', { textContent: t('registeredTargets', { count: targets.length, list: listText }) }),
      cards
    );
  }

  function renderCapacityPanel(cap, targets) {
    let capacityVersion = cap.version;
    const capStatus = el('div');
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
        value: current.queueCapacity ?? '',
      });
      const cOv = el('input', {
        type: 'number',
        min: 1,
        placeholder: t('targetOverrideInherit'),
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
        el('table', {},
          el('thead', {}, el('tr', {},
            el('th', { textContent: t('colTarget') }),
            el('th', { textContent: t('queueCapacity') }),
            el('th', { textContent: t('maxConcurrency') })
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
            capacityVersion = updated.version;
            capStatus.replaceChildren(alertBox('success', t('capacityUpdated', { version: updated.version })));
          } catch (err) {
            capStatus.replaceChildren(alertBox('error', err.message));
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

    capacityCard.replaceChildren(el('h2', { textContent: t('capacityTitle') }), capForm);
  }

  function renderDesktopPanel(targets) {
    const desktopTargets = targets.filter(tgt => tgt.capabilities?.desktop || tgt.gui);
    const selectableTargets = desktopTargets.length ? desktopTargets : targets;
    const targetSelect = el('select', { 'aria-label': t('desktopTargetLabel') },
      ...selectableTargets.map(tgt => el('option', { value: tgt.id, textContent: tgt.id }))
    );
    const dStatus = el('div');
    const frameMeta = el('p', { className: 'muted' });
    const frameImg = el('img', { className: 'desktop-frame', alt: t('desktopPanelTitle'), hidden: 'hidden' });
    const textInput = el('input', { type: 'text', placeholder: t('desktopTextLabel') });
    const authInput = el('input', { type: 'password', placeholder: t('desktopAuthValueLabel') });

    let session = null;
    let lastFrame = null;

    function updateFrameView(res, detailObj) {
      session = res;
      if (detailObj && detailObj.frameId) {
        lastFrame = detailObj;
        frameMeta.textContent = t('desktopSessionState', {
          id: res.sessionId,
          state: res.state,
          width: detailObj.width,
          height: detailObj.height,
          geo: detailObj.geometryRevision,
        });
        if (detailObj.data) {
          frameImg.src = `data:${detailObj.mimeType || 'image/png'};base64,${detailObj.data}`;
          frameImg.hidden = false;
        }
      } else {
        frameMeta.textContent = `Session ${res.sessionId} · ${res.state}`;
      }
    }

    async function callDesktop(action, payload) {
      dStatus.replaceChildren();
      try {
        const res = await apiRequest(`/api/desktop/${action}`, { method: 'POST', body: payload });
        let parsedDetail = null;
        if (res.detail && res.detail.startsWith('{')) {
          try { parsedDetail = JSON.parse(res.detail); } catch { /* ignore */ }
        }
        updateFrameView(res, parsedDetail);
      } catch (err) {
        if (err.status === 404) {
          desktopCard.replaceChildren(
            el('h2', { textContent: t('desktopPanelTitle') }),
            alertBox('info', t('desktopUnavailable'))
          );
          return;
        }
        dStatus.replaceChildren(alertBox('error', err.message));
      }
    }

    frameImg.addEventListener('click', ev => {
      if (!session || !lastFrame || !frameImg.clientWidth || !frameImg.clientHeight) return;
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
      }).then(() => callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch }));
    });

    const openBtn = el('button', {
      type: 'button',
      className: 'btn small',
      textContent: t('desktopOpenBtn'),
      onClick: () => {
        const chosen = selectableTargets.find(tgt => tgt.id === targetSelect.value);
        if (!chosen?.revision) return;
        void runLocked(openBtn, () => callDesktop('open', { target: chosen.id, expectedTargetRevision: chosen.revision }));
      },
    });
    const observeBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('desktopObserveBtn'),
      onClick: () => session && void runLocked(observeBtn, () => callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch })),
    });
    const closeBtn = el('button', {
      type: 'button',
      className: 'btn danger small',
      textContent: t('desktopCloseBtn'),
      onClick: () => session && void runLocked(closeBtn, async () => {
        await callDesktop('close', { sessionId: session.sessionId, epoch: session.epoch });
        session = null;
        lastFrame = null;
        frameImg.hidden = true;
      }),
    });
    const sendTextBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('desktopSendTextBtn'),
      onClick: () => {
        if (!session || !lastFrame || !textInput.value) return;
        const seq = Number(lastFrame.nextInputSequence ?? 1);
        void runLocked(sendTextBtn, async () => {
          await callDesktop('input', {
            sessionId: session.sessionId,
            epoch: session.epoch,
            frameId: lastFrame.frameId,
            geometryRevision: lastFrame.geometryRevision,
            sequence: seq,
            requestKey: `text-${Date.now()}-${seq}`,
            actions: [{ type: 'text', text: textInput.value }],
          });
          textInput.value = '';
          await callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch });
        });
      },
    });
    const authBtn = el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('desktopAuthBtn'),
      onClick: () => {
        if (!session || !lastFrame) return;
        const seq = Number(lastFrame.nextInputSequence ?? 1);
        void runLocked(authBtn, async () => {
          await callDesktop('authenticate', {
            sessionId: session.sessionId,
            epoch: session.epoch,
            frameId: lastFrame.frameId,
            geometryRevision: lastFrame.geometryRevision,
            sequence: seq,
            requestKey: `auth-${Date.now()}-${seq}`,
            action: 'unlock',
            confirmed: true,
            value: authInput.value || null,
          });
          authInput.value = '';
          await callDesktop('observe', { sessionId: session.sessionId, epoch: session.epoch });
        });
      },
    });

    desktopCard.replaceChildren(
      el('h2', { textContent: t('desktopPanelTitle') }),
      dStatus,
      el('label', { className: 'field' }, t('desktopTargetLabel'), targetSelect),
      el('div', { className: 'actions' }, openBtn, observeBtn, closeBtn),
      frameMeta,
      frameImg,
      el('p', { className: 'muted', textContent: t('desktopClickHint') }),
      el('div', { className: 'actions inline-controls' }, textInput, sendTextBtn),
      el('div', { className: 'actions inline-controls' }, authInput, authBtn)
    );
  }

  async function renderAgentCliPanel() {
    agentCliCard.replaceChildren(el('h2', { textContent: t('agentCliTitle') }), el('p', { className: 'muted', textContent: t('loadingApp') }));
    try {
      const overview = await apiRequest('/api/agent-cli');
      const providers = overview?.providers ?? [];
      const eligibleTargets = overview?.targets ?? [];
      const cStatus = el('div');
      const resultSlot = el('div');

      const targetSelect = el('select', { 'aria-label': t('colTarget') },
        ...eligibleTargets.map(id => el('option', { value: id, textContent: id }))
      );
      const providerSelect = el('select', { 'aria-label': t('agentCliProviderLabel') },
        ...providers.map(p => el('option', { value: p.id, textContent: `${p.id} (${p.command})` }))
      );
      const lookupInput = el('input', { type: 'text', placeholder: t('agentCliLookupKeyLabel') });

      const historyBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('agentCliLoadHistoryBtn'),
        onClick: () => void runLocked(historyBtn, async () => {
          cStatus.replaceChildren();
          if (!targetSelect.value || !providerSelect.value) return;
          try {
            const page = await apiRequest(
              `/api/agent-cli/history?targetId=${encodeURIComponent(targetSelect.value)}&provider=${encodeURIComponent(providerSelect.value)}`
            );
            const entries = page?.entries ?? [];
            if (!entries.length) {
              resultSlot.replaceChildren(el('p', { className: 'muted', textContent: t('agentCliNoHistory') }));
              return;
            }
            resultSlot.replaceChildren(el('div', { className: 'table-wrap' }, el('table', {},
              el('thead', {}, el('tr', {},
                el('th', { textContent: t('colId') }),
                el('th', { textContent: t('agentCliProviderLabel') }),
                el('th', { textContent: t('colState') }),
                el('th', { textContent: t('colCreated') })
              )),
              el('tbody', {}, ...entries.map(item => el('tr', {},
                el('td', {}, el('code', { textContent: item.install.operationId.slice(0, 12) + '...' })),
                el('td', { textContent: `${item.install.provider} ${item.install.version || ''}` }),
                el('td', { textContent: item.job?.state || item.install.remoteState }),
                el('td', { textContent: formatDateTime(item.job?.createdAt) })
              )))
            )));
          } catch (err) {
            cStatus.replaceChildren(alertBox('error', err.message));
          }
        }),
      });

      const lookupBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('agentCliLookupBtn'),
        onClick: () => void runLocked(lookupBtn, async () => {
          cStatus.replaceChildren();
          const key = lookupInput.value.trim();
          if (!key || !targetSelect.value || !providerSelect.value) return;
          try {
            const res = await apiRequest(
              `/api/agent-cli/lookup?key=${encodeURIComponent(key)}&targetId=${encodeURIComponent(targetSelect.value)}&provider=${encodeURIComponent(providerSelect.value)}`
            );
            if (!res.found) {
              resultSlot.replaceChildren(el('p', { className: 'muted', textContent: t('agentCliLookupNotFound') }));
              return;
            }
            resultSlot.replaceChildren(el('pre', { className: 'code-block', textContent: JSON.stringify(res, null, 2) }));
          } catch (err) {
            cStatus.replaceChildren(alertBox('error', err.message));
          }
        }),
      });

      agentCliCard.replaceChildren(
        el('h2', { textContent: t('agentCliTitle') }),
        cStatus,
        el('p', { className: 'muted', textContent: t('agentCliProvidersLabel', { providers: providers.map(p => p.id).join(', ') || t('noneText') }) }),
        el('div', { className: 'grid-two' },
          el('label', { className: 'field' }, t('colTarget'), targetSelect),
          el('label', { className: 'field' }, t('agentCliProviderLabel'), providerSelect)
        ),
        el('div', { className: 'actions' }, historyBtn),
        el('div', { className: 'actions inline-controls' }, lookupInput, lookupBtn),
        resultSlot
      );
    } catch (err) {
      if (err.status === 404) {
        agentCliCard.replaceChildren(
          el('h2', { textContent: t('agentCliTitle') }),
          alertBox('info', t('agentCliUnavailable'))
        );
      } else {
        agentCliCard.replaceChildren(
          el('h2', { textContent: t('agentCliTitle') }),
          alertBox('error', err.message)
        );
      }
    }
  }

  try {
    const [targetsData, cap, policySnapshot] = await Promise.all([
      apiRequest('/api/targets'),
      apiRequest('/api/capacity'),
      apiRequest('/api/command-policy'),
    ]);
    const targets = targetsData?.targets ?? [];
    renderTargetsInventory(targets);
    renderCapacityPanel(cap, targets);
    policyCard.replaceChildren(el('h2', { textContent: t('commandPolicyTitle') }), el('div'));
    renderCommandPolicyPanel(policyCard.lastElementChild, { targets, policySnapshot });
    renderDesktopPanel(targets);
    await renderAgentCliPanel();
  } catch (err) {
    feedbackSlot.replaceChildren(alertBox('error', err.message));
  }
}
