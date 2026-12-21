import { TARGET_OS } from './api.js';
import { formatNumber, t } from './i18n.js';

export const COMMAND_MAX_BYTES = 32 * 1024;
export const COMMAND_IMPORT_DRAFT_KEY = 'opermand.commandImportDraft';

const encoder = new TextEncoder();

export function utf8WithinLimit(text, maxBytes = COMMAND_MAX_BYTES) {
  return typeof text === 'string' && encoder.encode(text).byteLength <= maxBytes;
}

const POSIX_RESERVED = new Set([
  'if', 'then', 'else', 'elif', 'fi', 'for', 'while', 'until', 'do', 'done',
  'case', 'esac', 'function', 'select', 'time', '!', '{', '}',
]);

const SUDO_BOOLEAN_FLAGS = new Set(['-n', '--non-interactive', '-H', '-E', '--preserve-env', '-S', '-k']);
const SUDO_ARG_FLAGS = new Set(['-u', '--user', '-g', '--group', '-h', '--host', '-p', '--prompt', '-C', '-T', '-R', '-D']);
const SUDO_TERM_FLAGS = new Set(['-l', '--list', '-v', '--validate', '-V', '--version', '--help']);
const SHELL_WRAPPERS = new Set(['sh', 'bash', 'dash', 'zsh']);
const SHELL_SHORT_FLAG = /^[+-][abefhiklmnprstuvxBCEHPT]*(?:c[abefhiklmnprstuvxBCEHPT]*)?$/;
const SHELL_VAR_AT = /\$(?:[A-Za-z_][A-Za-z0-9_]*|[0-9@*#?$!-])/y;
const FD_REDIRECT_AT = /[0-9]+(?=[<>])/y;
const CURVED_QUOTE = /[\u2018\u2019\u201c\u201d]/;
const HIDDEN_OR_CONTROL_CHAR = /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\u034f\u115f\u1160\u17b4\u17b5\u180e\u2800\u3164\ufe00-\ufe0f\uffa0\ufff0-\ufffc\u{e0000}-\u{e007f}\u{e0100}-\u{e01ef}]/u;

function hasInvalidOrHiddenChars(text) {
  if (typeof text.isWellFormed === 'function' && !text.isWellFormed()) {
    return true;
  }
  return HIDDEN_OR_CONTROL_CHAR.test(text);
}

function hasInvalidOrHiddenCharsAllowingTab(text) {
  if (typeof text.isWellFormed === 'function' && !text.isWellFormed()) {
    return true;
  }
  return HIDDEN_OR_CONTROL_CHAR.test(text.replace(/\t/g, ''));
}

export function commandLineNames(source, nesting = 0) {
  const names = new Set();
  let i = 0;
  let usesSudo = false;
  let incomplete = false;
  const markIncomplete = () => {
    incomplete = true;
    return null;
  };

  function handleInvocation(words, depth) {
    if (!words.length || nesting + depth > 16) return markIncomplete();
    const head = words[0];
    if (head.text.split('/').at(-1) === 'sudo') {
      usesSudo = true;
    }
    if (head.dynamic || !/^[A-Za-z0-9_][A-Za-z0-9_.+-]*$/.test(head.text) || POSIX_RESERVED.has(head.text)) {
      return markIncomplete();
    }
    names.add(head.text);

    if (head.text === 'sudo') {
      usesSudo = true;
      let n = 1;
      while (words[n]?.text.startsWith('-')) {
        if (words[n].dynamic) return markIncomplete();
        const flag = words[n++].text;
        if (flag === '--') break;
        if (SUDO_BOOLEAN_FLAGS.has(flag) || /^--(?:user|group|host|prompt|preserve-env)=/.test(flag)) continue;
        if (SUDO_ARG_FLAGS.has(flag)) {
          if (!words[n] || words[n].dynamic) return markIncomplete();
          n++;
          continue;
        }
        if (SUDO_TERM_FLAGS.has(flag) && n === words.length) return true;
        return markIncomplete();
      }
      if (n === words.length) return markIncomplete();
      return handleInvocation(words.slice(n), depth + 1);
    }

    if (SHELL_WRAPPERS.has(head.text)) {
      let codeIdx = -1;
      for (let n = 1; n < words.length && /^[+-]/.test(words[n].text); n++) {
        const flag = words[n];
        if (flag.dynamic) return markIncomplete();
        if (flag.text === '--') break;
        if (['--noprofile', '--norc', '--posix', '--restricted'].includes(flag.text)) continue;
        if (!SHELL_SHORT_FLAG.test(flag.text)
          || (flag.text.startsWith('+') && flag.text.includes('c'))) {
          return markIncomplete();
        }
        if (flag.text.includes('c')) {
          codeIdx = n + 1;
          break;
        }
      }
      if (codeIdx < 0) return true;
      if (!words[codeIdx] || words[codeIdx].dynamic || depth >= 16) return markIncomplete();
      const inner = commandLineNames(words[codeIdx].text, nesting + depth + 1);
      for (const name of inner.names) names.add(name);
      usesSudo = usesSudo || inner.usesSudo;
      if (!inner.complete) return markIncomplete();
    }
    return true;
  }

  function readWord(depth) {
    let text = '';
    let dynamic = false;
    let quote = '';
    let started = false;
    while (i < source.length) {
      const c = source[i];
      if (!quote && /[ \t;&|()<>]/.test(c)) break;
      started = true;
      if (c === "'" && quote !== '"') {
        quote = quote === "'" ? '' : "'";
        i++;
        continue;
      }
      if (c === '"' && quote !== "'") {
        quote = quote === '"' ? '' : '"';
        i++;
        continue;
      }
      if (c === '\\' && quote !== "'") {
        i++;
        if (i === source.length) return markIncomplete();
        if (quote === '"' && !['$', '`', '"', '\\'].includes(source[i])) text += '\\';
        text += source[i++];
        continue;
      }
      if (c === '$' && quote !== "'") {
        dynamic = true;
        if (source[i + 1] === '(' && source[i + 2] !== '(') {
          i += 2;
          if (!readLine(depth + 1, true)) return null;
          text += '<substitution>';
          continue;
        }
        if (source[i + 1] === '{' || source[i + 1] === '(') return markIncomplete();
        SHELL_VAR_AT.lastIndex = i;
        const variable = SHELL_VAR_AT.exec(source);
        if (!variable) return markIncomplete();
        text += variable[0];
        i += variable[0].length;
        continue;
      }
      if (c === '`' && quote !== "'") {
        const end = source.indexOf('`', i + 1);
        if (end < 0) return markIncomplete();
        const program = source.slice(i + 1, end);
        if (program.includes('\\')) return markIncomplete();
        const inner = commandLineNames(program, nesting + depth + 1);
        for (const name of inner.names) names.add(name);
        usesSudo = usesSudo || inner.usesSudo;
        if (!inner.complete) return markIncomplete();
        dynamic = true;
        text += '<substitution>';
        i = end + 1;
        continue;
      }
      if (!quote && /[*?\[\]{}~]/.test(c)) dynamic = true;
      text += c;
      i++;
    }
    if (!started || quote) return markIncomplete();
    return { text, dynamic };
  }

  function readLine(depth, nested = false) {
    if (depth > 16) return markIncomplete();
    let words = [];
    let needCommand = true;
    const flush = () => {
      const ok = handleInvocation(words, depth);
      words = [];
      needCommand = false;
      return ok;
    };
    while (i < source.length) {
      if (/[ \t]/.test(source[i])) {
        i++;
        continue;
      }
      if (source[i] === '#') {
        i = source.length;
        break;
      }
      if (source[i] === ')') {
        if (!nested) return markIncomplete();
        if (words.length && !flush()) return null;
        if (needCommand) return markIncomplete();
        i++;
        return true;
      }
      if (source[i] === '(') return markIncomplete();
      FD_REDIRECT_AT.lastIndex = i;
      const descriptor = FD_REDIRECT_AT.exec(source);
      if (descriptor) {
        i += descriptor[0].length;
        continue;
      }
      if (/[;&|]/.test(source[i])) {
        if (!words.length || !flush()) return markIncomplete();
        const operator = source[i++];
        const doubled = source[i] === operator && operator !== ';';
        if (doubled) i++;
        needCommand = doubled || operator === '|';
        continue;
      }
      if (/[<>]/.test(source[i])) {
        const operator = source[i++];
        if (source[i] === operator) {
          if (operator === '<') return markIncomplete();
          i++;
        }
        if (source[i] === '(' || source[i] === '&') return markIncomplete();
        while (/[ \t]/.test(source[i] ?? '') && i < source.length) i++;
        if (!readWord(depth)) return null;
        continue;
      }
      const word = readWord(depth);
      if (!word) return null;
      words.push(word);
      needCommand = true;
    }
    if (nested) return markIncomplete();
    if (words.length && !flush()) return null;
    if (needCommand) return markIncomplete();
    return true;
  }

  if (!utf8WithinLimit(source, COMMAND_MAX_BYTES) || !source.length || nesting > 16 || /[\r\n\0]/.test(source) || hasInvalidOrHiddenCharsAllowingTab(source)) {
    markIncomplete();
  } else {
    readLine(0);
  }
  return { names: [...names], complete: !incomplete && names.size > 0, usesSudo };
}

const WIN_MODULE_COMMAND = /^[a-z0-9_][a-z0-9_.-]*\\[a-z][a-z0-9]*-[a-z][a-z0-9]*$/i;
const WIN_EXECUTABLE = /^[a-z0-9_][a-z0-9_.+-]*\.(?:exe|com|cmd|bat)$/i;
const WIN_ABS_EXECUTABLE = /^[a-z]:[\\/].+\.(?:exe|com|cmd|bat|ps1)$/i;

export function windowsPolicyName(value) {
  if (
    typeof value !== 'string'
    || !utf8WithinLimit(value, 512)
    || value !== value.trim()
    || CURVED_QUOTE.test(value)
    || hasInvalidOrHiddenChars(value)
  ) {
    return null;
  }
  if (WIN_MODULE_COMMAND.test(value) || WIN_EXECUTABLE.test(value)) {
    return value.toLowerCase();
  }
  if (
    !WIN_ABS_EXECUTABLE.test(value)
    || /[<>"|?*`$]/.test(value)
    || value.slice(2).includes(':')
    || value.split(/[\\/]/).slice(1).some(part => !part || part === '.' || part === '..' || /[. ]$/.test(part))
  ) {
    return null;
  }
  return value.replaceAll('/', '\\').toLowerCase();
}

export function windowsCommandLineNames(source) {
  const names = new Set();
  let i = 0;
  let incomplete = false;
  const markIncomplete = () => {
    incomplete = true;
    return null;
  };
  const skipWs = () => {
    while (source[i] === ' ' || source[i] === '\t') i++;
  };
  function readWord() {
    const quote = source[i] === "'" || source[i] === '"' ? source[i++] : null;
    let text = '';
    if (quote) {
      let closed = false;
      while (i < source.length) {
        const ch = source[i++];
        if (ch === quote) {
          if (quote === "'" && source[i] === "'") {
            text += "'";
            i++;
            continue;
          }
          closed = true;
          break;
        }
        if (quote === '"' && /[$`]/.test(ch)) return markIncomplete();
        text += ch;
      }
      if (!closed || (i < source.length && !/[ \t;|]/.test(source[i]))) return markIncomplete();
    } else {
      while (i < source.length && !/[ \t;|]/.test(source[i])) {
        const ch = source[i++];
        if (/['"`$@(){}\[\],&<>#~]/.test(ch)) return markIncomplete();
        text += ch;
      }
      if (!text || text === '--%') return markIncomplete();
    }
    return { text, quoted: Boolean(quote) };
  }

  if (!utf8WithinLimit(source, COMMAND_MAX_BYTES) || !source.trim() || CURVED_QUOTE.test(source) || hasInvalidOrHiddenChars(source)) {
    return { names: [...names], complete: false, usesSudo: false };
  }
  while (i < source.length) {
    skipWs();
    let callOperator = false;
    if (source[i] === '&') {
      callOperator = true;
      i++;
      skipWs();
    }
    const head = readWord();
    if (!head) break;
    const name = windowsPolicyName(head.text);
    if (!name || (head.quoted && !callOperator)) {
      markIncomplete();
      break;
    }
    names.add(name);
    skipWs();
    while (i < source.length && source[i] !== ';' && source[i] !== '|') {
      if (!readWord()) break;
      skipWs();
    }
    if (incomplete) break;
    if (i === source.length) break;
    const sep = source[i++];
    skipWs();
    if (i === source.length) {
      if (sep === '|') markIncomplete();
      break;
    }
    if (source[i] === ';' || source[i] === '|') {
      markIncomplete();
      break;
    }
  }
  return { names: [...names], complete: !incomplete && names.size > 0, usesSudo: false };
}

export const IMPORT_ERROR_CODE = Object.freeze({
  EMPTY: 'empty',
  LENGTH: 'length',
  UNSUPPORTED: 'unsupported',
  NAME_LENGTH: 'name_length',
});

export function parseCommandImport(source, platform = TARGET_OS.LINUX) {
  const fail = reason => ({ complete: false, names: [], usesSudo: false, reason });
  if (typeof source !== 'string' || !source.trim()) return fail(IMPORT_ERROR_CODE.EMPTY);
  if (!utf8WithinLimit(source, COMMAND_MAX_BYTES)) return fail(IMPORT_ERROR_CODE.LENGTH);
  const result = platform === TARGET_OS.WINDOWS ? windowsCommandLineNames(source) : commandLineNames(source);
  if (!result.complete) return fail(IMPORT_ERROR_CODE.UNSUPPORTED);
  if (platform !== TARGET_OS.WINDOWS && result.names.some(name => name.length > 80)) return fail(IMPORT_ERROR_CODE.NAME_LENGTH);
  return { complete: true, names: result.names, usesSudo: result.usesSudo };
}

function splitNonEmptyLines(value) {
  return String(value ?? '').split(/\r?\n/).map(line => line.trim()).filter(Boolean);
}

/** Browser-local command-line importer bound to a target rule's allow/deny textareas. */
export function createCommandLineImport({ document = globalThis.document, commandsInput, deniedInput, onChange, onError, getPlatform = () => TARGET_OS.LINUX }) {
  const mk = (tag, text = '', cls = '') => {
    const node = document.createElement(tag);
    node.textContent = text;
    if (cls) node.className = cls;
    return node;
  };
  const keyOf = name => (getPlatform() === TARGET_OS.WINDOWS ? (windowsPolicyName(name) ?? name.toLowerCase()) : name);
  const includesName = (list, name) => list.some(item => keyOf(item) === keyOf(name));

  const panel = mk('details', '', 'policy-details command-import');
  panel.append(mk('summary', t('cmdImportTitle')));

  const source = mk('textarea', '', '');
  source.rows = 3;
  source.spellcheck = false;
  source.autocomplete = 'off';
  const label = mk('label', '', 'field');
  label.append(mk('span', t('cmdImportInputLabel')), source);
  panel.append(label, mk('p', t('cmdImportHint'), 'muted'));

  const actions = mk('div', '', 'actions');
  panel.append(actions);

  const status = mk('p', '', 'muted');
  status.setAttribute('role', 'status');
  panel.append(status);

  const candidates = mk('div', '', 'command-import-candidates');
  candidates.tabIndex = 0;
  candidates.setAttribute('role', 'region');
  candidates.setAttribute('aria-label', t('cmdImportCandidatesRegion'));
  candidates.hidden = true;
  panel.append(candidates);

  const selection = mk('div', '', 'actions');
  panel.append(selection);

  const warning = mk('p', t('cmdImportWarning'), 'alert info');
  panel.append(warning, mk('p', t('cmdImportPrivacyNote'), 'muted'));

  let choices = [];
  let analyzedSource;
  let allowedBefore;
  let deniedBefore;

  const selectedNames = () => choices.filter(c => c.input.checked && !c.input.disabled).map(c => c.name);
  const updateSelection = () => {
    addBtn.disabled = selectedNames().length === 0;
    allBtn.disabled = !choices.some(c => !c.input.disabled);
    noneBtn.disabled = choices.length === 0;
    status.textContent = t('cmdImportSelectionStatus', {
      selected: formatNumber(selectedNames().length),
      total: formatNumber(choices.length),
    });
  };

  function clearResults(msg = '') {
    analyzedSource = undefined;
    choices = [];
    candidates.replaceChildren();
    candidates.hidden = true;
    addBtn.disabled = true;
    allBtn.disabled = true;
    noneBtn.disabled = true;
    status.textContent = msg;
  }

  function reset() {
    source.value = '';
    source.removeAttribute('aria-invalid');
    clearResults();
    panel.open = false;
  }

  function refresh() {
    if (analyzedSource === undefined || (commandsInput.value === allowedBefore && deniedInput.value === deniedBefore)) {
      return;
    }
    allowedBefore = commandsInput.value;
    deniedBefore = deniedInput.value;
    const allowed = splitNonEmptyLines(commandsInput.value);
    const blocked = splitNonEmptyLines(deniedInput.value);
    for (const choice of choices) {
      const blockedHit = includesName(blocked, choice.name);
      const allowedHit = includesName(allowed, choice.name);
      choice.input.disabled = blockedHit || allowedHit;
      if (choice.input.disabled) {
        choice.input.checked = false;
      }
      choice.stateEl.textContent = blockedHit
        ? t('cmdImportBlockedReason')
        : allowedHit
          ? t('cmdImportAlreadyAllowedReason')
          : '';
    }
    updateSelection();
  }

  function extract() {
    clearResults();
    const parsed = parseCommandImport(source.value, getPlatform());
    if (!parsed.complete) {
      status.textContent = parsed.reason === IMPORT_ERROR_CODE.LENGTH
        ? t('cmdImportErrLength')
        : parsed.reason === IMPORT_ERROR_CODE.NAME_LENGTH
          ? t('cmdImportErrNameLen')
          : t('cmdImportErrUnsupported');
      source.setAttribute('aria-invalid', 'true');
      return;
    }
    source.removeAttribute('aria-invalid');
    analyzedSource = source.value;
    allowedBefore = undefined;
    deniedBefore = undefined;
    for (const name of parsed.names) {
      const row = mk('label', '', 'command-import-choice');
      const input = mk('input');
      input.type = 'checkbox';
      input.setAttribute('aria-label', name);
      input.checked = false;
      const meta = mk('span', '', 'choice-meta');
      const code = mk('code', name);
      const stateEl = mk('small', '', 'muted');
      meta.append(code, stateEl);
      row.append(input, meta);
      candidates.append(row);
      input.onchange = updateSelection;
      choices.push({ name, input, stateEl });
    }
    candidates.hidden = false;
    refresh();
  }

  function stageSelected() {
    if (source.value !== analyzedSource) {
      clearResults(t('cmdImportStale'));
      return;
    }
    const picked = selectedNames();
    const existing = splitNonEmptyLines(commandsInput.value);
    const blocked = splitNonEmptyLines(deniedInput.value);
    if (picked.some(name => includesName(blocked, name))) {
      refresh();
      return;
    }
    const fresh = picked.filter(name => !includesName(existing, name));
    if (!fresh.length) {
      refresh();
      return;
    }
    if (existing.length + fresh.length > 128) {
      const msg = t('cmdImportMaxItems');
      status.textContent = msg;
      onError?.(msg);
      return;
    }
    commandsInput.value += (commandsInput.value && !commandsInput.value.endsWith('\n') ? '\n' : '') + fresh.join('\n');
    onChange?.();
    refresh();
    status.textContent = t('cmdImportAdded', { count: formatNumber(fresh.length) });
  }

  const mkBtn = (labelKey, onClick) => {
    const b = mk('button', t(labelKey), 'btn secondary small');
    b.type = 'button';
    b.onclick = onClick;
    return b;
  };

  actions.append(
    mkBtn('cmdImportExtract', extract),
    mkBtn('cmdImportClear', () => { reset(); panel.open = true; source.focus(); })
  );

  const allBtn = mkBtn('cmdImportSelectAll', () => {
    choices.forEach(c => { if (!c.input.disabled) c.input.checked = true; });
    updateSelection();
  });
  const noneBtn = mkBtn('cmdImportSelectNone', () => {
    choices.forEach(c => { c.input.checked = false; });
    updateSelection();
  });
  const addBtn = mkBtn('cmdImportAddSelected', stageSelected);
  addBtn.disabled = true;
  allBtn.disabled = true;
  noneBtn.disabled = true;
  selection.append(allBtn, noneBtn, addBtn);

  source.oninput = () => {
    source.removeAttribute('aria-invalid');
    clearResults(t('cmdImportStale'));
  };

  return {
    panel,
    source,
    refresh,
    reset,
    open(value) {
      reset();
      panel.open = true;
      if (value !== undefined) {
        source.value = value;
        extract();
      }
      source.focus();
    },
  };
}
