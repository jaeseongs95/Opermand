import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(THIS_DIR, '..', '..');

// Declares the Veridger TEST_CASE_KIND code and test case markers (no-op at runtime).
function veridgerKind(_kind) {}
function veridgerCase(_caseIds, fn) { return fn; }

veridgerKind('SEC');
const VALIDATE_SEMVER_REL = 'packaging/release/validate-semver.sh';
const MIRROR_REL = '.github/scripts/configure-nexus-gradle-mirror.sh';
const ASSEMBLE_MJS = path.join(REPO_ROOT, 'packaging', 'release', 'assemble-release-notes.mjs');
const RELEASE_YML = path.join(REPO_ROOT, '.github', 'workflows', 'release.yml');
const BUILD_DEB_SH = path.join(REPO_ROOT, 'packaging', 'debian', 'build-deb.sh');
const BUILD_RPM_SH = path.join(REPO_ROOT, 'packaging', 'rpm', 'build-rpm.sh');

function extractJsTagRegex() {
    const src = fs.readFileSync(ASSEMBLE_MJS, 'utf8');
    const m = /const TAG_PATTERN = \/(.+)\/;/.exec(src);
    assert.ok(m, 'TAG_PATTERN must exist in assemble-release-notes.mjs');
    return new RegExp(m[1]);
}

function extractReleaseYmlTagRegex() {
    const src = fs.readFileSync(RELEASE_YML, 'utf8');
    const m = /re\.fullmatch\(r"(v[^"]+)", release_tag\)/.exec(src);
    assert.ok(m, 'release_tag regex must exist in release.yml');
    return new RegExp(`^(?:${m[1]})$`);
}

function extractShellSemverRegex() {
    const src = fs.readFileSync(path.join(REPO_ROOT, VALIDATE_SEMVER_REL), 'utf8');
    const m = /grep -Eq -- '([^']+)'/.exec(src);
    assert.ok(m, 'SemVer regex must exist in validate-semver.sh');
    return new RegExp(m[1]);
}

function hasCommand(cmd, args = ['-c', 'exit 0']) {
    const res = spawnSync(cmd, args, { stdio: 'ignore' });
    return res.status === 0;
}

function toDebVersion(version) {
    if (!version.includes('-')) {
        return version;
    }
    const idx = version.indexOf('-');
    const core = version.slice(0, idx);
    const pre = version.slice(idx + 1).replaceAll('.', '+').replaceAll('-', '.');
    return `${core}~${pre}`;
}

function toRpmVersion(version) {
    if (!version.includes('-')) {
        return version;
    }
    const idx = version.indexOf('-');
    const core = version.slice(0, idx);
    const pre = version.slice(idx + 1).replaceAll('.', '^').replaceAll('-', '.');
    return `${core}~${pre}`;
}

test('SemVer regexes in validate-semver.sh, assemble-release-notes.mjs, and release.yml agree identically', veridgerCase('SSH_PORTAL-TC-SEC-1004', () => {
    const jsRe = extractJsTagRegex();
    const ymlRe = extractReleaseYmlTagRegex();
    const shRe = extractShellSemverRegex();

    const validVersions = [
        '0.0.0',
        '1.2.3',
        '4.5.4',
        '4.5.4-alpha',
        '4.5.4-alpha.1',
        '4.5.4-alpha-1',
        '4.5.4-alpha-beta.1',
        '4.5.4-0.3.7',
        '4.5.4-x.7.z.92',
        '4.5.4-a-b',
        '4.5.4-0a',
        '4.5.4-rc.1'
    ];
    const invalidVersions = [
        '',
        '01.2.3',
        '1.02.3',
        '1.2.03',
        '1.2',
        '1.2.3.4',
        '1.2.3-',
        '1.2.3-.1',
        '1.2.3-01',
        '1.2.3-a..b',
        '1.2.3-a--b',
        '1.2.3--a',
        '1.2.3-a-',
        '1.2.3+build.1',
        '1.2.3~rc.1',
        '1.2.3;echo',
        '1.2.3 ',
        ' 1.2.3',
        '1.2.3\n',
        '1.2.3\r'
    ];

    const shAvailable = hasCommand('sh');
    for (const ver of validVersions) {
        assert.equal(jsRe.test(`v${ver}`), true, `JS rejected valid v${ver}`);
        assert.equal(ymlRe.test(`v${ver}`), true, `release.yml rejected valid v${ver}`);
        assert.equal(shRe.test(ver), true, `shell regex rejected valid ${ver}`);
        if (shAvailable && !/[\r\n]/.test(ver)) {
            const res = spawnSync('sh', [VALIDATE_SEMVER_REL, ver], { cwd: REPO_ROOT, stdio: 'ignore' });
            assert.equal(res.status, 0, `validate-semver.sh rejected valid ${ver}`);
        }
    }
    for (const ver of invalidVersions) {
        assert.equal(jsRe.test(`v${ver}`), false, `JS accepted invalid v${ver}`);
        assert.equal(ymlRe.test(`v${ver}`), false, `release.yml accepted invalid v${ver}`);
        const shellGuardRejects = ver === '' || /[^0-9A-Za-z.-]/.test(ver) || !shRe.test(ver);
        assert.equal(shellGuardRejects, true, `shell accepted invalid ${JSON.stringify(ver)}`);
        if (shAvailable) {
            const res = spawnSync('sh', [VALIDATE_SEMVER_REL, ver], { cwd: REPO_ROOT, stdio: 'ignore' });
            assert.notEqual(res.status, 0, `validate-semver.sh accepted invalid ${JSON.stringify(ver)}`);
        }
    }
}));

test('Debian and RPM pre-release mappings avoid collisions and preserve SemVer ordering', veridgerCase('SSH_PORTAL-TC-SEC-1005', () => {
    const debScript = fs.readFileSync(BUILD_DEB_SH, 'utf8');
    const rpmScript = fs.readFileSync(BUILD_RPM_SH, 'utf8');
    assert.match(debScript, /DEB_PRE_SAFE="\$\(printf '%s' "\$DEB_PRE" \| tr '\.-' '\+\.'\)"/);
    assert.match(rpmScript, /RPM_PRE_SAFE="\$\(printf '%s' "\$RPM_PRE" \| tr '\.-' '\^\.'\)"/);

    assert.notEqual(toDebVersion('4.5.4-alpha-1'), toDebVersion('4.5.4-alpha.1'));
    assert.notEqual(toRpmVersion('4.5.4-alpha-1'), toRpmVersion('4.5.4-alpha.1'));
    assert.equal(toDebVersion('4.5.4-alpha-1'), '4.5.4~alpha.1');
    assert.equal(toDebVersion('4.5.4-alpha.1'), '4.5.4~alpha+1');
    assert.equal(toRpmVersion('4.5.4-alpha-1'), '4.5.4~alpha.1');
    assert.equal(toRpmVersion('4.5.4-alpha.1'), '4.5.4~alpha^1');
    assert.equal(toDebVersion('4.5.4'), '4.5.4');
    assert.equal(toRpmVersion('4.5.4'), '4.5.4');

    if (hasCommand('dpkg', ['--version'])) {
        const pairs = [
            ['4.5.4-rc.1', '4.5.4', 'lt'],
            ['4.5.4-a-b', '4.5.4-a', 'gt'],
            ['4.5.4-alpha-beta.1', '4.5.4-alpha.1', 'gt'],
            ['4.5.4-alpha-1', '4.5.4-alpha.1', 'gt'],
            ['4.5.4-alpha.1', '4.5.4-alpha.2', 'lt'],
            ['4.5.4-alpha.2', '4.5.4-alpha.10', 'lt'],
            ['4.5.4-alpha', '4.5.4-alpha.1', 'lt'],
            ['4.5.4-1', '4.5.4-alpha', 'lt'],
            ['4.5.4-alpha-1', '4.5.4-alpha-1.1', 'lt'],
            ['4.5.4-beta.11', '4.5.4-rc.1', 'lt']
        ];
        for (const [a, b, op] of pairs) {
            const res = spawnSync('dpkg', ['--compare-versions', toDebVersion(a), op, toDebVersion(b)]);
            assert.equal(res.status, 0, `expected dpkg ${toDebVersion(a)} ${op} ${toDebVersion(b)}`);
        }
    }
}));

test('configure-nexus-gradle-mirror.sh rejects query, fragment, NBSP, traversal, invalid IPv6, and invalid ports', veridgerCase('SSH_PORTAL-TC-SEC-1006', () => {
    if (!hasCommand('bash', ['-c', 'exit 0'])) {
        return;
    }
    const rejected = [
        ['http://mirror.example.org', /must use https:\/\//],
        ['https://mirror.example.org?foo=bar', /query, fragment, or backslash/],
        ['https://mirror.example.org#frag', /query, fragment, or backslash/],
        ['https://mirror.example.org\u00a0', /printable ASCII/],
        ['https://mirror.example.org/a/../b', /empty or parent traversal/],
        ['https://mirror.example.org/a//b', /empty or parent traversal/],
        ['https://user:pass@mirror.example.org', /userinfo/],
        ['https://[::1', /invalid bracketed IPv6/],
        ['https://[bad]', /invalid bracketed IPv6|valid IPv6/],
        ['https://mirror.example.org:', /invalid host or port/],
        ['https://mirror.example.org:0', /invalid host or port|between 1 and 65535/],
        ['https://mirror.example.org:080', /invalid host or port/],
        ['https://mirror.example.org:abc', /invalid host or port/],
        ['https://mirror.example.org:65536', /between 1 and 65535/],
        ['https://mirror.example.org\\path', /query, fragment, or backslash/],
        ['https://mirror.example.org\t', /printable ASCII/],
        ['https://mirror.example.org ', /printable ASCII/]
    ];
    const accepted = [
        'https://mirror.example.org',
        'https://mirror.example.org:8443/nexus',
        'https://[2001:db8::1]:8443',
        'https://[2001:db8::1]/mirror'
    ];
    // Run all cases inside one bash -s session using base64 payloads so no CreateProcess/WSL layer alters bytes or backslashes.
    const lines = [
        'set -euo pipefail',
        'tmp_home="$(mktemp -d)"',
        'trap \'rm -rf "$tmp_home"\' EXIT',
        'run_case() {',
        '  local idx="$1" b64="$2"',
        '  local err_file="$tmp_home/err.$idx"',
        '  local url',
        '  url="$(printf \'%s\' "$b64" | base64 -d)"',
        `  if GRADLE_USER_HOME="$tmp_home" NEXUS_MIRROR_URL="$url" NEXUS_MIRROR_USER=u NEXUS_MIRROR_PASSWORD=p bash "${MIRROR_REL}" >"$tmp_home/out.$idx" 2>"$err_file"; then`,
        '    printf "CASE|%s|0|%s\\n" "$idx" "$(tr \'\\r\\n\' \'  \' < "$tmp_home/out.$idx")"',
        '  else',
        '    local rc=$?',
        '    printf "CASE|%s|%s|%s\\n" "$idx" "$rc" "$(tr \'\\r\\n\' \'  \' < "$err_file")"',
        '  fi',
        '}'
    ];
    rejected.forEach(([url], idx) => {
        lines.push(`run_case r${idx} ${Buffer.from(url, 'utf8').toString('base64')}`);
    });
    accepted.forEach((url, idx) => {
        lines.push(`run_case a${idx} ${Buffer.from(url, 'utf8').toString('base64')}`);
    });
    const out = execFileSync('bash', ['-s'], {
        cwd: REPO_ROOT,
        input: `${lines.join('\n')}\n`,
        encoding: 'utf8'
    });
    const results = new Map();
    for (const line of out.split(/\r?\n/)) {
        const m = /^CASE\|([^|]+)\|(\d+)\|(.*)$/.exec(line);
        if (m) {
            results.set(m[1], { status: Number(m[2]), message: m[3] });
        }
    }
    rejected.forEach(([url, expectedError], idx) => {
        const res = results.get(`r${idx}`);
        assert.ok(res, `missing result for rejected URL ${JSON.stringify(url)}`);
        assert.notEqual(res.status, 0, `expected rejection for URL ${JSON.stringify(url)}`);
        assert.match(res.message, expectedError, `unexpected stderr for ${JSON.stringify(url)}: ${res.message}`);
    });
    accepted.forEach((url, idx) => {
        const res = results.get(`a${idx}`);
        assert.ok(res, `missing result for accepted URL ${JSON.stringify(url)}`);
        assert.equal(res.status, 0, `expected acceptance for URL ${JSON.stringify(url)}, got: ${res.message}`);
        assert.match(res.message, /Configured Gradle Nexus mirror init script/);
    });
}));
