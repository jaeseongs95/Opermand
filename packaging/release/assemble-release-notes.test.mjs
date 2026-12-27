import test from 'node:test';
import assert from 'node:assert/strict';
import { Buffer } from 'node:buffer';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import process from 'node:process';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

import {
    assembleReleaseNotes,
    assertPublicReleaseHygiene,
    assertSafeLocalPath,
    evaluateReleaseGate,
    parseReleaseNote,
    shouldVerifyReleaseNotes,
    validateRepo,
    validateTag,
    writeOutputFileSafely
} from './assemble-release-notes.mjs';

// Declares the Veridger TEST_CASE_KIND code and test case markers (no-op at runtime).
function veridgerKind(_kind) {}
function veridgerCase(_caseIds, fn) { return fn; }

veridgerKind('SEC');


const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(THIS_DIR, '..', '..');
const SCRIPT_PATH = path.join(THIS_DIR, 'assemble-release-notes.mjs');
const RELEASE_WORKFLOW_PATH = path.join(REPO_ROOT, '.github', 'workflows', 'release.yml');

function withTempDir(fn) {
    const dir = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'opermand-release-notes-test-'));
    try {
        return fn(dir);
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

function writeSampleReleaseDocs(rootDir, {
    tag = 'v9.8.7',
    enDate = '2026-12-13',
    koDate = '2026-12-13',
    enHeading = `# Opermand ${tag} Release Notes`,
    koHeading = `# Opermand ${tag} 릴리즈 노트`,
    enBody = 'Summary sentence.\n\n## Highlights\n- Item A\n',
    koBody = '요약 문장입니다.\n\n## 핵심 변경사항\n- 항목 A\n'
} = {}) {
    const relDir = path.join(rootDir, 'docs', 'releases');
    fs.mkdirSync(relDir, { recursive: true });
    fs.writeFileSync(
        path.join(relDir, `${tag}.md`),
        `${enHeading}\n\n**English** | [한국어](${tag}.ko.md)\n\n**Release Date:** ${enDate}\n\n${enBody}`,
        'utf8'
    );
    fs.writeFileSync(
        path.join(relDir, `${tag}.ko.md`),
        `${koHeading}\n\n[English](${tag}.md) | **한국어**\n\n**배포일:** ${koDate}\n\n${koBody}`,
        'utf8'
    );
}

test('assembles real v4.5.4, v4.5.3, v4.5.2, v4.5.1, and v4.5.0 repository release notes with tag-pinned links', veridgerCase('SSH_PORTAL-TC-SEC-0358', () => {
    for (const tag of ['v4.5.4', 'v4.5.3', 'v4.5.2', 'v4.5.1', 'v4.5.0']) {
        const result = assembleReleaseNotes({
            rootDir: REPO_ROOT,
            tag,
            repo: 'jaeseongs95/Opermand'
        });
        assert.equal(result.tag, tag);
        assert.match(result.date, /^\d{4}-\d{2}-\d{2}$/);
        assert.ok(result.body.startsWith(`# Opermand ${tag}\n\n**Release Date:** ${result.date} | `));
        assert.ok(result.body.includes(`https://github.com/jaeseongs95/Opermand/blob/${tag}/docs/releases/${tag}.md`));
        assert.ok(result.body.includes(`https://github.com/jaeseongs95/Opermand/blob/${tag}/docs/releases/${tag}.ko.md`));
        assert.ok(result.body.includes(`\n---\n\n# Opermand ${tag} (한국어)\n\n**배포일:** ${result.date} | `));
        assert.equal(result.body.includes('\r'), false);
        assert.equal(result.body.endsWith('\n'), true);
    }
}));

test('validateTag and validateRepo enforce strict formats and reject traversal or injection', veridgerCase('SSH_PORTAL-TC-SEC-0359', () => {
    assert.equal(validateTag('v4.5.2'), 'v4.5.2');
    assert.equal(validateTag('v4.6.0-rc.1'), 'v4.6.0-rc.1');
    assert.equal(validateTag('v4.5.4-alpha-beta.1'), 'v4.5.4-alpha-beta.1');
    assert.equal(validateTag('v4.5.4-0A.is.legal'), 'v4.5.4-0A.is.legal');
    for (const badTag of [
        '', '4.5.2', 'v4.5', 'v04.5.2', 'v4.05.2', 'v4.5.02',
        'v4.5.2/../x', '--draft', 'v4.5.2;id', 'v4.5.2..1',
        'v4.5.4-', 'v4.5.4-01', 'v4.5.4-..', 'v4.5.4-a..b',
        'v4.5.4-.', 'v4.5.4--', 'v4.5.4-a-', 'v4.5.4--a',
        'v1.0.0-alpha.01', 'v4.5.4+build.1', 'v4.5.4\nevil'
    ]) {
        assert.throws(() => validateTag(badTag), /Invalid release tag/);
    }

    assert.equal(validateRepo('jaeseongs95/Opermand'), 'jaeseongs95/Opermand');
    for (const badRepo of ['', 'Opermand', 'a/b/c', '../Opermand', 'owner/..', 'owner/repo;ls']) {
        assert.throws(() => validateRepo(badRepo), /Invalid GitHub repository slug/);
    }
}));

test('assertSafeLocalPath rejects UNC, mixed-slash UNC, drive-relative, ADS, control chars, and trailing-space Windows reserved names', veridgerCase('SSH_PORTAL-TC-SEC-0360', () => {
    for (const badPath of [
        '',
        '   ',
        '\\\\server\\share\\file.md',
        '//server/share/file.md',
        '\\/server/share/file.md',
        '/\\server/share/file.md',
        '\\\\?\\C:\\temp\\notes.md',
        '\\\\.\\NUL',
        'C:relative\\notes.md',
        'a\0b',
        'notes\n.md',
        'C:\\temp\\notes.md:evilstream',
        path.join(os.tmpdir(), 'notes.md:ads'),
        path.join(os.tmpdir(), 'CON', 'notes.md'),
        path.join(os.tmpdir(), 'CON ', 'notes.md'),
        path.join(os.tmpdir(), 'NUL  ', 'notes.md'),
        path.join(os.tmpdir(), 'CON .txt'),
        path.join(os.tmpdir(), 'LPT1.txt'),
        path.join(os.tmpdir(), 'COM9..')
    ]) {
        assert.throws(() => assertSafeLocalPath(badPath, 'path'), `expected rejection for ${JSON.stringify(badPath)}`);
    }
}));

test('rejects mismatched EN/KO dates, wrong version heading, invalid calendar date, and unbalanced fences', veridgerCase('SSH_PORTAL-TC-SEC-0361', () => {
    withTempDir((dir) => {
        writeSampleReleaseDocs(dir, { tag: 'v1.2.3', enDate: '2026-12-13', koDate: '2026-12-12' });
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.3', repo: 'owner/repo' }),
            /Release date mismatch/
        );
    });

    withTempDir((dir) => {
        writeSampleReleaseDocs(dir, { tag: 'v1.2.3', enHeading: '# Opermand v1.2.2 Release Notes' });
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.3', repo: 'owner/repo' }),
            /Unexpected heading/
        );
    });

    assert.throws(
        () => parseReleaseNote(
            '# Opermand v1.2.3 Release Notes\n\n**Release Date:** 2026-02-30\n\n## Highlights\n- Bad date\n',
            { tag: 'v1.2.3', lang: 'en', label: 'en' }
        ),
        /Non-existent calendar date/
    );

    assert.throws(
        () => parseReleaseNote(
            '# Opermand v1.2.3 Release Notes\n\n**Release Date:** 2026-12-13\n\n## Highlights\n```bash\necho hi\n',
            { tag: 'v1.2.3', lang: 'en', label: 'en' }
        ),
        /Unbalanced fenced code block/
    );
}));

test('rejects UTF-8 BOM, invalid UTF-8 bytes, replacement char U+FFFD, and disallowed control chars', veridgerCase('SSH_PORTAL-TC-SEC-0362', () => {
    withTempDir((dir) => {
        writeSampleReleaseDocs(dir, { tag: 'v1.2.4' });
        const enPath = path.join(dir, 'docs', 'releases', 'v1.2.4.md');
        const original = fs.readFileSync(enPath);
        fs.writeFileSync(enPath, Buffer.concat([Buffer.from([0xEF, 0xBB, 0xBF]), original]));
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
            /UTF-8 BOM/
        );

        fs.writeFileSync(enPath, Buffer.from([0xFF, 0xFE, 0x80]));
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
            (error) => {
                assert.ok(error instanceof Error);
                assert.match(error.message, /not valid UTF-8/);
                assert.ok(error.cause instanceof TypeError);
                return true;
            }
        );

        fs.writeFileSync(enPath, original);
        const originalDecode = TextDecoder.prototype.decode;
        const unexpectedError = new RangeError('simulated unexpected decoder failure');
        TextDecoder.prototype.decode = () => {
            throw unexpectedError;
        };
        try {
            assert.throws(
                () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
                (error) => error === unexpectedError
            );
        } finally {
            TextDecoder.prototype.decode = originalDecode;
        }

        fs.writeFileSync(enPath, new TextDecoder('utf-8').decode(original) + '\uFFFD', 'utf8');
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
            /control or replacement characters/
        );

        fs.writeFileSync(enPath, new TextDecoder('utf-8').decode(original) + '\x07', 'utf8');
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
            /control or replacement characters/
        );
    });
}));

test('rejects public security hygiene leaks in release notes and spares benign public text', veridgerCase('SSH_PORTAL-TC-SEC-0363', () => {
    const forbiddenSamples = [
        'Fixed ' + 'SSH_' + 'PORTAL-I' + '-0581',
        'Tracked ' + 'SSH_' + 'PORTAL-TC-' + 'UNIT-0001',
        'Tracked as ' + 'ADR-' + '0014',
        'Fixed ' + 'SE' + 'C-01 bypass',
        'Fixture ' + 'se' + 'c01_off',
        'Fixture ' + 'b8' + 'd_cov',
        'Criteria ' + 'C' + '-0001 verified',
        'Deliverable ' + 'D' + '-0012',
        'Verified in ' + 'R' + '1 review',
        'Verified in ' + 'R' + '3 review',
        'Verified in ' + 'R' + '12 review',
        'Verified in ' + 'R' + '19 review',
        'Verified in ' + 'R' + '20 review',
        'Fixed ' + 'R' + '25 regression',
        'Gate ' + 'R' + '100 passed',
        'Completed in ' + 'Wav' + 'e 2',
        'Renamed binds' + 'Wav' + 'e2Keys',
        'Note: ' + 're-' + 'aud' + 'it C2, ' + 'R' + '3',
        'Note: ' + 're-' + 'aud' + 'it C2',
        'Note: ' + 'RE-' + 'AUD' + 'IT review',
        'Note: ' + 'aud' + 'it round 13 finding',
        'Note: ' + 'aud' + 'it round ' + 'R' + '20 finding',
        'Note: round ' + 'R' + '20 marker',
        'Note: ' + 'aud' + 'it condition 2 note',
        'Note: ' + 'aud' + 'it F' + '2 finding',
        'Note: ' + 're' + 'wo' + 'rk ' + 'R' + '1 patch',
        'Note: ' + 're' + 'wo' + 'rk ' + 'R' + '20 patch',
        'Note: ' + 'TC-' + 'R' + '3-F6 regression',
        'Note: ' + 'TC-' + 'R' + '20-F6 regression',
        'Note: (' + 're' + 'wo' + 'rk) follow-up',
        'Note: ( ' + 'RE' + 'WO' + 'RK ) follow-up',
        'Fixed ' + 'java:' + 'S3776 complexity',
        'Fixed ' + 'xml:' + 'S1234',
        'Private host https://' + 'sona' + 'r.private.dev',
        'Private path D:\\' + 'gemi' + 'ni\\opermand'
    ];
    for (const sample of forbiddenSamples) {
        assert.throws(
            () => assertPublicReleaseHygiene(sample, 'sample'),
            /Public release hygiene violation/,
            `expected hygiene violation for ${sample}`
        );
        withTempDir((dir) => {
            writeSampleReleaseDocs(dir, {
                tag: 'v1.2.5',
                enBody: `Summary.\n\n## Highlights\n- ${sample}\n`
            });
            assert.throws(
                () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.5', repo: 'owner/repo' }),
                /Public release hygiene violation/
            );
        });
    }

    for (const benign of [
        'Opermand v4.5.2 supports RFC-9728, SHA-256, Java 25, and C:\\Users\\operator\\.ssh\\id_ed25519.\n',
        'Spring Data R2DBC driver, RFC 6143 RFB 3.8, F12 shortcut key, and reworking configuration defaults.\n',
        'Local variables r8, r12, r20, R0, R2D2, 0xb8a1, cases S-01 .. S-10, and C0/C1 control ranges.\n'
    ]) {
        assert.doesNotThrow(
            () => assertPublicReleaseHygiene(benign, 'benign'),
            `unexpected hygiene violation for benign text: ${benign}`
        );
    }
}));

test('refuses symlink and Windows NTFS junction escapes including existing subdirectories and non-regular output targets', veridgerCase('SSH_PORTAL-TC-SEC-0364', () => {
    withTempDir((dir) => {
        const outside = path.join(dir, 'outside');
        const outsideExistingSub = path.join(outside, 'existing_sub');
        const repo = path.join(dir, 'repo');
        fs.mkdirSync(outsideExistingSub, { recursive: true });
        fs.mkdirSync(path.join(repo, 'docs'), { recursive: true });
        fs.writeFileSync(
            path.join(outside, 'v2.0.0.md'),
            '# Opermand v2.0.0 Release Notes\n\n**Release Date:** 2026-12-13\n\n## Highlights\n- External\n',
            'utf8'
        );
        fs.writeFileSync(
            path.join(outside, 'v2.0.0.ko.md'),
            '# Opermand v2.0.0 릴리즈 노트\n\n**배포일:** 2026-12-13\n\n## 핵심 변경사항\n- 외부\n',
            'utf8'
        );

        // Node.js fs.symlinkSync ignores 'junction' on POSIX (creating a normal symlink) and creates an unprivileged NTFS junction on Windows.
        fs.symlinkSync(outside, path.join(repo, 'docs', 'releases'), 'junction');

        assert.throws(
            () => assembleReleaseNotes({ rootDir: repo, tag: 'v2.0.0', repo: 'owner/repo' }),
            /Refusing symbolic link or reparse point/
        );

        // Output escape through junction -> non-existent nested dir
        const outJunction = path.join(dir, 'out-link');
        fs.symlinkSync(outside, outJunction, 'junction');
        assert.throws(
            () => writeOutputFileSafely(path.join(outJunction, 'nested', 'notes.md'), 'hello\n'),
            /Refusing unsafe output ancestor/
        );

        // Output escape through junction -> EXISTING subdirectory (must inspect ALL ancestors, not break on first existing)
        const escapedTarget = path.join(outJunction, 'existing_sub', 'escaped.md');
        assert.throws(
            () => writeOutputFileSafely(escapedTarget, 'ESCAPED\n'),
            /Refusing unsafe output ancestor/
        );
        assert.equal(fs.existsSync(path.join(outsideExistingSub, 'escaped.md')), false);

        // Existing output target is a directory or junction: refuse before openSync to prevent writing through non-regular targets
        const existingDirOut = path.join(dir, 'existing-dir-target');
        fs.mkdirSync(existingDirOut);
        assert.throws(
            () => writeOutputFileSafely(existingDirOut, 'hello\n'),
            /Refusing to overwrite symlink or non-regular output target/
        );
        const existingJunctionOut = path.join(dir, 'existing-junction-target');
        fs.symlinkSync(outside, existingJunctionOut, 'junction');
        assert.throws(
            () => writeOutputFileSafely(existingJunctionOut, 'hello\n'),
            /Refusing to overwrite symlink or non-regular output target/
        );

        // Existing output target is a file symlink (POSIX or privileged Windows)
        const outsideFile = path.join(outside, 'target.md');
        fs.writeFileSync(outsideFile, 'original\n', 'utf8');
        const symlinkOut = path.join(dir, 'symlink-out.md');
        let createdFileSymlink = false;
        try {
            fs.symlinkSync(outsideFile, symlinkOut, 'file');
            createdFileSymlink = true;
        } catch (error) {
            if (!error || error.code !== 'EPERM') {
                throw error;
            }
        }
        if (createdFileSymlink) {
            assert.throws(
                () => writeOutputFileSafely(symlinkOut, 'overwritten\n'),
                /Refusing to overwrite symlink or non-regular output target/
            );
            assert.equal(fs.readFileSync(outsideFile, 'utf8'), 'original\n');
        }
    });
}));

test('CLI writes BOM-free UTF-8 LF release notes file and rejects option-like values on every flag', veridgerCase('SSH_PORTAL-TC-SEC-0365', () => {
    withTempDir((dir) => {
        writeSampleReleaseDocs(dir, { tag: 'v3.9.0' });
        const outPath = path.join(dir, 'out', 'release-notes.md');
        const stdout = execFileSync(
            process.execPath,
            [SCRIPT_PATH, '--tag', 'v3.9.0', '--repo', 'jaeseongs95/Opermand', '--out', outPath, '--root', dir],
            { encoding: 'utf8' }
        );
        assert.match(stdout, /Assembled bilingual release notes for v3\.9\.0 \(2026-12-13\)/);
        const bytes = fs.readFileSync(outPath);
        assert.notEqual(bytes[0], 0xEF);
        const text = new TextDecoder('utf-8').decode(bytes);
        assert.equal(text.includes('\r'), false);
        assert.ok(text.includes('# Opermand v3.9.0\n'));
        assert.ok(text.includes('# Opermand v3.9.0 (한국어)\n'));

        // Reject option-like values on --tag, --out, and --root so leading hyphens cannot inject CLI flags
        for (const badArgs of [
            [SCRIPT_PATH, '--tag', '--evil', '--repo', 'jaeseongs95/Opermand', '--out', outPath, '--root', dir],
            [SCRIPT_PATH, '--tag', 'v3.9.0', '--repo', 'jaeseongs95/Opermand', '--out', '-evil.md', '--root', dir],
            [SCRIPT_PATH, '--tag', 'v3.9.0', '--repo', 'jaeseongs95/Opermand', '--out', outPath, '--root', '-evil']
        ]) {
            assert.throws(
                () => execFileSync(process.execPath, badArgs, { encoding: 'utf8', stdio: 'pipe', cwd: dir }),
                /Refusing option-like value/
            );
        }
        assert.equal(fs.existsSync(path.join(dir, '-evil.md')), false);
    });
}));

test('evaluateReleaseGate and shouldVerifyReleaseNotes enforce dry-run safety, main-only publishing, and single-note detection', veridgerCase('SSH_PORTAL-TC-SEC-0366', () => {
    // workflow_dispatch with publish_release=false MUST NEVER publish on any ref (including v* tag refs)
    assert.deepEqual(
        evaluateReleaseGate({
            eventName: 'workflow_dispatch',
            ref: 'refs/tags/v4.5.2',
            refName: 'v4.5.2',
            expectedTag: 'v4.5.2',
            inputPublish: false,
            isOnMain: true
        }),
        { shouldPublish: false, releaseTag: 'v4.5.2' }
    );
    assert.deepEqual(
        evaluateReleaseGate({
            eventName: 'workflow_dispatch',
            ref: 'refs/heads/main',
            refName: 'main',
            expectedTag: 'v4.5.2',
            inputPublish: false,
            isOnMain: true
        }),
        { shouldPublish: false, releaseTag: 'v4.5.2' }
    );
    assert.deepEqual(
        evaluateReleaseGate({
            eventName: 'workflow_dispatch',
            ref: 'refs/heads/develop',
            refName: 'develop',
            expectedTag: 'v4.5.2',
            inputPublish: false,
            isOnMain: false
        }),
        { shouldPublish: false, releaseTag: 'v4.5.2' }
    );

    // workflow_dispatch with publish_release=true is allowed ONLY on refs/heads/main
    assert.deepEqual(
        evaluateReleaseGate({
            eventName: 'workflow_dispatch',
            ref: 'refs/heads/main',
            refName: 'main',
            expectedTag: 'v4.5.2',
            inputPublish: true,
            isOnMain: true
        }),
        { shouldPublish: true, releaseTag: 'v4.5.2' }
    );
    for (const nonMainRef of ['refs/heads/develop', 'refs/tags/v4.5.2', 'refs/heads/feature/x']) {
        assert.throws(
            () => evaluateReleaseGate({
                eventName: 'workflow_dispatch',
                ref: nonMainRef,
                refName: nonMainRef.endsWith('v4.5.2') ? 'v4.5.2' : 'branch',
                expectedTag: 'v4.5.2',
                inputPublish: true,
                isOnMain: true
            }),
            /allowed only on refs\/heads\/main/
        );
    }

    // push tag event must match version AND belong to origin/main
    assert.deepEqual(
        evaluateReleaseGate({
            eventName: 'push',
            ref: 'refs/tags/v4.5.2',
            refName: 'v4.5.2',
            expectedTag: 'v4.5.2',
            inputPublish: false,
            isOnMain: true
        }),
        { shouldPublish: true, releaseTag: 'v4.5.2' }
    );
    assert.throws(
        () => evaluateReleaseGate({
            eventName: 'push',
            ref: 'refs/tags/v4.5.2',
            refName: 'v4.5.2',
            expectedTag: 'v4.5.2',
            inputPublish: false,
            isOnMain: false
        }),
        /not contained in origin\/main/
    );
    assert.throws(
        () => evaluateReleaseGate({
            eventName: 'push',
            ref: 'refs/tags/v4.5.1',
            refName: 'v4.5.1',
            expectedTag: 'v4.5.2',
            inputPublish: false,
            isOnMain: true
        }),
        /does not match project version tag/
    );

    // CLI --check-gate smoke check
    const cliDryRun = execFileSync(
        process.execPath,
        [
            SCRIPT_PATH, '--check-gate',
            '--event', 'workflow_dispatch',
            '--ref', 'refs/tags/v4.5.2',
            '--ref-name', 'v4.5.2',
            '--expected-tag', 'v4.5.2',
            '--input-publish', 'false',
            '--is-on-main', 'true'
        ],
        { encoding: 'utf8' }
    );
    assert.equal(cliDryRun, 'should_publish=false\nrelease_tag=v4.5.2\n');

    // Dry-run release notes check must trigger when only one language file exists so missing counterpart fails fast
    assert.equal(shouldVerifyReleaseNotes({ shouldPublish: false, enExists: false, koExists: false }), false);
    assert.equal(shouldVerifyReleaseNotes({ shouldPublish: false, enExists: true, koExists: false }), true);
    assert.equal(shouldVerifyReleaseNotes({ shouldPublish: false, enExists: false, koExists: true }), true);
    assert.equal(shouldVerifyReleaseNotes({ shouldPublish: true, enExists: false, koExists: false }), true);
}));

test('release.yml enforces CI-only atomic publishing, SHA pinning, main-ancestry check, dry-run safety, and privilege separation', veridgerCase('SSH_PORTAL-TC-SEC-0367', () => {
    const workflow = fs.readFileSync(RELEASE_WORKFLOW_PATH, 'utf8').replace(/\r\n/g, '\n');

    // Top-level zero permissions
    assert.match(workflow, /^permissions:\s*{}\s*$/m);

    // Every external uses: must be pinned to a 40-char lowercase hex commit SHA
    const usesMatches = [...workflow.matchAll(/^\s*-?\s*uses:\s*([^\s#]+)/gm)];
    assert.ok(usesMatches.length >= 10, `expected at least 10 uses entries, found ${usesMatches.length}`);
    for (const match of usesMatches) {
        const ref = match[1];
        assert.match(ref, /^[^@]+@[0-9a-f]{40}$/, `unpinned action reference: ${ref}`);
    }

    // Every actions/checkout call must explicitly disable persist-credentials
    const checkoutBlocks = workflow.split(/uses:\s*actions\/checkout@[0-9a-f]{40}/).slice(1);
    assert.ok(checkoutBlocks.length >= 2);
    for (const block of checkoutBlocks) {
        const snippet = block.slice(0, 160);
        assert.match(snippet, /persist-credentials:\s*false/);
    }

    // Verify job must check main ancestry and delegate release gate evaluation + detect single-language missing notes
    assert.match(workflow, /fetch-depth:\s*0/);
    assert.match(workflow, /git merge-base --is-ancestor/);
    assert.match(workflow, /assemble-release-notes\.mjs --check-gate/);
    assert.match(workflow, /\[\s*-f "docs\/releases\/\${RELEASE_TAG}\.md"\s*]\s*\|\|\s*\[\s*-f "docs\/releases\/\${RELEASE_TAG}\.ko\.md"\s*]/);

    // Never interpolate untrusted/event/input expressions directly in run: blocks
    const lines = workflow.split('\n');
    let inRunBlock = false;
    let runIndent = 0;
    for (const line of lines) {
        const runMatch = /^(\s*)run:\s*(.*)$/.exec(line);
        if (runMatch) {
            runIndent = runMatch[1].length;
            const inlineCmd = runMatch[2].trim();
            if (inlineCmd && inlineCmd !== '|' && inlineCmd !== '>') {
                assert.doesNotMatch(inlineCmd, /\$\{\{/);
                inRunBlock = false;
            } else {
                inRunBlock = true;
            }
            continue;
        }
        if (inRunBlock) {
            if (line.trim().length > 0) {
                const indent = line.match(/^(\s*)/)[1].length;
                if (indent <= runIndent) {
                    inRunBlock = false;
                } else {
                    assert.doesNotMatch(line, /\$\{\{/, `direct expression interpolation inside run block: ${line.trim()}`);
                }
            }
        }
    }

    // Attestation must only execute when actually publishing (not on dry-run)
    assert.match(
        workflow,
        /- name: Attest build provenance\n\s+if: needs\.verify\.outputs\.should_publish == 'true'\n\s+uses: actions\/attest-build-provenance@[0-9a-f]{40}/
    );

    // Publish job must have strict privilege separation: no actions/checkout, no --generate-notes, atomic draft publish + read-back
    const publishIdx = workflow.indexOf('\n  publish:\n');
    assert.ok(publishIdx > 0, 'release.yml must define a publish job');
    const publishSection = workflow.slice(publishIdx);
    assert.doesNotMatch(publishSection, /actions\/checkout/);
    assert.doesNotMatch(publishSection, /--generate-notes/);
    assert.match(publishSection, /contents:\s*write/);
    assert.match(publishSection, /--draft/);
    assert.match(publishSection, /--notes-file/);
    assert.match(publishSection, /sha256sum -c SHA256SUMS\.txt/);
    assert.match(publishSection, /sha256sum -c release-meta\.sha256/);
    assert.match(publishSection, /"draft":\s*False|"draft":false|'draft':\s*False/);
}));

test('assertPublicReleaseHygiene blocks extended private host, identifier, Sonar, and tilde-fence variants', veridgerCase('SSH_PORTAL-TC-SEC-1008', () => {
    for (const sample of [
        'https://' + 'nexus.' + 'private.dev',
        'https://' + 'idea.' + 'private.dev',
        'https://' + 'sonar.' + 'inter' + 'nal.lan',
        'Wave' + '-2',
        'sec' + '_01',
        'R-' + '000' + '7',
        'TC-' + 'INT-' + '0342',
        'S3-' + 'NEW-' + '01',
        'F-' + 'S11-' + '03',
        'P8B-' + 'F' + '01',
        'secrets' + ':S1234',
        'css' + ':S1234',
        'plsql' + ':S1234'
    ]) {
        assert.throws(() => assertPublicReleaseHygiene(sample, 'test'), /Public release hygiene violation/, sample);
    }
    assert.throws(
        () => parseReleaseNote('# Opermand v4.5.4 Release Notes\n\n**Release Date:** 2026-12-26\n\n## Summary\n\n~~~bash\necho unclosed\n', {
            tag: 'v4.5.4',
            lang: 'en',
            label: 'unclosed-tilde.md'
        }),
        /Unbalanced fenced code block/
    );
    const parsed = parseReleaseNote('# Opermand v4.5.4 Release Notes\n\n**Release Date:** 2026-12-26\n\n## Summary\n\n~~~bash\necho ok\n~~~\n', {
        tag: 'v4.5.4',
        lang: 'en',
        label: 'closed-tilde.md'
    });
    assert.equal(parsed.date, '2026-12-26');
}));

test('assertPublicReleaseHygiene blocks 2-label private domains and TC-E2E/P/TR identifiers while sparing benign text', veridgerCase('SSH_PORTAL-TC-SEC-1024', () => {
    for (const sample of [
        'https://' + 'nex' + 'us.' + 'internal/repository/maven-public/',
        'https://' + 'son' + 'ar.' + 'lan/dashboard',
        'https://' + 'id' + 'ea.' + 'local/stream',
        'https://' + 'led' + 'ger.' + 'internal/mcp',
        'https://' + 'led' + 'ger-mcp.' + 'internal/mcp',
        'https://' + 'son' + 'ar.' + 'local/api',
        'T' + 'C-' + 'E2E-0001',
        'P' + '-0015',
        'TR' + '-0025'
    ]) {
        assert.throws(() => assertPublicReleaseHygiene(sample, 'test'), /Public release hygiene violation/, sample);
    }
    assert.doesNotThrow(() => assertPublicReleaseHygiene('Opermand v4.5.4 published at https://github.com/jaeseongs95/Opermand', 'benign'));
}));
