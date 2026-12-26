import { Buffer } from 'node:buffer';
import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const TAG_PATTERN = /^v(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)(?:-(?:0|[1-9][0-9]*|[0-9]*[A-Za-z][0-9A-Za-z]*|[0-9A-Za-z]+(?:-[0-9A-Za-z]+)+)(?:\.(?:0|[1-9][0-9]*|[0-9]*[A-Za-z][0-9A-Za-z]*|[0-9A-Za-z]+(?:-[0-9A-Za-z]+)+))*)?$/;
const REPO_PATTERN = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
const ISO_DATE_PATTERN = /^(\d{4})-(\d{2})-(\d{2})$/;
const DISALLOWED_CONTROL_CHAR_PATTERN = /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F\uFFFD]/;
const PATH_CONTROL_CHAR_PATTERN = /[\x00-\x1F\x7F]/;
const RESERVED_WINDOWS_NAME_PATTERN = /^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$/i;
const DRIVE_PREFIX_PATTERN = /^[A-Za-z]:[\\/]/;
const DRIVE_RELATIVE_PATTERN = /^[A-Za-z]:(?![\\/])/;

// Public repository hygiene patterns built dynamically so this source file itself carries no raw forbidden tokens.
const PUBLIC_HYGIENE_CHECKS = [
    {
        name: 'internal prefix identifier',
        pattern: new RegExp('\\b' + 'ags' + '[-_]', 'i')
    },
    {
        name: 'internal phase or batch identifier',
        pattern: new RegExp(
            '(?:^|[^a-z0-9])(?:' + 'b' + '8[a-z](?:_[a-z0-9]+)?|' + 'wav' + 'e[-\\s]*\\d+)(?=$|[^a-z0-9])',
            'i'
        )
    },
    {
        name: 'internal review round or camelCase phase identifier',
        pattern: new RegExp('(?:(?<=[a-z])' + 'Wav' + 'e\\d+(?=$|[^a-z0-9]|[A-Z])|\\b' + 'R' + '[1-9]\\d*\\b)')
    },
    {
        name: 'internal ledger identifier',
        pattern: new RegExp(
            '\\b(?:' + 'SSH_' + 'PORTAL(?:-[A-Z]+-\\d+)?|'
            + 'AD' + 'R-\\d{4}|'
            + 'VE' + 'R-\\d{4}|'
            + '[ISTCDR]-\\d{4}|'
            + 'TC-[A-Z]+-\\d{4})\\b'
        )
    },
    {
        name: 'internal security tracking identifier',
        pattern: new RegExp('(?:^|[^a-z0-9])(?:' + 'se' + 'c[-_]?\\d{2,4}|' + 'S\\d+-' + 'NEW-\\d{2}|' + 'F-S\\d+-\\d{2}|' + 'P\\d+[A-Z]-(?:F|NEW-|P\\d+-)\\d+)(?=$|[^a-z0-9])', 'i')
    },
    {
        name: 'internal review or verification marker',
        pattern: new RegExp(
            '(?:\\b' + 're-' + 'aud' + 'it\\b'
            + '|\\b' + 'aud' + 'it\\s+round\\s+R?\\d+\\b'
            + '|\\bround\\s+R\\d+\\b'
            + '|\\b' + 'aud' + 'it\\s+condition\\s+\\d+\\b'
            + '|\\b' + 'aud' + 'it\\s+F\\d+\\b'
            + '|\\b' + 're' + 'wo' + 'rk\\s+R\\d+\\b'
            + '|\\b' + 'TC-' + 'R\\d+-F\\d+\\b'
            + '|\\(\\s*' + 're' + 'wo' + 'rk\\s*\\))',
            'i'
        )
    },
    {
        name: 'internal static-analysis rule identifier',
        pattern: new RegExp('\\b(?:java|javascript|typescript|python|kotlin|xml|docker|sh|c|cpp|Web|secrets|css|plsql):' + 'S\\d{3,4}\\b')
    },
    {
        name: 'private host, MCP server, or local developer path',
        pattern: new RegExp(
            '(?:\\b(?:' + 'sona' + 'r|' + 'nexu' + 's|' + 'ide' + 'a|' + 'ledg' + 'er(?:-[a-z0-9]+)?)\\.[a-z0-9.-]+\\.(?:dev|internal|lan|local)\\b'
            + '|\\b(?:[a-z0-9-]+\\.)*(?:internal\\.lan)\\b'
            + '|\\b(?:test|prod)_server_' + 'mcp\\b'
            + '|\\bd:[/\\\\]+' + 'gemi' + 'ni\\b'
            + '|\\b[a-z]:[/\\\\]+users[/\\\\]+(?!operator\\b|user\\b|x\\b|alice\\b|bob\\b|example\\b|admin\\b|your-?user\\b)[a-z0-9._-]{4,}\\b)',
            'i'
        )
    }
];

function isReservedWindowsSegment(segment) {
    const dotIdx = segment.indexOf('.');
    const base = dotIdx >= 0 ? segment.slice(0, dotIdx) : segment;
    const stripped = base.replace(/[ .]+$/g, '');
    return stripped.length > 0 && RESERVED_WINDOWS_NAME_PATTERN.test(stripped);
}

export function validateTag(tag) {
    if (typeof tag !== 'string' || !TAG_PATTERN.test(tag)) {
        throw new Error(`Invalid release tag: ${String(tag)}`);
    }
    return tag;
}

export function validateRepo(repo) {
    if (typeof repo !== 'string' || !REPO_PATTERN.test(repo)) {
        throw new Error(`Invalid GitHub repository slug: ${String(repo)}`);
    }
    const [owner, name] = repo.split('/');
    if (owner === '.' || owner === '..' || name === '.' || name === '..') {
        throw new Error(`Invalid GitHub repository slug: ${repo}`);
    }
    return repo;
}

export function assertSafeLocalPath(rawPath, label) {
    if (typeof rawPath !== 'string' || rawPath.trim().length === 0) {
        throw new Error(`${label} must be a non-empty path`);
    }
    if (PATH_CONTROL_CHAR_PATTERN.test(rawPath)) {
        throw new Error(`${label} must not contain control characters`);
    }
    if (/^[\\/]{2}/.test(rawPath)) {
        throw new Error(`${label} must not be a UNC or Windows device path: ${rawPath}`);
    }
    if (DRIVE_RELATIVE_PATTERN.test(rawPath)) {
        throw new Error(`${label} must not be a drive-relative path: ${rawPath}`);
    }
    const afterDriveRaw = DRIVE_PREFIX_PATTERN.test(rawPath) ? rawPath.slice(2) : rawPath;
    if (afterDriveRaw.includes(':')) {
        throw new Error(`${label} must not contain NTFS alternate data streams or colon characters: ${rawPath}`);
    }
    for (const rawSeg of afterDriveRaw.split(/[\\/]+/)) {
        if (!rawSeg || rawSeg === '.' || rawSeg === '..') {
            continue;
        }
        if (isReservedWindowsSegment(rawSeg)) {
            throw new Error(`${label} contains a reserved Windows device name: ${rawSeg}`);
        }
    }
    const normalized = path.normalize(rawPath);
    const parsed = path.parse(normalized);
    if (parsed.root.startsWith('\\\\') || parsed.root.startsWith('//')) {
        throw new Error(`${label} must not resolve to a UNC root: ${rawPath}`);
    }
    const remainder = normalized.slice(parsed.root.length);
    if (remainder.includes(':')) {
        throw new Error(`${label} must not contain NTFS alternate data streams or colon characters: ${rawPath}`);
    }
    for (const segment of remainder.split(/[\\/]+/)) {
        if (!segment || segment === '.' || segment === '..') {
            continue;
        }
        if (isReservedWindowsSegment(segment)) {
            throw new Error(`${label} contains a reserved Windows device name: ${segment}`);
        }
    }
    return path.resolve(normalized);
}

function lstatOrNull(targetPath) {
    try {
        return fs.lstatSync(targetPath);
    } catch (error) {
        if (error && error.code === 'ENOENT') {
            return null;
        }
        throw error;
    }
}

function assertAllExistingAncestorsSafe(dirPath) {
    const parsed = path.parse(dirPath);
    const segments = dirPath.slice(parsed.root.length).split(/[\\/]+/).filter(Boolean);
    let cursor = parsed.root;
    for (const segment of segments) {
        cursor = path.join(cursor, segment);
        const stat = lstatOrNull(cursor);
        if (!stat) {
            break;
        }
        if (stat.isSymbolicLink() || !stat.isDirectory()) {
            throw new Error(`Refusing unsafe output ancestor: ${cursor}`);
        }
    }
}

export function assertPublicReleaseHygiene(markdown, label) {
    for (const check of PUBLIC_HYGIENE_CHECKS) {
        if (check.pattern.test(markdown)) {
            throw new Error(`Public release hygiene violation (${check.name}) in ${label}`);
        }
    }
}

export function resolveSafeSubpath(rootDir, segments) {
    const safeRoot = assertSafeLocalPath(rootDir, 'root');
    assertAllExistingAncestorsSafe(safeRoot);
    const rootStat = lstatOrNull(safeRoot);
    if (!rootStat || !rootStat.isDirectory() || rootStat.isSymbolicLink()) {
        throw new Error(`Repository root must be a real directory: ${safeRoot}`);
    }
    const realRoot = fs.realpathSync(safeRoot);
    let current = realRoot;

    for (let i = 0; i < segments.length; i += 1) {
        const segment = segments[i];
        if (
            !segment
            || segment === '.'
            || segment === '..'
            || /[\\/:]/.test(segment)
            || PATH_CONTROL_CHAR_PATTERN.test(segment)
        ) {
            throw new Error(`Invalid path segment: ${String(segment)}`);
        }
        if (isReservedWindowsSegment(segment)) {
            throw new Error(`Reserved Windows device name in path segment: ${segment}`);
        }
        current = path.join(current, segment);
        const stat = lstatOrNull(current);
        if (!stat) {
            throw new Error(`Required release file or directory not found: ${path.relative(realRoot, current)}`);
        }
        if (stat.isSymbolicLink()) {
            throw new Error(`Refusing symbolic link or reparse point: ${path.relative(realRoot, current)}`);
        }
        const isLast = i === segments.length - 1;
        if (isLast) {
            if (!stat.isFile()) {
                throw new Error(`Expected regular file: ${path.relative(realRoot, current)}`);
            }
        } else if (!stat.isDirectory()) {
            throw new Error(`Expected directory: ${path.relative(realRoot, current)}`);
        }
    }

    const realTarget = fs.realpathSync(current);
    const rel = path.relative(realRoot, realTarget);
    if (!rel || rel === '..' || rel.startsWith(`..${path.sep}`) || path.isAbsolute(rel)) {
        throw new Error(`Path escapes repository root: ${realTarget}`);
    }
    return realTarget;
}

function readStrictUtf8File(filePath, label) {
    const stat = lstatOrNull(filePath);
    if (!stat || stat.isSymbolicLink() || !stat.isFile()) {
        throw new Error(`Refusing non-regular or symbolic-link file (${label}): ${filePath}`);
    }
    const bytes = fs.readFileSync(filePath);
    if (bytes.length === 0) {
        throw new Error(`Release note file is empty: ${label}`);
    }
    if (bytes.length >= 3 && bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF) {
        throw new Error(`Release note file must not contain a UTF-8 BOM: ${label}`);
    }
    let decoded;
    try {
        decoded = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    } catch (error) {
        if (error instanceof TypeError) {
            throw new Error(`Release note file is not valid UTF-8: ${label}`, { cause: error });
        }
        throw error;
    }
    if (DISALLOWED_CONTROL_CHAR_PATTERN.test(decoded)) {
        throw new Error(`Release note file contains disallowed control or replacement characters: ${label}`);
    }
    return decoded.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
}

function parseCalendarDate(isoDate, label) {
    const match = ISO_DATE_PATTERN.exec(isoDate);
    if (!match) {
        throw new Error(`Invalid ISO release date in ${label}: ${isoDate}`);
    }
    const year = Number(match[1]);
    const month = Number(match[2]);
    const day = Number(match[3]);
    const check = new Date(Date.UTC(year, month - 1, day));
    if (
        check.getUTCFullYear() !== year
        || check.getUTCMonth() !== month - 1
        || check.getUTCDate() !== day
    ) {
        throw new Error(`Non-existent calendar date in ${label}: ${isoDate}`);
    }
    return isoDate;
}

function assertBalancedCodeFences(markdown, label) {
    let fenceChar = null;
    let fenceLen = 0;
    for (const line of markdown.split('\n')) {
        const match = /^\s*(`{3,}|~{3,})(.*)$/.exec(line);
        if (!match) {
            continue;
        }
        const marker = match[1];
        const rest = match[2];
        if (!fenceChar) {
            if (marker[0] === '`' && rest.includes('`')) {
                continue;
            }
            fenceChar = marker[0];
            fenceLen = marker.length;
        } else if (marker[0] === fenceChar && marker.length >= fenceLen && rest.trim().length === 0) {
            fenceChar = null;
            fenceLen = 0;
        }
    }
    if (fenceChar) {
        throw new Error(`Unbalanced fenced code block in ${label}`);
    }
}

export function parseReleaseNote(rawMarkdown, { tag, lang, label }) {
    const normalizedTag = validateTag(tag);
    assertPublicReleaseHygiene(rawMarkdown, label);
    const lines = rawMarkdown.split('\n');
    const firstNonEmptyIdx = lines.findIndex((line) => line.trim().length > 0);
    if (firstNonEmptyIdx < 0) {
        throw new Error(`Release note is blank: ${label}`);
    }

    const expectedHeading = lang === 'en'
        ? `# Opermand ${normalizedTag} Release Notes`
        : `# Opermand ${normalizedTag} 릴리즈 노트`;
    const actualHeading = lines[firstNonEmptyIdx].trim();
    if (actualHeading !== expectedHeading) {
        throw new Error(`Unexpected heading in ${label}: expected "${expectedHeading}", got "${actualHeading}"`);
    }

    const datePrefix = lang === 'en' ? '**Release Date:**' : '**배포일:**';
    let dateLineIdx = -1;
    let dateValue = null;

    for (let i = firstNonEmptyIdx + 1; i < lines.length; i += 1) {
        const trimmed = lines[i].trim();
        if (trimmed.startsWith('## ')) {
            break;
        }
        if (trimmed.startsWith(datePrefix)) {
            const rest = trimmed.slice(datePrefix.length).trim();
            dateValue = parseCalendarDate(rest, label);
            dateLineIdx = i;
            break;
        }
    }

    if (dateLineIdx < 0 || !dateValue) {
        throw new Error(`Missing "${datePrefix} YYYY-MM-DD" metadata line before first section in ${label}`);
    }

    const body = lines.slice(dateLineIdx + 1).join('\n').trim();
    if (!body) {
        throw new Error(`Release note body after date line is empty: ${label}`);
    }
    if (!/^##\s+\S/m.test(body)) {
        throw new Error(`Release note body must contain at least one "## " section heading: ${label}`);
    }
    assertBalancedCodeFences(body, label);

    return { date: dateValue, body };
}

export function assembleReleaseNotes({ rootDir, tag, repo }) {
    const validTag = validateTag(tag);
    const validRepo = validateRepo(repo);

    const enRel = `docs/releases/${validTag}.md`;
    const koRel = `docs/releases/${validTag}.ko.md`;
    const enPath = resolveSafeSubpath(rootDir, ['docs', 'releases', `${validTag}.md`]);
    const koPath = resolveSafeSubpath(rootDir, ['docs', 'releases', `${validTag}.ko.md`]);

    const enRaw = readStrictUtf8File(enPath, enRel);
    const koRaw = readStrictUtf8File(koPath, koRel);

    const en = parseReleaseNote(enRaw, { tag: validTag, lang: 'en', label: enRel });
    const ko = parseReleaseNote(koRaw, { tag: validTag, lang: 'ko', label: koRel });

    if (en.date !== ko.date) {
        throw new Error(`Release date mismatch between ${enRel} (${en.date}) and ${koRel} (${ko.date})`);
    }

    const enUrl = `https://github.com/${validRepo}/blob/${validTag}/${enRel}`;
    const koUrl = `https://github.com/${validRepo}/blob/${validTag}/${koRel}`;

    const combined = [
        `# Opermand ${validTag}`,
        '',
        `**Release Date:** ${en.date} | [Release Notes (EN)](${enUrl}) | [릴리즈 노트 (KO)](${koUrl})`,
        '',
        en.body,
        '',
        '---',
        '',
        `# Opermand ${validTag} (한국어)`,
        '',
        `**배포일:** ${ko.date} | [Release Notes (EN)](${enUrl}) | [릴리즈 노트 (KO)](${koUrl})`,
        '',
        ko.body,
        ''
    ].join('\n');

    if (DISALLOWED_CONTROL_CHAR_PATTERN.test(combined)) {
        throw new Error('Assembled release notes contain disallowed control or replacement characters');
    }
    assertPublicReleaseHygiene(combined, `assembled release notes (${validTag})`);

    return {
        tag: validTag,
        repo: validRepo,
        date: en.date,
        enPath,
        koPath,
        body: combined
    };
}

export function evaluateReleaseGate({ eventName, ref, refName, expectedTag, inputPublish = false, isOnMain = false }) {
    const validExpectedTag = validateTag(expectedTag);
    const publishRequested = String(inputPublish) === 'true';

    if (eventName === 'workflow_dispatch') {
        if (typeof ref === 'string' && ref.startsWith('refs/tags/v') && refName !== validExpectedTag) {
            throw new Error(`Tag ${refName} does not match project version tag ${validExpectedTag}`);
        }
        if (!publishRequested) {
            return { shouldPublish: false, releaseTag: validExpectedTag };
        }
        if (ref !== 'refs/heads/main') {
            throw new Error(`Publishing a release via workflow_dispatch is allowed only on refs/heads/main (got: ${String(ref)})`);
        }
        return { shouldPublish: true, releaseTag: validExpectedTag };
    }

    if (eventName === 'push') {
        if (typeof ref !== 'string' || !ref.startsWith('refs/tags/v')) {
            throw new Error(`Push release trigger requires a refs/tags/v* ref (got: ${String(ref)})`);
        }
        if (refName !== validExpectedTag) {
            throw new Error(`Tag ${refName} does not match project version tag ${validExpectedTag}`);
        }
        if (!isOnMain) {
            throw new Error(`Refusing push tag release ${refName}: tagged commit is not contained in origin/main`);
        }
        return { shouldPublish: true, releaseTag: refName };
    }

    throw new Error(`Unsupported release workflow event: ${String(eventName)}`);
}

export function shouldVerifyReleaseNotes({ shouldPublish, enExists, koExists }) {
    return Boolean(shouldPublish || enExists || koExists);
}

export function writeOutputFileSafely(outPath, content) {
    const resolvedOut = assertSafeLocalPath(outPath, 'out');
    const parentDir = path.dirname(resolvedOut);

    // Inspect EVERY existing ancestor from root down so a symlink/junction above an existing subdirectory cannot bypass validation.
    assertAllExistingAncestorsSafe(parentDir);

    fs.mkdirSync(parentDir, { recursive: true });

    assertAllExistingAncestorsSafe(parentDir);
    const parentStat = lstatOrNull(parentDir);
    if (!parentStat || parentStat.isSymbolicLink() || !parentStat.isDirectory()) {
        throw new Error(`Refusing unsafe output directory: ${parentDir}`);
    }
    const existing = lstatOrNull(resolvedOut);
    if (existing) {
        if (existing.isSymbolicLink() || !existing.isFile()) {
            throw new Error(`Refusing to overwrite symlink or non-regular output target: ${resolvedOut}`);
        }
    }
    const flags = fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_TRUNC | (fs.constants.O_NOFOLLOW || 0);
    const fd = fs.openSync(resolvedOut, flags, 0o600);
    try {
        fs.writeFileSync(fd, Buffer.from(content, 'utf8'));
    } finally {
        fs.closeSync(fd);
    }
    return resolvedOut;
}

function parseCliArgs(argv) {
    if (argv[0] === '--check-gate') {
        const gate = { mode: 'gate', eventName: '', ref: '', refName: '', expectedTag: '', inputPublish: 'false', isOnMain: 'false' };
        const map = {
            '--event': 'eventName',
            '--ref': 'ref',
            '--ref-name': 'refName',
            '--expected-tag': 'expectedTag',
            '--input-publish': 'inputPublish',
            '--is-on-main': 'isOnMain'
        };
        for (let i = 1; i < argv.length; i += 1) {
            const arg = argv[i];
            const key = map[arg];
            if (!key) {
                throw new Error(`Unknown CLI argument: ${arg}`);
            }
            if (i + 1 >= argv.length) {
                throw new Error(`Missing value for ${arg}`);
            }
            const value = argv[i + 1];
            if (value.startsWith('-')) {
                throw new Error(`Refusing option-like value for ${arg}: ${value}`);
            }
            gate[key] = value;
            i += 1;
        }
        return gate;
    }

    const parsed = { mode: 'assemble', tag: '', repo: '', out: '', root: process.cwd() };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === '--tag' || arg === '--repo' || arg === '--out' || arg === '--root') {
            if (i + 1 >= argv.length) {
                throw new Error(`Missing value for ${arg}`);
            }
            const value = argv[i + 1];
            if (value.startsWith('-')) {
                throw new Error(`Refusing option-like value for ${arg}: ${value}`);
            }
            parsed[arg.slice(2)] = value;
            i += 1;
        } else {
            throw new Error(`Unknown CLI argument: ${arg}`);
        }
    }
    if (!parsed.tag || !parsed.repo || !parsed.out) {
        throw new Error('Usage: node packaging/release/assemble-release-notes.mjs --tag vX.Y.Z --repo owner/repo --out path/to/release-notes.md [--root path]');
    }
    return parsed;
}

const isMainModule = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isMainModule) {
    try {
        const options = parseCliArgs(process.argv.slice(2));
        if (options.mode === 'gate') {
            const decision = evaluateReleaseGate({
                eventName: options.eventName,
                ref: options.ref,
                refName: options.refName,
                expectedTag: options.expectedTag,
                inputPublish: options.inputPublish === 'true',
                isOnMain: options.isOnMain === 'true'
            });
            process.stdout.write(`should_publish=${decision.shouldPublish}\nrelease_tag=${decision.releaseTag}\n`);
        } else {
            const result = assembleReleaseNotes({
                rootDir: options.root,
                tag: options.tag,
                repo: options.repo
            });
            const writtenPath = writeOutputFileSafely(options.out, result.body);
            process.stdout.write(`Assembled bilingual release notes for ${result.tag} (${result.date}) -> ${writtenPath} (${Buffer.byteLength(result.body, 'utf8')} bytes)\n`);
        }
    } catch (error) {
        process.stderr.write(`Error: ${error instanceof Error ? error.message : String(error)}\n`);
        process.exit(1);
    }
}
