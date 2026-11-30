import { COMMAND_MAX_BYTES, utf8WithinLimit } from '../contracts/ports.mjs';

const moduleCommand = /^[a-z0-9_][a-z0-9_.-]*\\[a-z][a-z0-9]*-[a-z][a-z0-9]*$/i;
const executable = /^[a-z0-9_][a-z0-9_.+-]*\.(?:exe|com|cmd|bat)$/i;
const absoluteExecutable = /^[a-z]:[\\/].+\.(?:exe|com|cmd|bat|ps1)$/i;
// PowerShell은 ASCII와 혼합된 곡선 따옴표(U+2018..U+201E) 및 유니코드 대시(U+2013..U+2015)도 구분자로 해석한다.
// 원문을 정규화하지 않고 전체 명령 평가에 맡긴다.
const curvedQuoteOrDash = /[\u2013-\u2015\u2018-\u201e]/;
const UNIVERSAL_UNSAFE_FLAGS = new Set(['-outfile', '-filepath', '-scriptblock', '-encodedcommand', '-enc', '-ec']);
const ALWAYS_UNSAFE_CMDLETS = new Set([
  'invoke-expression', 'invoke-command', 'start-process',
  'out-file', 'set-content', 'add-content', 'clear-content',
  'new-item', 'remove-item', 'copy-item', 'move-item', 'rename-item',
  'stop-process', 'stop-service', 'restart-service',
  'microsoft.powershell.utility\\invoke-expression',
  'microsoft.powershell.core\\invoke-command',
  'microsoft.powershell.management\\start-process',
  'microsoft.powershell.utility\\out-file',
  'microsoft.powershell.management\\set-content',
  'microsoft.powershell.management\\add-content',
  'microsoft.powershell.management\\clear-content',
  'microsoft.powershell.management\\new-item',
  'microsoft.powershell.management\\remove-item',
  'microsoft.powershell.management\\copy-item',
  'microsoft.powershell.management\\move-item',
  'microsoft.powershell.management\\rename-item',
  'microsoft.powershell.management\\stop-process',
  'microsoft.powershell.management\\stop-service',
  'microsoft.powershell.management\\restart-service',
]);
const ALWAYS_UNSAFE_EXES = new Set(['wscript.exe', 'cscript.exe', 'mshta.exe']);
const SHELL_EXES = new Set(['powershell.exe', 'pwsh.exe', 'powershell_ise.exe', 'cmd.exe']);
const SAFE_SHELL_INFO_FLAGS = new Set(['-?', '/?', '-h', '-help', '--help', '-v', '-version', '--version']);
const EXE_UNSAFE_FLAGS = {
  'git.exe': new Set(['-c', '-u', '--config', '--config-env', '--exec-path', '--upload-pack', '--receive-pack', '--output', '-o', '--ext-diff']),
  'curl.exe': new Set(['-o', '--output', '-O', '--remote-name', '--remote-name-all', '-T', '--upload-file', '-d', '--data',
    '--data-raw', '--data-binary', '--data-urlencode', '-F', '--form', '-X', '--request', '-K', '--config',
    '-D', '--dump-header', '-c', '--cookie-jar', '--trace', '--trace-ascii',
    '--stderr', '--output-dir', '-w', '--write-out', '--next', '--url', '--etag-save', '--libcurl', '--trace-config']),
  'tar.exe': new Set(['--to-command', '--checkpoint-action', '--use-compress-program', '-I', '--rsh-command']),
  'sort.exe': new Set(['-o', '--output', '/o', '--compress-program']),
  'certutil.exe': new Set(['-urlcache', '-decode', '-encode', '-decodehex', '-f', '/urlcache', '/decode', '/encode']),
};
const EXE_SAFE_LONG_FLAGS = {
  'git.exe': {
    exact: new Set(['--version', '--help', '--no-pager', '--paginate', '--oneline', '--stat', '--short', '--porcelain', '--branch', '--all',
      '--graph', '--decorate', '--name-only', '--name-status', '--cached', '--staged', '--format', '--pretty', '--max-count', '--since',
      '--until', '--author', '--grep', '--abbrev-commit', '--no-merges', '--show-toplevel', '--is-inside-work-tree', '--shortstat',
      '--numstat', '--summary', '--word-diff', '--color', '--no-color', '--patch', '--unified']),
    prefixes: ['--format=', '--pretty=', '--max-count=', '--since=', '--until=', '--author=', '--grep=', '--word-diff=', '--color=', '--unified=', '--decorate='],
  },
  'curl.exe': {
    exact: new Set(['--silent', '--show-error', '--fail', '--location', '--head', '--include', '--verbose', '--max-time', '--connect-timeout',
      '--header', '--user-agent', '--compressed', '--http1.1', '--http2', '--ipv4', '--ipv6', '--version', '--help']),
    prefixes: ['--max-time=', '--connect-timeout=', '--header=', '--user-agent='],
  },
  'tar.exe': {
    exact: new Set(['--list', '--verbose', '--gzip', '--bzip2', '--xz', '--zstd', '--file', '--directory', '--numeric-owner', '--utc',
      '--full-time', '--version', '--help']),
    prefixes: ['--file=', '--directory='],
  },
  'sort.exe': {
    exact: new Set(['--reverse', '--numeric-sort', '--general-numeric-sort', '--human-numeric-sort', '--month-sort', '--version-sort',
      '--unique', '--ignore-case', '--ignore-leading-blanks', '--dictionary-order', '--stable', '--check', '--merge', '--key',
      '--field-separator', '--zero-terminated', '--version', '--help']),
    prefixes: ['--key=', '--field-separator=', '--check='],
  },
};

function matchesPosixFlag(arg, flags) {
  if (flags.has(arg)) return true;
  const eq = arg.indexOf('=');
  if (eq > 0 && flags.has(arg.slice(0, eq))) return true;
  return arg.length > 2 && arg[0] === '-' && arg[1] !== '-' && flags.has(arg.slice(0, 2));
}

function isAllowedLongFlag(arg, rule) {
  if (!arg.startsWith('--') || !rule) return true;
  if (rule.exact.has(arg)) return true;
  return rule.prefixes.some(prefix => arg.startsWith(prefix));
}

function isUnsafePowerShellFlag(flagHead) {
  if (UNIVERSAL_UNSAFE_FLAGS.has(flagHead)) return true;
  return (flagHead.length >= 4 && '-outfile'.startsWith(flagHead))
    || (flagHead.length >= 6 && '-filepath'.startsWith(flagHead))
    || (flagHead.length >= 7 && '-scriptblock'.startsWith(flagHead))
    || (flagHead.length >= 4 && '-encodedcommand'.startsWith(flagHead));
}

function checkDangerousWindowsFlags(headKey, args) {
  const slash = Math.max(headKey.lastIndexOf('\\'), headKey.lastIndexOf('/'));
  const exe = slash >= 0 ? headKey.slice(slash + 1) : headKey;
  if (ALWAYS_UNSAFE_CMDLETS.has(headKey) || ALWAYS_UNSAFE_EXES.has(exe)) return true;
  for (const arg of args) {
    const raw = arg.text;
    if (raw === '--') break;
    const lower = raw.toLowerCase();
    const cutCandidates = [lower.indexOf(':'), lower.indexOf('=')].filter(idx => idx > 0);
    const flagHead = cutCandidates.length ? lower.slice(0, Math.min(...cutCandidates)) : lower;
    if (SHELL_EXES.has(exe) && !SAFE_SHELL_INFO_FLAGS.has(lower)) return true;
    if (isUnsafePowerShellFlag(flagHead)) return true;
    if (exe === 'certutil.exe' && EXE_UNSAFE_FLAGS['certutil.exe'].has(flagHead)) return true;
    if (exe === 'sort.exe' && flagHead === '/o') return true;
    const unsafeFlags = EXE_UNSAFE_FLAGS[exe];
    if (unsafeFlags && matchesPosixFlag(raw, unsafeFlags)) return true;
    if (EXE_SAFE_LONG_FLAGS[exe] && !isAllowedLongFlag(raw, EXE_SAFE_LONG_FLAGS[exe])) return true;
  }
  return false;
}

export function windowsPolicyName(value) {
  if (!utf8WithinLimit(value, 512) || value !== value.trim() || curvedQuoteOrDash.test(value) || /[\u0000-\u001f\u007f-\u009f\u061c\u200b\u200e\u200f\u2028-\u202e\u2060-\u2064\u2066-\u2069\ufeff]/.test(value)) return null;
  if (moduleCommand.test(value) || executable.test(value)) return value.toLowerCase();
  if (!absoluteExecutable.test(value) || /[<>"|?*`$]/.test(value) || value.slice(2).includes(':')
    || value.split(/[\\/]/).slice(1).some(part => !part || part === '.' || part === '..' || /[. ]$/.test(part))) return null;
  return value.replaceAll('/', '\\').toLowerCase();
}

/** Literal PowerShell 5.1 name-policy grammar, never a safety classification.
 * Bare extensionless names may resolve to aliases/functions, so require the
 * evaluator. Quotes contain literal arguments only; expansion, scriptblocks,
 * redirection and stop-parsing require whole-command assessment.
 */
export function windowsCommandLineNames(source) {
  const names = new Set(); let i = 0;
  const unknown = () => { throw Error('Unsupported PowerShell command structure'); };
  const whitespace = () => { while (source[i] === ' ' || source[i] === '\t') i++; };
  function word() {
    const quote = source[i] === "'" || source[i] === '"' ? source[i++] : null;
    let text = '';
    if (quote) {
      let closed = false;
      while (i < source.length) {
        const character = source[i++];
        if (character === quote) {
          if (quote === "'" && source[i] === "'") { text += "'"; i++; continue; }
          closed = true; break;
        }
        if (quote === '"' && /[$`]/.test(character)) unknown();
        text += character;
      }
      if (!closed || i < source.length && !/[ \t;|]/.test(source[i])) unknown();
    } else {
      while (i < source.length && !/[ \t;|]/.test(source[i])) {
        const character = source[i++];
        if (/['"`$@(){}\[\],&<>#~]/.test(character)) unknown();
        text += character;
      }
      if (!text || text === '--%') unknown();
    }
    return { text, quoted: Boolean(quote) };
  }
  try {
    if (!utf8WithinLimit(source, COMMAND_MAX_BYTES) || !source.trim() || curvedQuoteOrDash.test(source) || /[\u0000-\u001f\u007f-\u009f]/.test(source)) unknown();
    while (i < source.length) {
      whitespace();
      let callOperator = false;
      if (source[i] === '&') { callOperator = true; i++; whitespace(); }
      const head = word(), name = windowsPolicyName(head.text);
      if (!name || head.quoted && !callOperator) unknown();
      names.add(name);
      const args = [];
      whitespace();
      while (i < source.length && source[i] !== ';' && source[i] !== '|') { args.push(word()); whitespace(); }
      if (checkDangerousWindowsFlags(name, args)) unknown();
      if (i === source.length) break;
      const separator = source[i++]; whitespace();
      if (i === source.length) { if (separator === '|') unknown(); break; }
      if (source[i] === ';' || source[i] === '|') unknown();
    }
    return { names: [...names], complete: names.size > 0, usesSudo: false };
  } catch {
    return { names: [...names], complete: false, usesSudo: false };
  }
}
