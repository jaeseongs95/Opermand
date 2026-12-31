import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { veridgerCase, veridgerKind } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(THIS_DIR, '..', '..');

veridgerKind('SEC');
const VALIDATE_SEMVER_REL = 'packaging/release/validate-semver.sh';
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
