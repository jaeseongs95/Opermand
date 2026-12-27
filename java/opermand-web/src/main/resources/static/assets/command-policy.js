import { API_ERROR_CODE, SOURCE_CONTRACT, TARGET_OS, apiRequest, createLinkedAbortController, isAbortError, probeSession, reauthWithToken } from './api.js';
import { COMMAND_IMPORT_DRAFT_KEY, createCommandLineImport } from './command-line-import.js';
import { ALERT_TONE, alertBox, el, mountLiveStepUp, runLocked, showToast } from './dom.js';
import { t } from './i18n.js';

function linesToArray(text) {
  return String(text ?? '')
    .split(/\r?\n/)
    .map(line => line.trim())
    .filter(Boolean);
}

function consumeImportDraft() {
  try {
    const raw = globalThis.sessionStorage?.getItem?.(COMMAND_IMPORT_DRAFT_KEY);
    if (!raw) return null;
    globalThis.sessionStorage.removeItem(COMMAND_IMPORT_DRAFT_KEY);
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed.command === 'string') {
      return parsed;
    }
  } catch {
    return null;
  }
  return null;
}

/**
 * @param {any} container
 * @param {{
 *   targets?: any[],
 *   policySnapshot?: any,
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 * }} [options]
 */
export function renderCommandPolicyPanel(
  container,
  { targets = [], policySnapshot, session = null, onSessionUpdated = null, isStale = () => false, signal = undefined } = {}
) {
  const feedbackSlot = el('div', { className: 'card-feedback' });
  const reviewSlot = el('div');
  const formHost = el('div');

  let revision = Number(policySnapshot?.revision ?? 0);
  let draftDoc = structuredClone(policySnapshot?.policy ?? { targets: [] });
  if (!Array.isArray(draftDoc.targets)) {
    draftDoc = { targets: [] };
  }
  let selectedIdx = draftDoc.targets.length > 0 ? 0 : -1;
  let reviewToken = '';
  let confirmingRemoveIdx = -1;

  const revisionMeta = el('p', {
    className: 'muted small-meta',
    textContent: t('commandPolicyRevision', { revision }),
  });
  const jsonArea = el('textarea', { rows: 10, spellcheck: 'false' });
  const ackCheck = el('input', { type: 'checkbox' });
  const reviewBtn = el('button', { type: 'button', className: 'btn secondary', textContent: t('policyReviewBtn') });
  const saveBtn = el('button', { type: 'submit', className: 'btn', textContent: t('savePolicy') });
  const saveHint = el('p', { className: 'muted small-meta', textContent: t('policySaveHint') });

  function syncSaveAvailability() {
    const ready = Boolean(reviewToken) && ackCheck.checked;
    saveBtn.disabled = !ready;
    saveHint.hidden = ready;
  }

  function invalidateReview() {
    reviewToken = '';
    reviewSlot.replaceChildren();
    syncSaveAvailability();
  }

  function syncRevisionText() {
    revisionMeta.textContent = t('commandPolicyRevision', { revision });
  }

  function syncJsonFromDraft() {
    jsonArea.value = JSON.stringify(draftDoc, null, 2);
  }

  function createEmptyRule(targetId, platform = TARGET_OS.LINUX) {
    return {
      targetId,
      profile: 'default',
      os: platform || TARGET_OS.LINUX,
      commands: [],
      deniedCommands: [],
      automaticUploads: false,
      automaticDownloads: false,
      automaticSudo: false,
      testServer: false,
      sourceExecutionContract: SOURCE_CONTRACT.NONE,
    };
  }

  function ensureTargetRuleForImport(targetId) {
    if (!targetId) return false;
    const rules = draftDoc.targets;
    let idx = rules.findIndex(r => r.targetId === targetId);
    if (idx < 0) {
      const metaTarget = targets.find(tgt => tgt.id === targetId);
      rules.push(createEmptyRule(targetId, metaTarget?.platform || TARGET_OS.LINUX));
      idx = rules.length - 1;
      syncJsonFromDraft();
      invalidateReview();
    }
    if (idx !== selectedIdx) {
      selectedIdx = idx;
      return true;
    }
    return false;
  }

  function renderVisualForm() {
    const pendingImport = consumeImportDraft();
    if (pendingImport?.targetId) {
      ensureTargetRuleForImport(pendingImport.targetId);
    }

    const rules = draftDoc.targets;
    const ruleSelect = el('select', { 'aria-label': t('policyTargetRuleLabel') },
      ...rules.map((r, i) => el('option', { value: String(i), textContent: `${r.targetId} (${r.os || TARGET_OS.LINUX})` }))
    );
    if (selectedIdx >= rules.length) {
      selectedIdx = rules.length - 1;
    }
    if (confirmingRemoveIdx !== selectedIdx) {
      confirmingRemoveIdx = -1;
    }
    ruleSelect.value = selectedIdx >= 0 ? String(selectedIdx) : '';
    ruleSelect.disabled = rules.length === 0;
    ruleSelect.addEventListener('change', () => {
      selectedIdx = Number(ruleSelect.value);
      confirmingRemoveIdx = -1;
      renderVisualForm();
    });

    const missingTargets = targets.filter(tgt => !rules.some(r => r.targetId === tgt.id));
    const addButtons = missingTargets.map(tgt => el('button', {
      type: 'button',
      className: 'btn secondary small',
      textContent: t('addTargetRule', { target: tgt.id }),
      onClick: () => {
        rules.push(createEmptyRule(tgt.id, tgt.platform || TARGET_OS.LINUX));
        selectedIdx = rules.length - 1;
        confirmingRemoveIdx = -1;
        invalidateReview();
        syncJsonFromDraft();
        renderVisualForm();
      },
    }));

    if (selectedIdx < 0 || !rules[selectedIdx]) {
      formHost.replaceChildren(
        el('div', { className: 'actions' }, ...addButtons),
        el('p', { className: 'muted', textContent: t('noneText') })
      );
      return;
    }

    const rule = rules[selectedIdx];
    const osSelect = el('select', {},
      el('option', { value: TARGET_OS.LINUX, textContent: TARGET_OS.LINUX }),
      el('option', { value: TARGET_OS.WINDOWS, textContent: TARGET_OS.WINDOWS })
    );
    osSelect.value = rule.os || TARGET_OS.LINUX;

    const sourceSelect = el('select', {},
      el('option', { value: SOURCE_CONTRACT.NONE, textContent: SOURCE_CONTRACT.NONE }),
      el('option', { value: SOURCE_CONTRACT.PYTHON_SOURCE_V1, textContent: SOURCE_CONTRACT.PYTHON_SOURCE_V1 })
    );
    sourceSelect.value = rule.sourceExecutionContract || SOURCE_CONTRACT.NONE;

    const autoUploads = el('input', { type: 'checkbox' });
    autoUploads.checked = Boolean(rule.automaticUploads);
    const autoDownloads = el('input', { type: 'checkbox' });
    autoDownloads.checked = Boolean(rule.automaticDownloads);
    const autoSudo = el('input', { type: 'checkbox' });
    autoSudo.checked = Boolean(rule.automaticSudo);
    const testServer = el('input', { type: 'checkbox' });
    testServer.checked = Boolean(rule.testServer);

    const allowArea = el('textarea', { rows: 6, spellcheck: 'false' });
    allowArea.value = (rule.commands ?? []).join('\n');
    const denyArea = el('textarea', { rows: 4, spellcheck: 'false' });
    denyArea.value = (rule.deniedCommands ?? []).join('\n');

    let importer = null;
    function commitRuleEdits() {
      rule.os = osSelect.value;
      rule.sourceExecutionContract = sourceSelect.value;
      rule.automaticUploads = autoUploads.checked;
      rule.automaticDownloads = autoDownloads.checked;
      rule.automaticSudo = autoSudo.checked;
      rule.testServer = testServer.checked;
      rule.commands = linesToArray(allowArea.value);
      rule.deniedCommands = linesToArray(denyArea.value);
      invalidateReview();
      syncJsonFromDraft();
      importer?.refresh();
    }

    importer = createCommandLineImport({
      commandsInput: allowArea,
      deniedInput: denyArea,
      onChange: commitRuleEdits,
      onError: msg => feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, msg)),
      getPlatform: () => osSelect.value || TARGET_OS.LINUX,
    });

    for (const control of [osSelect, sourceSelect, autoUploads, autoDownloads, autoSudo, testServer]) {
      control.addEventListener('change', commitRuleEdits);
    }
    allowArea.addEventListener('input', commitRuleEdits);
    denyArea.addEventListener('input', commitRuleEdits);

    const removeActionNodes = [];
    if (confirmingRemoveIdx === selectedIdx) {
      const confirmRemoveBtn = el('button', {
        type: 'button',
        className: 'btn danger small',
        textContent: t('confirmRemoveRule'),
        onClick: () => {
          rules.splice(selectedIdx, 1);
          selectedIdx = rules.length ? 0 : -1;
          confirmingRemoveIdx = -1;
          invalidateReview();
          syncJsonFromDraft();
          renderVisualForm();
        },
      });
      const cancelRemoveBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('cancelAction'),
        onClick: () => {
          confirmingRemoveIdx = -1;
          renderVisualForm();
        },
      });
      removeActionNodes.push(confirmRemoveBtn, cancelRemoveBtn);
      queueMicrotask(() => cancelRemoveBtn.focus?.());
    } else {
      removeActionNodes.push(el('button', {
        type: 'button',
        className: 'btn danger small',
        textContent: t('removeTargetRule'),
        onClick: () => {
          confirmingRemoveIdx = selectedIdx;
          renderVisualForm();
        },
      }));
    }

    formHost.replaceChildren(
      el('div', { className: 'row' },
        el('label', { className: 'field inline-field' }, t('policyTargetRuleLabel'), ruleSelect),
        el('div', { className: 'actions inline-controls' }, ...addButtons, ...removeActionNodes)
      ),
      el('p', { className: 'muted small-meta', textContent: `${t('policyProfileLabel')}: ${rule.profile || 'default'}` }),
      el('div', { className: 'grid-two' },
        el('label', { className: 'field' }, t('policyOsLabel'), osSelect),
        el('label', { className: 'field' }, t('policySourceContractLabel'), sourceSelect)
      ),
      el('div', { className: 'checkbox-grid' },
        el('label', { className: 'inline-check' }, autoUploads, ` ${t('policyAutoUploads')}`),
        el('label', { className: 'inline-check' }, autoDownloads, ` ${t('policyAutoDownloads')}`),
        el('label', { className: 'inline-check' }, autoSudo, ` ${t('policyAutoSudo')}`),
        el('label', { className: 'inline-check' }, testServer, ` ${t('policyTestServer')}`)
      ),
      el('div', { className: 'grid-two' },
        el('label', { className: 'field' }, t('policyAllowlistLabel'), allowArea),
        el('label', { className: 'field' }, t('policyDenylistLabel'), denyArea)
      ),
      importer.panel
    );

    if (pendingImport) {
      importer.open(pendingImport.command);
    }
  }

  let reviewSeq = 0;
  let reviewAbort = null;

  function validatePolicyDoc(doc) {
    if (!doc || typeof doc !== 'object' || Array.isArray(doc) || !Array.isArray(doc.targets)) {
      return false;
    }
    for (const rule of doc.targets) {
      if (!rule || typeof rule !== 'object' || Array.isArray(rule)) {
        return false;
      }
      if (rule.targetId !== undefined && typeof rule.targetId !== 'string') {
        return false;
      }
      if (rule.os !== undefined && rule.os !== null && typeof rule.os !== 'string') {
        return false;
      }
      if (rule.profile !== undefined && rule.profile !== null && typeof rule.profile !== 'string') {
        return false;
      }
      if (rule.sourceExecutionContract !== undefined && rule.sourceExecutionContract !== null && typeof rule.sourceExecutionContract !== 'string') {
        return false;
      }
      for (const boolKey of ['automaticUploads', 'automaticDownloads', 'automaticSudo', 'testServer']) {
        if (rule[boolKey] !== undefined && rule[boolKey] !== null && typeof rule[boolKey] !== 'boolean') {
          return false;
        }
      }
      if (rule.commands !== undefined && rule.commands !== null
          && (!Array.isArray(rule.commands) || !rule.commands.every(c => typeof c === 'string'))) {
        return false;
      }
      if (rule.deniedCommands !== undefined && rule.deniedCommands !== null
          && (!Array.isArray(rule.deniedCommands) || !rule.deniedCommands.every(c => typeof c === 'string'))) {
        return false;
      }
    }
    return true;
  }

  reviewBtn.addEventListener('click', () => void runLocked(reviewBtn, async () => {
    const seq = ++reviewSeq;
    reviewAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    reviewAbort = linked;
    feedbackSlot.replaceChildren();
    try {
      const parsed = JSON.parse(jsonArea.value);
      if (!validatePolicyDoc(parsed)) {
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('policyJsonInvalidObject')));
        return;
      }
      const rev = await apiRequest('/api/command-policy/review', {
        method: 'POST',
        body: { policy: parsed, expectedRevision: revision },
        signal: linked.signal,
      });
      if (isStale() || seq !== reviewSeq) return;
      reviewToken = rev.reviewToken;
      draftDoc = rev.policy;
      syncJsonFromDraft();
      renderVisualForm();
      syncSaveAvailability();
      reviewSlot.replaceChildren(alertBox(ALERT_TONE.INFO, t('policyReviewSummary', {
        added: (rev.addedTargets || []).join(', ') || t('noneText'),
        removed: (rev.removedTargets || []).join(', ') || t('noneText'),
        changed: (rev.changedTargets || []).join(', ') || t('noneText'),
      })));
    } catch (err) {
      if (!isAbortError(err) && !isStale() && seq === reviewSeq) {
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
      }
    } finally {
      linked.dispose();
    }
  }));

  const applyJsonBtn = el('button', {
    type: 'button',
    className: 'btn secondary small',
    textContent: t('applyJsonToForm'),
    onClick: () => {
      feedbackSlot.replaceChildren();
      const prevDraft = draftDoc;
      const prevSelectedIdx = selectedIdx;
      const prevConfirmingRemoveIdx = confirmingRemoveIdx;
      try {
        const parsed = JSON.parse(jsonArea.value);
        if (!validatePolicyDoc(parsed)) {
          draftDoc = prevDraft;
          selectedIdx = prevSelectedIdx;
          confirmingRemoveIdx = prevConfirmingRemoveIdx;
          renderVisualForm();
          feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('policyJsonInvalidObject')));
          return;
        }
        draftDoc = parsed;
        selectedIdx = draftDoc.targets.length ? 0 : -1;
        confirmingRemoveIdx = -1;
        invalidateReview();
        renderVisualForm();
      } catch (err) {
        draftDoc = prevDraft;
        selectedIdx = prevSelectedIdx;
        confirmingRemoveIdx = prevConfirmingRemoveIdx;
        renderVisualForm();
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
      }
    },
  });

  jsonArea.addEventListener('input', invalidateReview);
  ackCheck.addEventListener('change', syncSaveAvailability);

  async function submitPolicySave() {
    try {
      const parsed = JSON.parse(jsonArea.value);
      const saved = await apiRequest('/api/command-policy', {
        method: 'POST',
        body: { policy: parsed, expectedRevision: revision, reviewToken, acknowledged: ackCheck.checked },
      });
      if (isStale()) return;
      revision = saved.revision;
      draftDoc = saved.policy;
      ackCheck.checked = false;
      confirmingRemoveIdx = -1;
      syncRevisionText();
      invalidateReview();
      syncJsonFromDraft();
      renderVisualForm();
      const msg = t('commandPolicySaved', { revision: saved.revision });
      feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
      showToast(msg, ALERT_TONE.SUCCESS);
    } catch (err) {
      if (isStale()) return;
      if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
        await mountLiveStepUp(feedbackSlot, {
          session,
          onSessionUpdated,
          probeSession,
          reauth: reauthWithToken,
          retryFn: submitPolicySave,
          lockButtons: [saveBtn, reviewBtn],
          isStale,
        });
      } else {
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, err.message));
        feedbackSlot.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' });
        showToast(err.message, ALERT_TONE.ERROR, 4500);
      }
    } finally {
      syncSaveAvailability();
    }
  }

  const policyForm = el('form', {
    onSubmit: async ev => {
      ev.preventDefault();
      feedbackSlot.replaceChildren();
      if (!reviewToken) {
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t('policyReviewFirstError')));
        return;
      }
      await runLocked(saveBtn, submitPolicySave, { syncDisabled: syncSaveAvailability });
    },
  },
  revisionMeta,
  feedbackSlot,
  formHost,
  el('details', { className: 'policy-details' },
    el('summary', { textContent: t('commandPolicyAdvancedJson') }),
    el('label', { className: 'field' }, t('commandPolicyJson'), jsonArea),
    el('div', { className: 'actions' }, applyJsonBtn)
  ),
  reviewSlot,
  el('label', { className: 'inline-check' }, ackCheck, ` ${t('acknowledgePolicyChange')}`),
  saveHint,
  el('div', { className: 'actions' }, reviewBtn, saveBtn));

  syncJsonFromDraft();
  renderVisualForm();
  syncSaveAvailability();
  container.replaceChildren(policyForm);
}
