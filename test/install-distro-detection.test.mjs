import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';

const root = new URL('../', import.meta.url);
const read = rel => readFileSync(new URL(rel, root), 'utf8').replaceAll('\r\n', '\n');
const installSh = read('scripts/install.sh');
const prepareDockerSh = read('scripts/prepare-docker.sh');
const portalPy = read('scripts/portal.py');
const ensureNodeSh = read('scripts/ensure-node-runtime.sh');
const bridgeService = read('config/ssh-approval-bridge.service');
const envService = read('config/ssh-approval-env@.service');

const readOsFn = installSh.match(/^read_os_release\(\) \{[\s\S]*?^\}/m)?.[0];
const parseEnvFn = installSh.match(/^parse_safe_env_var\(\) \{[\s\S]*?^\}/m)?.[0];
const detectFn = installSh.match(/^detect_distro\(\) \{[\s\S]*?^\}/m)?.[0];
const linux = { skip: process.platform !== 'linux' };

test('D-0078: install scripts never source /etc/os-release or grant NOPASSWD ALL sudo', () => {
  assert.ok(readOsFn && parseEnvFn && detectFn, 'install.sh defines read_os_release, parse_safe_env_var, detect_distro');
  for (const [name, content] of [['install.sh', installSh], ['prepare-docker.sh', prepareDockerSh], ['portal.py', portalPy]]) {
    assert.equal(content.includes('--grant-sudo-all'), false, `${name} must not expose --grant-sudo-all`);
    assert.equal(content.includes('NOPASSWD: ALL'), false, `${name} must not write NOPASSWD: ALL`);
    assert.equal(/\.\s+\/etc\/os-release|source\s+\/etc\/os-release/.test(content), false, `${name} must not source /etc/os-release`);
  }
});

test('D-0079: systemd units and Node runtime script enforce strict sandboxing and SHA-256 checksum checks', () => {
  for (const directive of [
    'NoNewPrivileges=yes',
    'ProtectSystem=strict',
    'ProtectHome=yes',
    'PrivateTmp=yes',
    'PrivateDevices=yes',
    'CapabilityBoundingSet=',
    'RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX',
  ]) {
    assert.equal(bridgeService.includes(directive), true, `ssh-approval-bridge.service missing ${directive}`);
  }
  for (const directive of ['NoNewPrivileges=yes', 'ProtectSystem=strict', 'ProtectHome=yes', 'PrivateTmp=yes', 'PrivateDevices=yes']) {
    assert.equal(envService.includes(directive), true, `ssh-approval-env@.service missing ${directive}`);
  }
  assert.equal(ensureNodeSh.includes('sha256sum -c --strict -'), true, 'ensure-node-runtime.sh must verify SHA-256 strictly');
});

test('S4-IN-01: detect_distro maps Ubuntu/Debian to apt and Rocky/RHEL/Fedora to dnf while rejecting unsupported distros', linux, t => {
  const temp = mkdtempSync(join(tmpdir(), 'distro-detect-'));
  t.after(() => rmSync(temp, { recursive: true, force: true }));

  const runDistro = osReleaseText => {
    const osFile = join(temp, 'os-release');
    writeFileSync(osFile, osReleaseText);
    const script = [
      'set -euo pipefail',
      readOsFn,
      detectFn,
      'read_os_release "$1"',
      'detect_distro',
      'printf "%s:%s:%s" "$ID" "$VERSION_ID" "$PKG_MANAGER"',
    ].join('\n');
    return spawnSync('bash', ['-c', script, 'fixture', osFile], { encoding: 'utf8', timeout: 10_000, windowsHide: true });
  };

  for (const [id, ver, pkg] of [
    ['ubuntu', '22.04', 'apt'],
    ['ubuntu', '24.04', 'apt'],
    ['debian', '12', 'apt'],
    ['debian', '13', 'apt'],
    ['rocky', '9.4', 'dnf'],
    ['rhel', '8.10', 'dnf'],
    ['almalinux', '9.3', 'dnf'],
    ['fedora', '41', 'dnf'],
  ]) {
    const res = runDistro(`ID=${id}\nVERSION_ID="${ver}"\n`);
    assert.equal(res.status, 0, `${id} ${ver}: ${res.stderr}`);
    assert.equal(res.stdout, `${id}:${ver}:${pkg}`);
  }

  for (const [id, ver] of [
    ['alpine', '3.20'],
    ['arch', 'rolling'],
    ['opensuse-leap', '15.6'],
    ['rhel', '7.9'],
    ['ubuntu', '20.04'],
  ]) {
    const res = runDistro(`ID=${id}\nVERSION_ID="${ver}"\n`);
    assert.notEqual(res.status, 0, `${id} ${ver} must be rejected`);
  }

  const pwnMarker = join(temp, 'pwned');
  const injection = runDistro(`ID=$(touch ${pwnMarker})\nVERSION_ID="24.04"\n`);
  assert.notEqual(injection.status, 0);
  assert.equal(existsSync(pwnMarker), false, 'os-release parser must never execute shell command substitutions');
});

test('D-0078: parse_safe_env_var reads BRIDGE_* line-by-line without executing arbitrary shell code', linux, t => {
  const temp = mkdtempSync(join(tmpdir(), 'safe-env-'));
  t.after(() => rmSync(temp, { recursive: true, force: true }));
  const envPath = join(temp, 'bridge.env');
  const pwnMarker = join(temp, 'env-pwned');
  writeFileSync(envPath, [
    '# comment',
    'BRIDGE_ADMIN_ORIGIN="https://approve.example.test"',
    `EVIL=$(touch ${pwnMarker})`,
    "BRIDGE_MCP_PORT='39124'",
  ].join('\n'));

  const script = [
    'set -euo pipefail',
    parseEnvFn,
    'val=$(parse_safe_env_var "$1" "BRIDGE_ADMIN_ORIGIN")',
    'port=$(parse_safe_env_var "$1" "BRIDGE_MCP_PORT")',
    'printf "%s|%s" "$val" "$port"',
  ].join('\n');
  const res = spawnSync('bash', ['-c', script, 'fixture', envPath], { encoding: 'utf8', timeout: 10_000, windowsHide: true });
  assert.equal(res.status, 0, res.stderr);
  assert.equal(res.stdout, 'https://approve.example.test|39124');
  assert.equal(existsSync(pwnMarker), false);
});
