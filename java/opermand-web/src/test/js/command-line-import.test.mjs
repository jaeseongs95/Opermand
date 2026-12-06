import assert from 'node:assert/strict';
import test from 'node:test';
import {
  COMMAND_MAX_BYTES,
  commandLineNames,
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
