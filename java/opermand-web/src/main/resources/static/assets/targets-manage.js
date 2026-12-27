import {
  API_ERROR_CODE,
  AUTH_METHOD,
  OPERATION_STATE,
  PROFILE_MODE,
  SECRET_UPDATE_ACTION,
  TARGET_OS,
  UI_STATUS_STATE,
  apiRequest,
  createLinkedAbortController,
  isAbortError,
  probeSession,
  reauthWithToken,
} from './api.js';
import {
  ALERT_TONE,
  alertBox,
  attachImeSafeEnter,
  createEmptyState,
  createLoadingState,
  el,
  makeStatusPill,
  mountLiveStepUp,
  runLocked,
  showErrorFeedback,
  showToast,
} from './dom.js';
import { t } from './i18n.js';

const TARGET_ID_DIRECT_RE = /^[a-z][a-z0-9_-]{0,28}$/;
const TARGET_ID_FULL_RE = /^[a-z][a-z0-9_-]{0,31}$/;
const SHA256_PIN_RE = /^SHA256:[A-Za-z0-9+/]{43}$/;

function optionalTrimmed(val) {
  if (typeof val !== 'string') return null;
  const s = val.trim();
  return s.length > 0 ? s : null;
}

function parseOptionalPositiveInt(val) {
  if (val === null || val === undefined || String(val).trim() === '') {
    return null;
  }
  const n = Number(String(val).trim());
  if (!Number.isInteger(n) || n < 1 || n > 1000) {
    return Number.NaN;
  }
  return n;
}

export function validateTargetFormInput(values, { isEdit = false } = {}) {
  const mode = values.profileMode === PROFILE_MODE.EXISTING ? PROFILE_MODE.EXISTING : PROFILE_MODE.DIRECT;
  const os = values.os === TARGET_OS.WINDOWS ? TARGET_OS.WINDOWS : TARGET_OS.LINUX;
  if (!isEdit) {
    const id = (values.targetId || '').trim();
    const pat = mode === PROFILE_MODE.DIRECT ? TARGET_ID_DIRECT_RE : TARGET_ID_FULL_RE;
    if (!pat.test(id)) {
      return { ok: false, key: mode === PROFILE_MODE.DIRECT ? 'targetErrIdDirect' : 'targetErrIdFull' };
    }
  }
  if (mode === PROFILE_MODE.DIRECT) {
    const host = (values.host || '').trim();
    const user = (values.user || '').trim();
    const port = Number(values.port ?? 22);
    const pin = (values.trustedHostKey || '').trim();
    if (!host || host.length > 253) {
      return { ok: false, key: 'targetErrHost' };
    }
    if (!Number.isInteger(port) || port < 1 || port > 65535) {
      return { ok: false, key: 'targetErrPort' };
    }
    if (!user || user.length > 256) {
      return { ok: false, key: 'targetErrUser' };
    }
    if (!SHA256_PIN_RE.test(pin)) {
      return { ok: false, key: 'targetErrHostKeyPin' };
    }
    if (os === TARGET_OS.WINDOWS && optionalTrimmed(values.workdir)) {
      return { ok: false, key: 'targetErrWindowsWorkdir' };
    }
    if (os === TARGET_OS.WINDOWS && Boolean(values.tty)) {
      return { ok: false, key: 'targetErrWindowsTty' };
    }
  } else {
    const rp = (values.readProfile || '').trim();
    const wp = (values.writeProfile || '').trim();
    if (!rp || !wp || rp === wp) {
      return { ok: false, key: 'targetErrProfilesDistinct' };
    }
  }
  const qCap = parseOptionalPositiveInt(values.queueCapacity);
  if (Number.isNaN(qCap)) {
    return { ok: false, key: 'targetErrCapacityRange' };
  }
  const maxConc = parseOptionalPositiveInt(values.maxConcurrency);
  if (Number.isNaN(maxConc)) {
    return { ok: false, key: 'targetErrCapacityRange' };
  }
  return { ok: true };
}

export function buildAttachPayload(values, expectedVersion) {
  const mode = values.profileMode === PROFILE_MODE.EXISTING ? PROFILE_MODE.EXISTING : PROFILE_MODE.DIRECT;
  const os = values.os === TARGET_OS.WINDOWS ? TARGET_OS.WINDOWS : TARGET_OS.LINUX;
  const payload = {
    expectedVersion,
    targetId: (values.targetId || '').trim(),
    displayName: optionalTrimmed(values.displayName),
    os,
    enabled: Boolean(values.enabled ?? true),
    profileMode: mode,
    allowedRoot: os === TARGET_OS.LINUX ? optionalTrimmed(values.allowedRoot) : null,
    posixPython: os === TARGET_OS.LINUX ? optionalTrimmed(values.posixPython) : null,
    windowsWorkdir: os === TARGET_OS.WINDOWS ? optionalTrimmed(values.windowsWorkdir) : null,
    windowsPython: os === TARGET_OS.WINDOWS ? optionalTrimmed(values.windowsPython) : null,
    queueCapacity: parseOptionalPositiveInt(values.queueCapacity),
    maxConcurrency: parseOptionalPositiveInt(values.maxConcurrency),
  };
  if (mode === PROFILE_MODE.DIRECT) {
    Object.assign(payload, {
      host: (values.host || '').trim(),
      port: Number(values.port ?? 22),
      user: (values.user || '').trim(),
      trustedHostKey: (values.trustedHostKey || '').trim(),
      via: optionalTrimmed(values.via),
      auth: values.auth || AUTH_METHOD.KEY,
      keyRef: optionalTrimmed(values.keyRef),
      workdir: os === TARGET_OS.LINUX ? optionalTrimmed(values.workdir) : null,
      cert: Boolean(values.cert),
      keychainEntry: optionalTrimmed(values.keychainEntry),
      tty: os === TARGET_OS.LINUX ? Boolean(values.tty) : false,
      privateKey: values.privateKey ? values.privateKey : null,
      password: values.password ? values.password : null,
      passphrase: values.passphrase ? values.passphrase : null,
    });
  } else {
    Object.assign(payload, {
      readProfile: (values.readProfile || '').trim(),
      writeProfile: (values.writeProfile || '').trim(),
    });
  }
  return payload;
}

export function buildUpdatePayload(values, expectedVersion) {
  const mode = values.profileMode === PROFILE_MODE.EXISTING ? PROFILE_MODE.EXISTING : PROFILE_MODE.DIRECT;
  const os = values.os === TARGET_OS.WINDOWS ? TARGET_OS.WINDOWS : TARGET_OS.LINUX;
  const payload = {
    expectedVersion,
    displayName: optionalTrimmed(values.displayName),
    os,
    enabled: Boolean(values.enabled ?? true),
    profileMode: mode,
    allowedRoot: os === TARGET_OS.LINUX ? optionalTrimmed(values.allowedRoot) : null,
    posixPython: os === TARGET_OS.LINUX ? optionalTrimmed(values.posixPython) : null,
    windowsWorkdir: os === TARGET_OS.WINDOWS ? optionalTrimmed(values.windowsWorkdir) : null,
    windowsPython: os === TARGET_OS.WINDOWS ? optionalTrimmed(values.windowsPython) : null,
    queueCapacity: parseOptionalPositiveInt(values.queueCapacity),
    maxConcurrency: parseOptionalPositiveInt(values.maxConcurrency),
  };
  if (mode === PROFILE_MODE.DIRECT) {
    const pkAction = values.privateKeyAction || SECRET_UPDATE_ACTION.KEEP;
    const pwAction = values.passwordAction || SECRET_UPDATE_ACTION.KEEP;
    const phAction = values.passphraseAction || SECRET_UPDATE_ACTION.KEEP;
    Object.assign(payload, {
      host: (values.host || '').trim(),
      port: Number(values.port ?? 22),
      user: (values.user || '').trim(),
      trustedHostKey: (values.trustedHostKey || '').trim(),
      via: optionalTrimmed(values.via),
      auth: values.auth || AUTH_METHOD.KEY,
      keyRef: optionalTrimmed(values.keyRef),
      workdir: os === TARGET_OS.LINUX ? optionalTrimmed(values.workdir) : null,
      cert: Boolean(values.cert),
      keychainEntry: optionalTrimmed(values.keychainEntry),
      tty: os === TARGET_OS.LINUX ? Boolean(values.tty) : false,
      privateKeyAction: pkAction,
      privateKey: pkAction === SECRET_UPDATE_ACTION.REPLACE ? (values.privateKey || '') : null,
      passwordAction: pwAction,
      password: pwAction === SECRET_UPDATE_ACTION.REPLACE ? (values.password || '') : null,
      passphraseAction: phAction,
      passphrase: phAction === SECRET_UPDATE_ACTION.REPLACE ? (values.passphrase || '') : null,
    });
  } else {
    Object.assign(payload, {
      readProfile: (values.readProfile || '').trim(),
      writeProfile: (values.writeProfile || '').trim(),
    });
  }
  return payload;
}

export function buildTogglePayload(targetView, expectedVersion) {
  return buildUpdatePayload({
    ...targetView,
    enabled: !targetView.enabled,
    privateKeyAction: SECRET_UPDATE_ACTION.KEEP,
    passwordAction: SECRET_UPDATE_ACTION.KEEP,
    passphraseAction: SECRET_UPDATE_ACTION.KEEP,
  }, expectedVersion);
}

/**
 * @param {any} container
 * @param {{
 *   isStale?: () => boolean,
 *   signal?: AbortSignal,
 *   session?: any,
 *   onSessionUpdated?: ((session: any) => void) | null,
 *   onTargetsChanged?: () => Promise<void>,
 *   onOpenCapacityTab?: (() => void) | null,
 *   loadFallbackTargets?: (() => any) | null,
 * }} [options]
 */
export async function renderManagedTargetsPanel(
  container,
  {
    isStale = () => false,
    signal = undefined,
    session = null,
    onSessionUpdated = null,
    onTargetsChanged = async () => {},
    onOpenCapacityTab = null,
    loadFallbackTargets = null,
  } = {}
) {
  const feedbackSlot = el('div', { className: 'card-feedback' });
  const formSlot = el('div');
  const listSlot = el('div', {}, createLoadingState());
  /** @type {{ version?: any, targets?: any[], profiles?: any[] } | null} */
  let inventory = null;
  let formMode = null; // null | 'new' | targetId
  let loadSeq = 0;
  let loadAbort = null;
  /** @type {Map<string, { reachable?: boolean, latencyMs?: number, statusCode?: any, summary?: any }>} */
  const testResults = new Map();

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

  function renderForm(editingTarget) {
    if (!formMode) {
      formSlot.replaceChildren();
      return;
    }
    const isEdit = Boolean(editingTarget);
    const profiles = inventory?.profiles ?? [];
    const formErrorSlot = el('div');

    const idInput = el('input', {
      id: 'tm-id',
      type: 'text',
      value: isEdit ? editingTarget.id : '',
      placeholder: 'prod-web-01',
      readOnly: isEdit,
      disabled: isEdit,
    });
    const displayInput = el('input', {
      id: 'tm-display',
      type: 'text',
      value: editingTarget?.displayName || '',
      placeholder: 'Production Web 01',
    });
    const osSelect = el('select', { id: 'tm-os' },
      el('option', { value: TARGET_OS.LINUX, textContent: 'Linux', selected: (editingTarget?.os || TARGET_OS.LINUX) === TARGET_OS.LINUX }),
      el('option', { value: TARGET_OS.WINDOWS, textContent: 'Windows', selected: editingTarget?.os === TARGET_OS.WINDOWS })
    );
    const enabledCheck = el('input', {
      id: 'tm-enabled',
      type: 'checkbox',
      checked: editingTarget ? Boolean(editingTarget.enabled) : true,
    });

    const initialMode = editingTarget?.profileMode || PROFILE_MODE.DIRECT;
    const modeSelect = el('select', { id: 'tm-mode' },
      el('option', { value: PROFILE_MODE.DIRECT, textContent: t('targetModeDirect'), selected: initialMode === PROFILE_MODE.DIRECT }),
      el('option', { value: PROFILE_MODE.EXISTING, textContent: t('targetModeExisting'), selected: initialMode === PROFILE_MODE.EXISTING })
    );

    // Direct SSH inputs
    const hostInput = el('input', { id: 'tm-host', type: 'text', value: editingTarget?.host || '', placeholder: '10.0.1.25' });
    const portInput = el('input', { id: 'tm-port', type: 'number', min: 1, max: 65535, value: String(editingTarget?.port ?? 22) });
    const userInput = el('input', { id: 'tm-user', type: 'text', value: editingTarget?.user || '', placeholder: 'ops' });
    const pinInput = el('input', {
      id: 'tm-pin',
      type: 'text',
      value: editingTarget?.trustedHostKey || '',
      placeholder: 'SHA256:...',
    });
    const authSelect = el('select', { id: 'tm-auth' },
      el('option', { value: AUTH_METHOD.KEY, textContent: t('targetAuthKey'), selected: (editingTarget?.auth || AUTH_METHOD.KEY) === AUTH_METHOD.KEY }),
      el('option', { value: AUTH_METHOD.PASSWORD, textContent: t('targetAuthPassword'), selected: editingTarget?.auth === AUTH_METHOD.PASSWORD }),
      el('option', { value: AUTH_METHOD.AGENT, textContent: t('targetAuthAgent'), selected: editingTarget?.auth === AUTH_METHOD.AGENT }),
      el('option', { value: AUTH_METHOD.KEYCHAIN, textContent: t('targetAuthKeychain'), selected: editingTarget?.auth === AUTH_METHOD.KEYCHAIN })
    );

    const viaOptions = [el('option', { value: '', textContent: t('targetViaNone') })];
    for (const p of profiles) {
      if (isEdit && p.ownerTargetId === editingTarget.id) continue;
      viaOptions.push(el('option', {
        value: p.alias,
        textContent: `${p.alias} (${p.user}@${p.host}:${p.port})`,
        selected: editingTarget?.via === p.alias,
      }));
    }
    const viaSelect = el('select', { id: 'tm-via' }, ...viaOptions);

    const keyRefInput = el('input', { id: 'tm-keyref', type: 'text', value: editingTarget?.keyRef || '', placeholder: '~/.ssh/id_ed25519' });
    const keychainInput = el('input', { id: 'tm-keychain', type: 'text', value: editingTarget?.keychainEntry || '', placeholder: 'ssh-mcp/alias' });
    const workdirInput = el('input', { id: 'tm-workdir', type: 'text', value: editingTarget?.workdir || '', placeholder: '/srv/app' });
    const certCheck = el('input', { id: 'tm-cert', type: 'checkbox', checked: Boolean(editingTarget?.cert) });
    const ttyCheck = el('input', { id: 'tm-tty', type: 'checkbox', checked: Boolean(editingTarget?.tty) });

    function makeSecretControl({ id, labelText, hasStored, multiline = false, placeholder = '' }) {
      const select = el('select', { id: `${id}-action`, 'aria-label': `${labelText} (${t('targetSecretActionLabel')})` },
        el('option', { value: SECRET_UPDATE_ACTION.KEEP, textContent: hasStored ? t('targetSecretKeep') : t('targetSecretUnchanged'), selected: true }),
        el('option', { value: SECRET_UPDATE_ACTION.REPLACE, textContent: t('targetSecretReplace') }),
        hasStored ? el('option', { value: SECRET_UPDATE_ACTION.CLEAR, textContent: t('targetSecretClear') }) : null
      );
      const input = multiline
        ? el('textarea', { id, rows: 4, placeholder, className: 'mono' })
        : el('input', { id, type: 'password', placeholder, autocomplete: 'new-password' });

      function syncVisibility() {
        if (isEdit) {
          input.hidden = select.value !== SECRET_UPDATE_ACTION.REPLACE;
        }
      }
      select.addEventListener('change', syncVisibility);
      input.addEventListener('input', syncVisibility);
      syncVisibility();

      const wrapper = el('div', { className: 'field secret-control' },
        el('div', { className: 'row' },
          el('label', { for: id, textContent: labelText }),
          hasStored ? el('span', { className: 'pill ok', textContent: t('targetSecretStoredBadge') }) : null
        ),
        isEdit ? select : null,
        input
      );
      return {
        wrapper,
        read: () => {
          if (!isEdit) {
            return { action: input.value ? SECRET_UPDATE_ACTION.REPLACE : SECRET_UPDATE_ACTION.KEEP, value: input.value };
          }
          return { action: select.value, value: input.value };
        },
      };
    }

    const privateKeyCtrl = makeSecretControl({
      id: 'tm-private-key',
      labelText: t('targetPrivateKeyLabel'),
      hasStored: Boolean(editingTarget?.hasStoredKey),
      multiline: true,
      placeholder: '-----BEGIN OPENSSH PRIVATE KEY-----',
    });
    const passphraseCtrl = makeSecretControl({
      id: 'tm-passphrase',
      labelText: t('targetPassphraseLabel'),
      hasStored: Boolean(editingTarget?.hasStoredPassphrase),
      placeholder: t('targetSecretOptionalHint'),
    });
    const passwordCtrl = makeSecretControl({
      id: 'tm-password',
      labelText: t('targetPasswordLabel'),
      hasStored: Boolean(editingTarget?.hasStoredPassword),
      placeholder: t('targetSecretOptionalHint'),
    });

    // Existing profile selects
    const readOptions = profiles.map(p => el('option', {
      value: p.alias,
      textContent: `${p.alias} (${p.user}@${p.host}:${p.port})`,
      selected: editingTarget?.readProfile === p.alias,
    }));
    const writeOptions = profiles.map(p => el('option', {
      value: p.alias,
      textContent: `${p.alias} (${p.user}@${p.host}:${p.port})`,
      selected: editingTarget?.writeProfile === p.alias,
    }));
    const readProfileSelect = el('select', { id: 'tm-read-profile' }, ...readOptions);
    const writeProfileSelect = el('select', { id: 'tm-write-profile' }, ...writeOptions);

    // Platform execution fields (per-target capacity overrides are managed centrally under Servers -> Capacity)
    const allowedRootInput = el('input', { id: 'tm-allowed-root', type: 'text', value: editingTarget?.allowedRoot || '', placeholder: '/srv/app' });
    const posixPythonInput = el('input', { id: 'tm-posix-python', type: 'text', value: editingTarget?.posixPython || '', placeholder: '/usr/bin/python3' });
    const winWorkdirInput = el('input', { id: 'tm-win-workdir', type: 'text', value: editingTarget?.windowsWorkdir || '', placeholder: 'C:\\Work' });
    const winPythonInput = el('input', { id: 'tm-win-python', type: 'text', value: editingTarget?.windowsPython || '', placeholder: 'C:\\Python312\\python.exe' });

    const keyGroup = el('div', { id: 'tm-auth-key-group' },
      el('label', { className: 'field' }, t('targetKeyRefLabel'), keyRefInput),
      privateKeyCtrl.wrapper,
      passphraseCtrl.wrapper,
      el('label', { className: 'inline-check' }, certCheck, ` ${t('targetCertLabel')}`)
    );
    const pwGroup = el('div', { id: 'tm-auth-password-group' }, passwordCtrl.wrapper);
    const kcGroup = el('div', { id: 'tm-auth-keychain-group' },
      el('label', { className: 'field' }, t('targetKeychainEntryLabel'), keychainInput)
    );

    const directBox = el('div', { className: 'target-mode-section' },
      el('div', { className: 'grid-two' },
        el('label', { className: 'field' }, t('targetHostLabel'), hostInput),
        el('label', { className: 'field' }, t('targetPortLabel'), portInput)
      ),
      el('div', { className: 'grid-two' },
        el('label', { className: 'field' }, t('targetUserLabel'), userInput),
        el('label', { className: 'field' }, t('targetAuthMethodLabel'), authSelect)
      ),
      el('label', { className: 'field' },
        t('targetHostKeyPinLabel'),
        pinInput,
        el('small', { className: 'muted', textContent: t('targetHostKeyPinHint') })
      ),
      el('label', { className: 'field' }, t('targetViaLabel'), viaSelect),
      keyGroup,
      pwGroup,
      kcGroup
    );

    const existingBox = el('div', { className: 'target-mode-section' },
      profiles.length < 2
        ? alertBox(ALERT_TONE.INFO, t('targetExistingProfilesEmpty'))
        : el('div', { className: 'grid-two' },
          el('label', { className: 'field' }, t('targetReadProfileLabel'), readProfileSelect),
          el('label', { className: 'field' }, t('targetWriteProfileLabel'), writeProfileSelect)
        )
    );

    const linuxDirectWorkdirField = el('label', { className: 'field' }, t('targetWorkdirLabel'), workdirInput);
    const linuxDirectTtyField = el('label', { className: 'inline-check' }, ttyCheck, ` ${t('targetTtyLabel')}`);
    const linuxAdvancedBox = el('div', {},
      el('div', { className: 'grid-two' },
        linuxDirectWorkdirField,
        el('label', { className: 'field' }, t('targetAllowedRootLabel'), allowedRootInput)
      ),
      el('div', { className: 'grid-two' },
        el('label', { className: 'field' }, t('targetPosixPythonLabel'), posixPythonInput),
        linuxDirectTtyField
      )
    );

    const windowsAdvancedBox = el('div', {},
      el('div', { className: 'grid-two' },
        el('label', { className: 'field' }, t('targetWindowsWorkdirLabel'), winWorkdirInput),
        el('label', { className: 'field' }, t('targetWindowsPythonLabel'), winPythonInput)
      )
    );

    function syncFormSections() {
      const mode = modeSelect.value;
      const os = osSelect.value;
      const auth = authSelect.value;
      directBox.hidden = mode !== PROFILE_MODE.DIRECT;
      existingBox.hidden = mode !== PROFILE_MODE.EXISTING;
      linuxAdvancedBox.hidden = os !== TARGET_OS.LINUX;
      linuxDirectWorkdirField.hidden = mode !== PROFILE_MODE.DIRECT || os !== TARGET_OS.LINUX;
      linuxDirectTtyField.hidden = mode !== PROFILE_MODE.DIRECT || os !== TARGET_OS.LINUX;
      windowsAdvancedBox.hidden = os !== TARGET_OS.WINDOWS;
      keyGroup.hidden = auth !== AUTH_METHOD.KEY && auth !== AUTH_METHOD.AGENT;
      pwGroup.hidden = auth !== AUTH_METHOD.PASSWORD && auth !== AUTH_METHOD.AGENT;
      kcGroup.hidden = auth !== AUTH_METHOD.KEYCHAIN;
    }

    modeSelect.addEventListener('change', syncFormSections);
    osSelect.addEventListener('change', syncFormSections);
    authSelect.addEventListener('change', syncFormSections);

    const saveBtn = el('button', { type: 'submit', className: 'btn', id: 'tm-submit-btn', textContent: isEdit ? t('save') : t('targetCreateBtn') });
    const cancelBtn = el('button', {
      type: 'button',
      className: 'btn secondary',
      textContent: t('cancelAction'),
      onClick: () => {
        formMode = null;
        renderForm(null);
      },
    });

    async function submitForm() {
      const pk = privateKeyCtrl.read();
      const pw = passwordCtrl.read();
      const ph = passphraseCtrl.read();
      const values = {
        targetId: idInput.value,
        displayName: displayInput.value,
        os: osSelect.value,
        enabled: enabledCheck.checked,
        profileMode: modeSelect.value,
        host: hostInput.value,
        port: portInput.value,
        user: userInput.value,
        trustedHostKey: pinInput.value,
        via: viaSelect.value,
        auth: authSelect.value,
        keyRef: keyRefInput.value,
        workdir: workdirInput.value,
        cert: certCheck.checked,
        keychainEntry: keychainInput.value,
        tty: ttyCheck.checked,
        privateKeyAction: pk.action,
        privateKey: pk.value,
        passwordAction: pw.action,
        password: pw.value,
        passphraseAction: ph.action,
        passphrase: ph.value,
        readProfile: readProfileSelect.value,
        writeProfile: writeProfileSelect.value,
        allowedRoot: allowedRootInput.value,
        posixPython: posixPythonInput.value,
        windowsWorkdir: winWorkdirInput.value,
        windowsPython: winPythonInput.value,
        queueCapacity: editingTarget?.queueCapacity ?? null,
        maxConcurrency: editingTarget?.maxConcurrency ?? null,
      };
      const check = validateTargetFormInput(values, { isEdit });
      if (!check.ok) {
        formErrorSlot.replaceChildren(alertBox(ALERT_TONE.ERROR, t(check.key)));
        return;
      }
      formErrorSlot.replaceChildren();
      try {
        if (isEdit) {
          await apiRequest(`/api/targets/manage/${encodeURIComponent(editingTarget.id)}`, {
            method: 'PUT',
            body: buildUpdatePayload(values, inventory.version),
          });
        } else {
          await apiRequest('/api/targets/manage', {
            method: 'POST',
            body: buildAttachPayload(values, inventory.version),
          });
        }
        if (isStale()) return;
        const msg = isEdit ? t('targetUpdatedMsg', { id: editingTarget.id }) : t('targetAttachedMsg', { id: values.targetId.trim() });
        formMode = null;
        renderForm(null);
        feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
        showToast(msg, ALERT_TONE.SUCCESS);
        await loadInventory();
        await onTargetsChanged();
      } catch (err) {
        if (isStale()) return;
        if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
          await showStepUpPrompt(submitForm, [saveBtn]);
        } else {
          showErrorFeedback(formErrorSlot, err.message);
        }
      }
    }

    const capacityNote = el('div', { className: 'env-scope-note' },
      el('span', { className: 'muted small-meta', textContent: t('targetCapacityManagedHint') }),
      onOpenCapacityTab
        ? el('button', {
          type: 'button',
          className: 'link-btn small-link',
          textContent: t('targetCapacityOpenTabLink'),
          onClick: () => onOpenCapacityTab(),
        })
        : null
    );

    const form = el('form', {
      id: 'target-manage-form',
      className: 'target-manage-form card',
      onSubmit: ev => {
        ev.preventDefault();
        void runLocked(saveBtn, submitForm);
      },
    },
    el('div', { className: 'section-header' },
      el('h3', { textContent: isEdit ? t('targetEditTitle', { id: editingTarget.id }) : t('targetAddTitle') })
    ),
    formErrorSlot,
    el('div', { className: 'grid-two' },
      el('label', { className: 'field' }, t('targetIdLabel'), idInput, !isEdit ? el('small', { className: 'muted', textContent: t('targetIdHint') }) : null),
      el('label', { className: 'field' }, t('targetDisplayNameLabel'), displayInput)
    ),
    el('div', { className: 'grid-two' },
      el('label', { className: 'field' }, t('targetOsLabel'), osSelect),
      el('label', { className: 'field' }, t('targetProfileModeLabel'), modeSelect)
    ),
    el('label', { className: 'inline-check' }, enabledCheck, ` ${t('targetEnabledCheckbox')}`),
    directBox,
    existingBox,
    el('details', { className: 'advanced-box' },
      el('summary', { textContent: t('targetAdvancedSection') }),
      linuxAdvancedBox,
      windowsAdvancedBox,
      capacityNote
    ),
    el('div', { className: 'actions' }, saveBtn, cancelBtn));

    for (const inp of [idInput, displayInput, hostInput, userInput, pinInput, keyRefInput, keychainInput, workdirInput, allowedRootInput, posixPythonInput, winWorkdirInput, winPythonInput]) {
      attachImeSafeEnter(inp);
    }
    syncFormSections();
    formSlot.replaceChildren(form);
  }

  function renderCards() {
    const targets = inventory?.targets ?? [];
    const refreshBtn = el('button', {
      type: 'button',
      id: 'target-refresh-btn',
      className: 'btn secondary small',
      textContent: t('refresh'),
    });
    refreshBtn.addEventListener('click', () => void runLocked(refreshBtn, loadInventory));
    const headerRow = el('div', { className: 'section-header' },
      el('p', { className: 'muted small-meta', textContent: t('registeredTargets', { count: targets.length }) }),
      el('div', { className: 'actions inline-controls' },
        refreshBtn,
        el('button', {
          type: 'button',
          id: 'target-add-btn',
          className: 'btn small',
          textContent: t('targetAddBtn'),
          onClick: () => {
            formMode = 'new';
            feedbackSlot.replaceChildren();
            renderForm(null);
          },
        })
      )
    );

    if (!targets.length) {
      listSlot.replaceChildren(
        headerRow,
        createEmptyState({ title: t('targetEmptyTitle'), description: t('targetEmptyHint') })
      );
      return;
    }

    const grid = el('div', { className: 'target-manage-grid' });
    for (const tgt of targets) {
      const testState = testResults.get(tgt.id);
      const testBadgeSlot = el('div', { className: 'target-test-slot' });
      if (testState) {
        testBadgeSlot.replaceChildren(alertBox(
          testState.reachable ? ALERT_TONE.SUCCESS : ALERT_TONE.ERROR,
          testState.reachable
            ? t('targetTestReachable', { latency: testState.latencyMs })
            : t('targetTestUnreachable', { code: testState.statusCode, summary: testState.summary })
        ));
      }

      const confirmRow = el('div', { className: 'alert error target-detach-confirm', hidden: true });
      const detachBtn = el('button', {
        type: 'button',
        className: 'btn danger small',
        'data-target-action': 'detach',
        'data-target-id': tgt.id,
        textContent: t('targetDetachBtn'),
        onClick: () => {
          confirmRow.hidden = false;
          cancelDetachBtn.focus?.();
        },
      });
      const confirmDetachBtn = el('button', {
        type: 'button',
        className: 'btn danger small',
        'data-target-action': 'confirm-detach',
        'data-target-id': tgt.id,
        textContent: t('targetDetachConfirmBtn'),
        onClick: () => {
          async function performDetach() {
            try {
              await apiRequest(`/api/targets/manage/${encodeURIComponent(tgt.id)}?expectedVersion=${encodeURIComponent(inventory.version)}`, {
                method: 'DELETE',
              });
              if (isStale()) return;
              testResults.delete(tgt.id);
              const msg = t('targetDetachedMsg', { id: tgt.id });
              feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
              showToast(msg, ALERT_TONE.SUCCESS);
              if (formMode === tgt.id) {
                formMode = null;
                renderForm(null);
              }
              await loadInventory();
              await onTargetsChanged();
            } catch (err) {
              if (isStale()) return;
              if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
                await showStepUpPrompt(performDetach, [confirmDetachBtn]);
              } else {
                if (inventory === null) {
        listSlot.replaceChildren();
      }
      showErrorFeedback(feedbackSlot, err.message);
              }
            }
          }
          void runLocked(confirmDetachBtn, performDetach);
        },
      });
      const cancelDetachBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        textContent: t('cancelAction'),
        onClick: () => {
          confirmRow.hidden = true;
        },
      });
      confirmRow.replaceChildren(
        el('p', { textContent: t('targetDetachConfirmPrompt', { id: tgt.id }) }),
        el('div', { className: 'actions inline-controls' }, confirmDetachBtn, cancelDetachBtn)
      );

      const testBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        'data-target-action': 'test',
        'data-target-id': tgt.id,
        textContent: t('targetTestBtn'),
        onClick: () => {
          async function performTest() {
            try {
              const res = await apiRequest(`/api/targets/manage/${encodeURIComponent(tgt.id)}/test`, { method: 'POST' });
              if (isStale()) return;
              testResults.set(tgt.id, res);
              renderCards();
            } catch (err) {
              if (isStale()) return;
              if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
                await showStepUpPrompt(performTest, [testBtn]);
              } else {
                if (inventory === null) {
        listSlot.replaceChildren();
      }
      showErrorFeedback(feedbackSlot, err.message);
              }
            }
          }
          void runLocked(testBtn, performTest);
        },
      });

      const toggleBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        'data-target-action': 'toggle',
        'data-target-id': tgt.id,
        textContent: tgt.enabled ? t('targetDisableBtn') : t('targetEnableBtn'),
        onClick: () => {
          async function performToggle() {
            try {
              await apiRequest(`/api/targets/manage/${encodeURIComponent(tgt.id)}`, {
                method: 'PUT',
                body: buildTogglePayload(tgt, inventory.version),
              });
              if (isStale()) return;
              const msg = t('targetUpdatedMsg', { id: tgt.id });
              feedbackSlot.replaceChildren(alertBox(ALERT_TONE.SUCCESS, msg));
              showToast(msg, ALERT_TONE.SUCCESS);
              await loadInventory();
              await onTargetsChanged();
            } catch (err) {
              if (isStale()) return;
              if (err.code === API_ERROR_CODE.OWNER_REAUTH_REQUIRED) {
                await showStepUpPrompt(performToggle, [toggleBtn]);
              } else {
                if (inventory === null) {
        listSlot.replaceChildren();
      }
      showErrorFeedback(feedbackSlot, err.message);
              }
            }
          }
          void runLocked(toggleBtn, performToggle);
        },
      });

      const editBtn = el('button', {
        type: 'button',
        className: 'btn secondary small',
        'data-target-action': 'edit',
        'data-target-id': tgt.id,
        textContent: t('targetEditBtn'),
        onClick: () => {
          formMode = tgt.id;
          feedbackSlot.replaceChildren();
          renderForm(tgt);
        },
      });

      const secretBadges = [];
      if (tgt.hasStoredKey) secretBadges.push(el('span', { className: 'pill', textContent: t('targetStoredKeyBadge') }));
      if (tgt.hasStoredPassword) secretBadges.push(el('span', { className: 'pill', textContent: t('targetStoredPwBadge') }));
      if (tgt.hasStoredPassphrase) secretBadges.push(el('span', { className: 'pill', textContent: t('targetStoredPhraseBadge') }));

      grid.append(el('article', { className: 'target-manage-card', 'data-target-card': tgt.id },
        el('div', { className: 'row' },
          el('div', { className: 'actions inline-controls' },
            el('strong', { textContent: tgt.displayName || tgt.id }),
            el('code', { textContent: tgt.id })
          ),
          el('div', { className: 'actions inline-controls' },
            makeStatusPill(
              tgt.enabled ? UI_STATUS_STATE.ACTIVE : OPERATION_STATE.CANCELLED,
              tgt.enabled ? t('targetEnabledBadge') : t('targetDisabledBadge')
            ),
            el('span', { className: 'pill', textContent: tgt.origin === 'bootstrap' ? t('targetOriginBootstrap') : t('targetOriginManaged') }),
            el('span', { className: 'pill', textContent: tgt.os })
          )
        ),
        el('p', {
          className: 'muted small-meta',
          textContent: `${tgt.user}@${tgt.host}:${tgt.port} · ${tgt.auth}${tgt.via ? ` · via ${tgt.via}` : ''}`,
        }),
        el('p', {
          className: 'muted small-meta',
          textContent: `${t('targetProfilesSummary', { read: tgt.readProfile, write: tgt.writeProfile })} · ${t('targetRevisionLabel', { rev: tgt.credentialRevision })}`,
        }),
        secretBadges.length ? el('div', { className: 'actions inline-controls' }, ...secretBadges) : null,
        testBadgeSlot,
        confirmRow,
        el('div', { className: 'actions inline-controls' }, testBtn, toggleBtn, editBtn, detachBtn)
      ));
    }

    listSlot.replaceChildren(headerRow, grid);
  }

  async function loadInventory() {
    const seq = ++loadSeq;
    loadAbort?.controller.abort();
    const linked = createLinkedAbortController(signal);
    loadAbort = linked;
    try {
      const nextInventory = await apiRequest('/api/targets/manage', { signal: linked.signal });
      if (isStale() || seq !== loadSeq) return;
      inventory = nextInventory;
      renderCards();
      if (formMode && formMode !== 'new') {
        const currentTarget = (inventory?.targets ?? []).find(x => x.id === formMode);
        if (!currentTarget) {
          formMode = null;
          renderForm(null);
        } else if (!formSlot.querySelector?.('#target-manage-form') && !formSlot.children?.length) {
          renderForm(currentTarget);
        }
      }
    } catch (err) {
      if (isAbortError(err) || isStale() || seq !== loadSeq) return;
      if ((err.status === 403 || err.status === 404) && typeof loadFallbackTargets === 'function') {
        container.replaceChildren(loadFallbackTargets());
        return;
      }
      if (inventory === null) {
        listSlot.replaceChildren();
      }
      showErrorFeedback(feedbackSlot, err.message);
    } finally {
      linked.dispose();
    }
  }

  container.replaceChildren(feedbackSlot, formSlot, listSlot);
  await loadInventory();
}
