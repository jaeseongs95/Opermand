import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

import {
    assembleReleaseNotes,
    assertSafeLocalPath,
    parseReleaseNote,
    validateRepo,
    validateTag,
    writeOutputFileSafely
} from './assemble-release-notes.mjs';

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(THIS_DIR, '..', '..');
const SCRIPT_PATH = path.join(THIS_DIR, 'assemble-release-notes.mjs');
const RELEASE_WORKFLOW_PATH = path.join(REPO_ROOT, '.github', 'workflows', 'release.yml');

function withTempDir(fn) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'opermand-release-notes-test-'));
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

test('assembles real v4.5.2, v4.5.1, and v4.5.0 repository release notes with tag-pinned links', () => {
    for (const tag of ['v4.5.2', 'v4.5.1', 'v4.5.0']) {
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
});

test('validateTag and validateRepo enforce strict formats and reject traversal or injection', () => {
    assert.equal(validateTag('v4.5.2'), 'v4.5.2');
    assert.equal(validateTag('v4.6.0-rc.1'), 'v4.6.0-rc.1');
    for (const badTag of ['', '4.5.2', 'v4.5', 'v04.5.2', 'v4.5.2/../x', '--draft', 'v4.5.2;id', 'v4.5.2..1']) {
        assert.throws(() => validateTag(badTag), /Invalid release tag/);
    }

    assert.equal(validateRepo('jaeseongs95/Opermand'), 'jaeseongs95/Opermand');
    for (const badRepo of ['', 'Opermand', 'a/b/c', '../Opermand', 'owner/..', 'owner/repo;ls']) {
        assert.throws(() => validateRepo(badRepo), /Invalid GitHub repository slug/);
    }
});

test('assertSafeLocalPath rejects UNC, mixed-slash UNC, drive-relative, NUL, and Windows reserved device names', () => {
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
        path.join(os.tmpdir(), 'CON', 'notes.md'),
        path.join(os.tmpdir(), 'LPT1.txt')
    ]) {
        assert.throws(() => assertSafeLocalPath(badPath, 'path'));
    }
});

test('rejects mismatched EN/KO dates, wrong version heading, invalid calendar date, and unbalanced fences', () => {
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
});

test('rejects UTF-8 BOM, invalid UTF-8 bytes, replacement char U+FFFD, and disallowed control chars', () => {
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
            /not valid UTF-8/
        );

        fs.writeFileSync(enPath, original.toString('utf8') + '\uFFFD', 'utf8');
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
            /control or replacement characters/
        );

        fs.writeFileSync(enPath, original.toString('utf8') + '\x07', 'utf8');
        assert.throws(
            () => assembleReleaseNotes({ rootDir: dir, tag: 'v1.2.4', repo: 'owner/repo' }),
            /control or replacement characters/
        );
    });
});

test('refuses symlink and Windows NTFS junction escapes in input docs and output directory', () => {
    withTempDir((dir) => {
        const outside = path.join(dir, 'outside');
        const repo = path.join(dir, 'repo');
        fs.mkdirSync(outside, { recursive: true });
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

        const linkType = process.platform === 'win32' ? 'junction' : 'dir';
        fs.symlinkSync(outside, path.join(repo, 'docs', 'releases'), linkType);

        assert.throws(
            () => assembleReleaseNotes({ rootDir: repo, tag: 'v2.0.0', repo: 'owner/repo' }),
            /Refusing symbolic link or reparse point/
        );

        const outJunction = path.join(dir, 'out-link');
        fs.symlinkSync(outside, outJunction, linkType);
        assert.throws(
            () => writeOutputFileSafely(path.join(outJunction, 'nested', 'notes.md'), 'hello\n'),
            /Refusing unsafe output ancestor/
        );
    });
});

test('CLI writes BOM-free UTF-8 LF release notes file and rejects option-like values', () => {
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
        const text = bytes.toString('utf8');
        assert.equal(text.includes('\r'), false);
        assert.ok(text.includes('# Opermand v3.9.0\n'));
        assert.ok(text.includes('# Opermand v3.9.0 (한국어)\n'));

        assert.throws(() => execFileSync(
            process.execPath,
            [SCRIPT_PATH, '--tag', '--evil', '--repo', 'jaeseongs95/Opermand', '--out', outPath, '--root', dir],
            { encoding: 'utf8', stdio: 'pipe' }
        ));
    });
});

test('release.yml enforces CI-only atomic publishing, SHA pinning, and privilege separation', () => {
    const workflow = fs.readFileSync(RELEASE_WORKFLOW_PATH, 'utf8').replace(/\r\n/g, '\n');

    // Top-level zero permissions
    assert.match(workflow, /^permissions:\s*\{\}\s*$/m);

    // Every external uses: must be pinned to a 40-char lowercase hex commit SHA
    const usesMatches = [...workflow.matchAll(/^\s*-?\s*uses:\s*([^\s#]+)/gm)];
    assert.ok(usesMatches.length >= 10, `expected at least 10 uses entries, found ${usesMatches.length}`);
    for (const match of usesMatches) {
        const ref = match[1];
        assert.match(ref, /^[^@]+@[0-9a-f]{40}$/, `unpinned action reference: ${ref}`);
    }

    // Every actions/checkout must explicitly disable persist-credentials
    const checkoutBlocks = workflow.split(/uses:\s*actions\/checkout@[0-9a-f]{40}/).slice(1);
    assert.ok(checkoutBlocks.length >= 2);
    for (const block of checkoutBlocks) {
        const snippet = block.slice(0, 160);
        assert.match(snippet, /persist-credentials:\s*false/);
    }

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
});
