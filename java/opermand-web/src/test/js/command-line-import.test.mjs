import assert from 'node:assert/strict';
import test from 'node:test';
import {
  COMMAND_MAX_BYTES,
  commandLineNames,
  createCommandLineImport,
  parseCommandImport,
  windowsCommandLineNames,
  windowsPolicyName,
} from '../../main/resources/static/assets/command-line-import.js';

test('POSIX command extraction handles pipelines, sudo, and nested sh -c', () => {
  const res = parseCommandImport("sudo -u root systemctl status nginx | grep active && sh -c 'uptime'", 'linux');
  assert.equal(res.complete, true);
  assert.equal(res.usesSudo, true);
  assert.deepEqual(res.names.sort(), ['grep', 'sh', 'sudo', 'systemctl', 'uptime'].sort());
});

test('POSIX rejects multiline, dynamic parameter expansion, >80 char names, and >32KiB commands', () => {
  assert.equal(parseCommandImport('echo a\necho b', 'linux').complete, false);
  assert.equal(parseCommandImport('${CMD} --help', 'linux').complete, false);
  assert.equal(parseCommandImport(`${'a'.repeat(81)} arg`, 'linux').reason, 'name_length');
  assert.equal(parseCommandImport('echo ' + 'x'.repeat(COMMAND_MAX_BYTES), 'linux').reason, 'length');
});

test('PowerShell 5.1 parser extracts module cmdlets, exe, and absolute scripts while rejecting curved quotes and bare aliases', () => {
  const ok = parseCommandImport("Microsoft.PowerShell.Management\\Get-ChildItem | & 'C:/Tools/check.ps1'", 'windows');
  assert.equal(ok.complete, true);
  assert.deepEqual(ok.names, ['microsoft.powershell.management\\get-childitem', 'c:\\tools\\check.ps1']);

  assert.equal(windowsCommandLineNames('dir').complete, false);
  assert.equal(windowsCommandLineNames('\u201cwhoami.exe\u201d').complete, false);
  assert.equal(windowsPolicyName('C:\\safe\\app.exe'), 'c:\\safe\\app.exe');
  assert.equal(windowsPolicyName('C:\\bad\\..\\app.exe'), null);
});

test('POSIX sh -c short-flag parser resists ReDoS on 32KiB adversarial input and handles flag variants', () => {
  parseCommandImport("sh -ec 'true'", 'linux');
  const start = performance.now();
  const adversarial = 'sh -' + 'a'.repeat(32760) + '!';
  const res = parseCommandImport(adversarial, 'linux');
  const elapsedMs = performance.now() - start;
  assert.equal(res.complete, false);
  assert.ok(elapsedMs < 250, `Expected linear runtime, took ${elapsedMs}ms`);

  const ec = parseCommandImport("sh -ec 'uptime'", 'linux');
  assert.equal(ec.complete, true);
  assert.deepEqual(ec.names.sort(), ['sh', 'uptime'].sort());

  const plusThenMinus = parseCommandImport("sh +e -c 'uptime'", 'linux');
  assert.equal(plusThenMinus.complete, true);
  assert.deepEqual(plusThenMinus.names.sort(), ['sh', 'uptime'].sort());

  assert.equal(parseCommandImport("sh +c 'uptime'", 'linux').complete, false);
  assert.equal(parseCommandImport("sh -ecc 'uptime'", 'linux').complete, false);
});

test('POSIX parser handles sudo flags, shell wrappers, quotes, substitutions, redirections, comments, and error boundaries', () => {
  assert.equal(parseCommandImport('   ', 'linux').reason, 'empty');

  const sudoFlags = parseCommandImport('sudo -n --user=www-data -- systemctl restart nginx # comment', 'linux');
  assert.equal(sudoFlags.complete, true);
  assert.equal(sudoFlags.usesSudo, true);
  assert.deepEqual(sudoFlags.names.sort(), ['sudo', 'systemctl'].sort());

  const sudoList = parseCommandImport('sudo -l', 'linux');
  assert.equal(sudoList.complete, true);
  assert.deepEqual(sudoList.names, ['sudo']);

  const absSudo = commandLineNames('/usr/bin/sudo id');
  assert.equal(absSudo.complete, false);
  assert.equal(absSudo.usesSudo, true);

  assert.equal(parseCommandImport('sudo', 'linux').complete, false);
  assert.equal(parseCommandImport('sudo -u', 'linux').complete, false);
  assert.equal(parseCommandImport('sudo -Z id', 'linux').complete, false);
  assert.equal(parseCommandImport('sudo $FLAG id', 'linux').complete, false);

  const shellNoC = parseCommandImport('bash --norc -- /tmp/script.sh', 'linux');
  assert.equal(shellNoC.complete, true);
  assert.deepEqual(shellNoC.names, ['bash']);
  assert.equal(parseCommandImport('sh --unknown -c true', 'linux').complete, false);
  assert.equal(parseCommandImport('sh -c', 'linux').complete, false);
  assert.equal(parseCommandImport('sh -c $CODE', 'linux').complete, false);
  assert.equal(parseCommandImport("sh -c 'if true'", 'linux').complete, false);

  // Quotes, backslash escapes, $VAR, $(subshell), backticks, glob, fd redirects, trailing ;
  const complex = parseCommandImport('echo "hi \\"there\\" \\a $USER" $(hostname) `whoami` *.log 2>/dev/null >> out.log;', 'linux');
  assert.equal(complex.complete, true);
  assert.deepEqual(complex.names.sort(), ['echo', 'hostname', 'whoami'].sort());

  // Error boundaries
  assert.equal(parseCommandImport('echo "unclosed', 'linux').complete, false);
  assert.equal(parseCommandImport('echo trailing\\', 'linux').complete, false);
  assert.equal(parseCommandImport('echo $((1+1))', 'linux').complete, false);
  assert.equal(parseCommandImport('echo $!', 'linux').complete, true);
  assert.equal(parseCommandImport('echo $-', 'linux').complete, true);
  assert.equal(parseCommandImport('echo $', 'linux').complete, false);
  assert.equal(parseCommandImport('echo `unclosed', 'linux').complete, false);
  assert.equal(parseCommandImport('echo `echo \\a`', 'linux').complete, false);
  assert.equal(parseCommandImport('echo `if`', 'linux').complete, false);
  assert.equal(parseCommandImport('echo )', 'linux').complete, false);
  assert.equal(parseCommandImport('(echo hi)', 'linux').complete, false);
  assert.equal(parseCommandImport('echo $( )', 'linux').complete, false);
  assert.equal(parseCommandImport('echo $(id', 'linux').complete, false);
  assert.equal(parseCommandImport('| grep x', 'linux').complete, false);
  assert.equal(parseCommandImport('echo a |', 'linux').complete, false);
  assert.equal(parseCommandImport('cat << EOF', 'linux').complete, false);
  assert.equal(parseCommandImport('echo a >&2', 'linux').complete, false);
  assert.equal(commandLineNames('echo hi', 17).complete, false);
});

test('PowerShell parser and windowsPolicyName cover doubled quotes, trailing separators, and invalid forms', () => {
  const escaped = parseCommandImport("& 'C:\\O''Brien\\tool.ps1' \"plain arg\"; whoami.exe;", 'windows');
  assert.equal(escaped.complete, true);
  assert.deepEqual(escaped.names, ["c:\\o'brien\\tool.ps1", 'whoami.exe']);

  assert.equal(windowsCommandLineNames('whoami.exe |').complete, false);
  assert.equal(windowsCommandLineNames('whoami.exe;; whoami.exe').complete, false);
  assert.equal(windowsCommandLineNames('"whoami.exe"').complete, false);
  assert.equal(windowsCommandLineNames('whoami.exe "bad $var"').complete, false);
  assert.equal(windowsCommandLineNames('whoami.exe "unclosed').complete, false);
  assert.equal(windowsCommandLineNames("whoami.exe 'a'b").complete, false);
  assert.equal(windowsCommandLineNames('whoami.exe --% arg').complete, false);
  assert.equal(windowsCommandLineNames('whoami.exe a$b').complete, false);
  assert.equal(windowsCommandLineNames('').complete, false);

  assert.equal(windowsPolicyName(123), null);
  assert.equal(windowsPolicyName(' whoami.exe '), null);
  assert.equal(windowsPolicyName('C:\\a:b\\app.exe'), null);
  assert.equal(windowsPolicyName('C:\\dir.\\app.exe'), null);
  assert.equal(windowsPolicyName('C:\\safe\\app.txt'), null);
  assert.equal(windowsPolicyName('C:\\safe\\a*b.exe'), null);
});

test('createCommandLineImport UI extracts, filters blocked/allowed entries, guards stale/max states, and appends commands', () => {
  class MiniEl {
    constructor(tag) {
      this.tagName = tag.toUpperCase();
      this.children = [];
      this.attributes = new Map();
      this.textContent = '';
      this.className = '';
      this.value = '';
      this.checked = false;
      this.disabled = false;
      this.hidden = false;
      this.open = false;
      this.focused = 0;
    }
    setAttribute(k, v) { this.attributes.set(k, String(v)); }
    getAttribute(k) { return this.attributes.get(k) ?? null; }
    removeAttribute(k) { this.attributes.delete(k); }
    append(...nodes) { this.children.push(...nodes); }
    replaceChildren(...nodes) { this.children = [...nodes]; }
    focus() { this.focused += 1; }
    queryAll(pred) {
      const out = [];
      const walk = n => {
        if (!(n instanceof MiniEl)) return;
        if (pred(n)) out.push(n);
        for (const ch of n.children) walk(ch);
      };
      walk(this);
      return out;
    }
  }

  const fakeDoc = { createElement: tag => new MiniEl(tag) };
  globalThis.localStorage = { getItem: () => 'en', setItem: () => {}, removeItem: () => {} };

  const commandsInput = new MiniEl('textarea');
  const deniedInput = new MiniEl('textarea');
  let changeCount = 0;
  const errors = [];
  let platform = 'linux';

  const importer = createCommandLineImport({
    document: fakeDoc,
    commandsInput,
    deniedInput,
    onChange: () => { changeCount += 1; },
    onError: msg => errors.push(msg),
    getPlatform: () => platform,
  });

  const buttons = importer.panel.queryAll(n => n.tagName === 'BUTTON');
  const [extractBtn, clearBtn, selectAllBtn, selectNoneBtn, addBtn] = buttons;
  const statusEl = importer.panel.queryAll(n => n.getAttribute('role') === 'status')[0];

  // Refresh before extraction is a no-op
  importer.refresh();

  // Error branches: empty, length, name_length
  importer.open('echo ' + 'x'.repeat(COMMAND_MAX_BYTES));
  assert.equal(importer.source.getAttribute('aria-invalid'), 'true');
  assert.ok(statusEl.textContent.length > 0);

  importer.open(`${'a'.repeat(81)} arg`);
  assert.equal(importer.source.getAttribute('aria-invalid'), 'true');

  importer.open('if true');
  assert.equal(importer.source.getAttribute('aria-invalid'), 'true');

  // Open without argument resets and focuses
  importer.open();
  assert.equal(importer.panel.open, true);
  assert.equal(importer.source.value, '');

  // Valid extraction with blocked & already-allowed detection
  commandsInput.value = 'grep';
  deniedInput.value = 'sudo';
  importer.open('sudo systemctl status nginx | grep active');
  const checkboxes = importer.panel.queryAll(n => n.tagName === 'INPUT');
  assert.equal(checkboxes.length, 3);
  const byName = Object.fromEntries(checkboxes.map(cb => [cb.getAttribute('aria-label'), cb]));
  assert.equal(byName.sudo.disabled, true);
  assert.equal(byName.grep.disabled, true);
  assert.equal(byName.systemctl.disabled, false);

  // Select All / Select None
  selectAllBtn.onclick();
  assert.equal(byName.systemctl.checked, true);
  assert.equal(byName.sudo.checked, false);
  assert.equal(addBtn.disabled, false);

  selectNoneBtn.onclick();
  assert.equal(byName.systemctl.checked, false);
  assert.equal(addBtn.disabled, true);

  // Stale guard when source mutated without re-extracting
  byName.systemctl.checked = true;
  byName.systemctl.onchange();
  importer.source.value = 'uptime';
  addBtn.onclick();
  assert.equal(changeCount, 0);

  // Re-extract, block item externally before clicking Add -> blocked guard refreshes
  importer.source.value = 'uptime && free';
  extractBtn.onclick();
  const cbs2 = importer.panel.queryAll(n => n.tagName === 'INPUT');
  cbs2[0].checked = true;
  cbs2[0].onchange();
  deniedInput.value = 'sudo\nuptime';
  addBtn.onclick();
  assert.equal(changeCount, 0);
  assert.equal(cbs2[0].disabled, true);

  // Already-allowed external race -> fresh.length === 0 refreshes
  cbs2[1].checked = true;
  cbs2[1].onchange();
  commandsInput.value = 'grep\nfree';
  addBtn.onclick();
  assert.equal(changeCount, 0);
  assert.equal(cbs2[1].disabled, true);

  // Max 128 items guard triggers onError
  commandsInput.value = Array.from({ length: 128 }, (_, i) => `cmd${i}`).join('\n');
  importer.open('date');
  selectAllBtn.onclick();
  addBtn.onclick();
  assert.equal(errors.length, 1);
  assert.equal(changeCount, 0);

  // Successful append (both with non-empty no-newline and Windows platform normalization)
  commandsInput.value = 'grep';
  deniedInput.value = '';
  importer.open('date && id');
  selectAllBtn.onclick();
  addBtn.onclick();
  assert.equal(changeCount, 1);
  assert.equal(commandsInput.value, 'grep\ndate\nid');

  platform = 'windows';
  commandsInput.value = 'C:/Tools/Check.ps1\n';
  importer.open("& 'C:\\Tools\\check.ps1'; whoami.exe");
  const winCbs = importer.panel.queryAll(n => n.tagName === 'INPUT');
  assert.equal(winCbs[0].disabled, true);
  assert.equal(winCbs[1].disabled, false);
  selectAllBtn.onclick();
  addBtn.onclick();
  assert.equal(commandsInput.value, 'C:/Tools/Check.ps1\nwhoami.exe');

  // oninput marks stale and Clear resets while keeping panel open
  importer.source.oninput();
  assert.equal(importer.panel.queryAll(n => n.tagName === 'INPUT').length, 0);
  clearBtn.onclick();
  assert.equal(importer.panel.open, true);
  assert.equal(importer.source.value, '');
});

test('windowsPolicyName and windowsCommandLineNames reject hidden, filler, variation selector, tag, and lone surrogate characters', () => {
  const hiddenChars = [
    '\u00ad', '\u034f', '\u115f', '\u1160', '\u180e',
    '\u200c', '\u200d', '\u3164', '\uffa0',
    '\u2800', '\ufe00', '\ufe0f', '\ufffc',
    '\u{e0000}', '\u{e0100}', '\u{e01ef}',
    '\u17b4', '\u17b5', '\u200b', '\u202e', '\ufeff',
    '\ud800',
  ];
  for (const ch of hiddenChars) {
    assert.equal(windowsPolicyName(`who${ch}ami.exe`), null, `expected windowsPolicyName to reject U+${ch.codePointAt(0).toString(16)}`);
    assert.equal(windowsCommandLineNames(`who${ch}ami.exe`).complete, false, `expected windowsCommandLineNames to reject U+${ch.codePointAt(0).toString(16)}`);
    assert.equal(commandLineNames(`echo ok${ch}arg`).complete, false, `expected POSIX commandLineNames to reject hidden U+${ch.codePointAt(0).toString(16)} in args`);
  }
  const tabCmd = commandLineNames('ls\t-la');
  assert.equal(tabCmd.complete, true, 'POSIX commandLineNames must continue accepting horizontal tab separators');
  assert.deepEqual(tabCmd.names, ['ls']);
});
