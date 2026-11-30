import { COMMAND_MAX_BYTES, utf8WithinLimit } from '../contracts/ports.mjs';

const PRIVILEGE_WRAPPERS = new Set(['sudo', 'su', 'doas', 'runuser', 'pkexec']);
const PREFIX_WRAPPERS = new Set(['env', 'timeout', 'nice', 'ionice', 'stdbuf', 'nohup', 'setsid', 'command', 'builtin', 'exec']);
const OPAQUE_WRAPPERS = new Set(['xargs', 'parallel', 'watch', 'strace', 'ltrace', 'chrt', 'taskset', 'eval', 'source', '.', 'nsenter', 'chroot', 'unshare', 'flock', 'script']);
const RESERVED = new Set(['if', 'then', 'else', 'elif', 'fi', 'for', 'while', 'until', 'do', 'done', 'case', 'esac', 'function', 'select', 'time', '!', '{', '}']);
const DOAS_PLAIN = new Set(['-n', '-s', '-L']);
const DOAS_VALUE = new Set(['-u', '-C']);
const PKEXEC_PLAIN = new Set(['--keep-cwd', '--disable-internal-agent']);
const ENV_PLAIN = new Set(['-i', '-0', '--ignore-environment', '--null', '-v', '--debug']);
const ENV_VALUE = new Set(['-u', '--unset', '-C', '--chdir']);
const TIMEOUT_PLAIN = new Set(['--preserve-status', '--foreground', '-v', '--verbose']);
const TIMEOUT_VALUE = new Set(['-k', '--kill-after', '-s', '--signal']);
const IONICE_PLAIN = new Set(['-t', '--ignore']);
const IONICE_VALUE = new Set(['-c', '--class', '-n', '--classdata']);
const IONICE_PID = new Set(['-p', '-P', '-u']);
const STDBUF_VALUE = new Set(['-i', '--input', '-o', '--output', '-e', '--error']);
const SETSID_PLAIN = new Set(['-c', '--ctty', '-f', '--fork', '-w', '--wait']);
const AWK_NAMES = new Set(['awk', 'gawk', 'mawk', 'nawk']);
const FIND_EXEC_FLAGS = new Set(['-exec', '-execdir', '-ok', '-okdir']);
const FIND_MUTATING_FLAGS = new Set(['-delete', '-fprint', '-fprint0', '-fprintf', '-fls']);

const UTILITY_FLAG_RULES = {
  tar: {
    unsafe: new Set(['--to-command', '--checkpoint-action', '--use-compress-program', '-I', '--rsh-command']),
    safeLong: new Set(['--list', '--verbose', '--gzip', '--bzip2', '--xz', '--zstd', '--file', '--directory', '--numeric-owner', '--utc', '--full-time', '--version', '--help']),
    safePrefixes: ['--file=', '--directory='],
  },
  git: {
    unsafe: new Set(['-c', '-u', '--config', '--config-env', '--exec-path', '--upload-pack', '--receive-pack', '--output', '-o', '--ext-diff']),
    safeLong: new Set(['--version', '--help', '--no-pager', '--paginate', '--oneline', '--stat', '--short', '--porcelain', '--branch', '--all', '--graph', '--decorate',
      '--name-only', '--name-status', '--cached', '--staged', '--format', '--pretty', '--max-count', '--since', '--until', '--author', '--grep', '--abbrev-commit',
      '--no-merges', '--show-toplevel', '--is-inside-work-tree', '--shortstat', '--numstat', '--summary', '--word-diff', '--color', '--no-color', '--patch', '--unified']),
    safePrefixes: ['--format=', '--pretty=', '--max-count=', '--since=', '--until=', '--author=', '--grep=', '--word-diff=', '--color=', '--unified=', '--decorate='],
  },
  curl: {
    unsafe: new Set(['-o', '--output', '-O', '--remote-name', '--remote-name-all', '-T', '--upload-file', '-d', '--data', '--data-raw', '--data-binary',
      '--data-urlencode', '-F', '--form', '-X', '--request', '-K', '--config', '-D', '--dump-header', '-c', '--cookie-jar', '--trace', '--trace-ascii',
      '--stderr', '--output-dir', '-w', '--write-out', '--next', '--url', '--etag-save', '--libcurl', '--trace-config']),
    safeLong: new Set(['--silent', '--show-error', '--fail', '--location', '--head', '--include', '--verbose', '--max-time', '--connect-timeout',
      '--header', '--user-agent', '--compressed', '--http1.1', '--http2', '--ipv4', '--ipv6', '--version', '--help']),
    safePrefixes: ['--max-time=', '--connect-timeout=', '--header=', '--user-agent='],
  },
  wget: {
    unsafe: new Set(['-O', '--output-document', '-P', '--directory-prefix', '--post-data', '--post-file', '--method', '-i', '--input-file', '--config']),
    safeLong: new Set(['--spider', '--server-response', '--quiet', '--verbose', '--timeout', '--tries', '--version', '--help']),
    safePrefixes: ['--timeout=', '--tries='],
  },
  sort: {
    unsafe: new Set(['-o', '--output', '--compress-program']),
    safeLong: new Set(['--reverse', '--numeric-sort', '--general-numeric-sort', '--human-numeric-sort', '--month-sort', '--version-sort', '--unique',
      '--ignore-case', '--ignore-leading-blanks', '--dictionary-order', '--stable', '--check', '--merge', '--key', '--field-separator',
      '--zero-terminated', '--version', '--help']),
    safePrefixes: ['--key=', '--field-separator=', '--check='],
  },
  rsync: {
    unsafe: new Set(['-e', '--rsh', '--rsync-path']),
    safeLong: new Set(['--dry-run', '--list-only', '--verbose', '--stats', '--human-readable', '--version', '--help']),
    safePrefixes: [],
  },
};
const SED_SAFE_LONG = new Set(['--quiet', '--silent', '--regexp-extended', '--posix', '--separate', '--unbuffered', '--null-data', '--zero-terminated', '--debug', '--version', '--help']);
const AWK_SAFE_LONG = new Set(['--field-separator', '--assign', '--posix', '--traditional', '--non-decimal-data', '--bignum', '--version', '--help']);
const AWK_SAFE_PREFIXES = ['--field-separator=', '--assign='];

const PROGRAM_NAME = /^[A-Za-z0-9_][A-Za-z0-9_.+-]*$/;
const ENV_ASSIGNMENT = /^[A-Za-z_][A-Za-z0-9_]*=.*$/;

function containsPrivilegeWrapper(token) {
  if (!token) return false;
  for (const part of token.split(/[ \t\n\r;&|()`'"\\]+/)) {
    if (!part) continue;
    const base = part.split('/').at(-1);
    if (PRIVILEGE_WRAPPERS.has(base)) return true;
  }
  return false;
}

function isAllowedLongFlag(arg, safeLong, safePrefixes) {
  if (!arg.startsWith('--') || safeLong.has(arg)) return true;
  return safePrefixes.some(prefix => arg.startsWith(prefix));
}

function hasUnsafeOrUnknownUtilityFlag(words, rule) {
  for (let i = 1; i < words.length; i++) {
    const arg = words[i].text;
    if (arg === '--') break;
    if (!isAllowedLongFlag(arg, rule.safeLong, rule.safePrefixes)) return true;
    if (rule.unsafe.has(arg)) return true;
    const eq = arg.indexOf('=');
    if (eq > 0 && rule.unsafe.has(arg.slice(0, eq))) return true;
    if (arg.length > 2 && arg[0] === '-' && arg[1] !== '-') {
      if (rule.unsafe.has(arg.slice(0, 2))) return true;
      for (let k = 1; k < arg.length; k++) {
        if (!/[A-Za-z]/.test(arg[k])) break;
        if (rule.unsafe.has('-' + arg[k])) return true;
      }
    }
  }
  return false;
}

function advanceBracketExpr(text, start) {
  let i = start;
  if (i < text.length && text[i] === '^') i++;
  if (i < text.length && text[i] === ']') i++;
  while (i < text.length) {
    const c = text[i];
    if (c === ']') return i + 1;
    if (c === '[' && i + 1 < text.length && (text[i + 1] === ':' || text[i + 1] === '.' || text[i + 1] === '=')) {
      const close = text.indexOf(text[i + 1] + ']', i + 2);
      if (close < 0) return -1;
      i = close + 2;
      continue;
    }
    i++;
  }
  return -1;
}

function advanceDelimited(text, start, delim, allowBracketExpr) {
  for (let i = start; i < text.length; i++) {
    const c = text[i];
    if (c === '\\' && i + 1 < text.length) { i++; continue; }
    if (allowBracketExpr && c === '[' && delim !== '[') {
      const afterBracket = advanceBracketExpr(text, i + 1);
      if (afterBracket < 0) return -1;
      i = afterBracket - 1;
      continue;
    }
    if (c === delim) return i + 1;
  }
  return -1;
}

function skipSedAddressAndSpace(script, start) {
  let pos = start;
  while (pos < script.length) {
    const c = script[pos];
    if (' \t,!$~+'.includes(c) || (c >= '0' && c <= '9')) { pos++; continue; }
    if (c === '/') {
      const next = advanceDelimited(script, pos + 1, '/', true);
      if (next < 0) return -1;
      pos = next;
      continue;
    }
    if (c === '\\' && pos + 1 < script.length) {
      const next = advanceDelimited(script, pos + 2, script[pos + 1], true);
      if (next < 0) return -1;
      pos = next;
      continue;
    }
    break;
  }
  return pos;
}

function isDangerousSedScript(script) {
  let pos = 0;
  while (pos < script.length) {
    pos = skipSedAddressAndSpace(script, pos);
    if (pos < 0) return true;
    if (pos >= script.length) break;
    const cmd = script[pos];
    if (cmd === ';' || cmd === '\n' || cmd === '{' || cmd === '}') { pos++; continue; }
    if (cmd === '#') {
      const nl = script.indexOf('\n', pos);
      if (nl < 0) break;
      pos = nl + 1;
      continue;
    }
    if (cmd === 'e' || cmd === 'w' || cmd === 'W') return true;
    if (cmd === 's' && pos + 1 < script.length) {
      const delim = script[pos + 1];
      const afterPat = advanceDelimited(script, pos + 2, delim, true);
      const afterRep = afterPat < 0 ? -1 : advanceDelimited(script, afterPat, delim, false);
      if (afterRep < 0) return true;
      pos = afterRep;
      while (pos < script.length && !';\n}'.includes(script[pos])) {
        if ('ewW'.includes(script[pos])) return true;
        pos++;
      }
      continue;
    }
    if (cmd === 'y' && pos + 1 < script.length) {
      const delim = script[pos + 1];
      const afterSrc = advanceDelimited(script, pos + 2, delim, false);
      const afterDst = afterSrc < 0 ? -1 : advanceDelimited(script, afterSrc, delim, false);
      if (afterDst < 0) return true;
      pos = afterDst;
      continue;
    }
    while (pos < script.length && !';\n}'.includes(script[pos])) pos++;
  }
  return false;
}

/** Name-policy grammar, never a shell evaluator or an argument risk classifier.
 * Unsupported/dynamic syntax is incomplete and takes the whole-line Jev path.
 * Bounded to the API's 32KiB UTF-8 command limit and 16 nested wrappers/substitutions.
 */
export function commandLineNames(source, nesting = 0) {
  const names = new Set(); let i = 0, usesSudo = false, complete = true, unsafeEffect = false;
  const unknown = () => { complete = false; throw Error('Unknown command structure'); };
  const scanPrivileges = (words, from) => {
    for (let j = from; j < words.length; j++) if (containsPrivilegeWrapper(words[j].text)) usesSudo = true;
  };
  const inspectSedScript = script => {
    if (isDangerousSedScript(script)) {
      unsafeEffect = true;
      if (containsPrivilegeWrapper(script)) usesSudo = true;
    }
  };
  function checkDangerousFlags(headText, words) {
    if (words.length <= 1) return;
    if (headText === 'find') {
      for (let idx = 1; idx < words.length; idx++) {
        const arg = words[idx].text;
        if (FIND_MUTATING_FLAGS.has(arg)) unsafeEffect = true;
        else if (FIND_EXEC_FLAGS.has(arg)) {
          unsafeEffect = true;
          if (idx + 1 < words.length) {
            const next = words[idx + 1];
            if (containsPrivilegeWrapper(next.text)) usesSudo = true;
            if (!next.dynamic && PROGRAM_NAME.test(next.text) && !RESERVED.has(next.text)) names.add(next.text);
            for (let j = idx + 2; j < words.length; j++) {
              const tok = words[j].text;
              if (tok === ';' || tok === '+') break;
              if (containsPrivilegeWrapper(tok)) usesSudo = true;
            }
          }
        }
      }
      return;
    }
    if (headText === 'sed') {
      let hasExplicitExpr = false, endOfFlags = false, positionalChecked = false;
      for (let idx = 1; idx < words.length; idx++) {
        const arg = words[idx].text;
        if (!endOfFlags && arg === '--') { endOfFlags = true; continue; }
        if (!endOfFlags && arg.startsWith('-') && arg.length > 1) {
          if (arg === '--expression') { hasExplicitExpr = true; if (idx + 1 < words.length) inspectSedScript(words[++idx].text); continue; }
          if (arg.startsWith('--expression=')) { hasExplicitExpr = true; inspectSedScript(arg.slice('--expression='.length)); continue; }
          if (arg.startsWith('--')) { if (!SED_SAFE_LONG.has(arg)) unsafeEffect = true; continue; }
          for (let k = 1; k < arg.length; k++) {
            const flag = arg[k];
            if (flag === 'i' || flag === 'I' || flag === 'f') {
              unsafeEffect = true;
              if (flag === 'f' && k + 1 === arg.length && idx + 1 < words.length && containsPrivilegeWrapper(words[++idx].text)) usesSudo = true;
              break;
            }
            if (flag === 'e') {
              hasExplicitExpr = true;
              const expr = k + 1 < arg.length ? arg.slice(k + 1) : (idx + 1 < words.length ? words[++idx].text : '');
              inspectSedScript(expr); break;
            }
            if (flag === 'l') { if (k + 1 === arg.length && idx + 1 < words.length) idx++; break; }
          }
          continue;
        }
        if (!hasExplicitExpr && !positionalChecked) { positionalChecked = true; inspectSedScript(arg); }
      }
      return;
    }
    if (AWK_NAMES.has(headText)) {
      let endOfFlags = false;
      for (let idx = 1; idx < words.length; idx++) {
        const arg = words[idx].text;
        if (!endOfFlags && arg === '--') { endOfFlags = true; continue; }
        if (!endOfFlags && arg.startsWith('--')) { if (!isAllowedLongFlag(arg, AWK_SAFE_LONG, AWK_SAFE_PREFIXES)) unsafeEffect = true; }
        else if (!endOfFlags && arg.startsWith('-') && arg.length > 1) {
          for (let k = 1; k < arg.length; k++) {
            const flag = arg[k];
            if (flag === 'v' || flag === 'F') break;
            if ('fiElop'.includes(flag)) { unsafeEffect = true; break; }
          }
        }
        if (arg.includes('@load') || arg.includes('@include') || arg.includes('system') || arg.includes('getline') || arg.includes('>') || arg.includes('|')) unsafeEffect = true;
        if (containsPrivilegeWrapper(arg)) usesSudo = true;
      }
      return;
    }
    const rule = UTILITY_FLAG_RULES[headText];
    if (rule && hasUnsafeOrUnknownUtilityFlag(words, rule)) unsafeEffect = true;
  }
  function invocation(words, depth) {
    if (!words.length || nesting + depth > 16) unknown();
    const head = words[0];
    if (containsPrivilegeWrapper(head.text)) usesSudo = true;
    if (head.dynamic || !PROGRAM_NAME.test(head.text) || RESERVED.has(head.text)) { scanPrivileges(words, 1); unknown(); }
    names.add(head.text);
    if (head.text === 'sudo') {
      usesSudo = true; let n = 1;
      while (words[n]?.text.startsWith('-')) {
        if (words[n].dynamic) unknown();
        const flag = words[n++].text;
        if (flag === '--') break;
        if (['-n','--non-interactive','-H','-E','--preserve-env','-S','-k'].includes(flag)) continue;
        if (['-u','--user','-g','--group','-h','--host','-p','--prompt','-C','-T','-R','-D'].includes(flag)) { if (!words[n] || words[n].dynamic) unknown(); n++; continue; }
        if (/^--(?:user|group|host|prompt|preserve-env)=/.test(flag)) continue;
        if (['-l','--list','-v','--validate','-V','--version','--help'].includes(flag) && n === words.length) return;
        unknown();
      }
      if (n === words.length) unknown();
      invocation(words.slice(n), depth + 1); return;
    }
    if (['su', 'runuser'].includes(head.text)) { usesSudo = true; scanPrivileges(words, 1); unknown(); }
    if (head.text === 'doas') {
      usesSudo = true; let n = 1;
      while (words[n]?.text.startsWith('-')) {
        if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
        const flag = words[n++].text;
        if (flag === '--') break;
        if (DOAS_PLAIN.has(flag)) continue;
        if (DOAS_VALUE.has(flag)) { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
        scanPrivileges(words, n); unknown();
      }
      if (n === words.length) unknown();
      invocation(words.slice(n), depth + 1); return;
    }
    if (head.text === 'pkexec') {
      usesSudo = true; let n = 1;
      while (words[n]?.text.startsWith('-')) {
        if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
        const flag = words[n++].text;
        if (flag === '--') break;
        if (PKEXEC_PLAIN.has(flag) || flag.startsWith('--user=')) continue;
        if (flag === '--user') { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
        scanPrivileges(words, n); unknown();
      }
      if (n === words.length) unknown();
      invocation(words.slice(n), depth + 1); return;
    }
    if (OPAQUE_WRAPPERS.has(head.text)) { scanPrivileges(words, 1); unknown(); }
    if (PREFIX_WRAPPERS.has(head.text)) {
      let n = 1;
      if (head.text === 'env') {
        while (n < words.length) {
          const cur = words[n], text = cur.text;
          if (text === '--') { n++; break; }
          if (text === '-') { n++; continue; }
          if (text.startsWith('-')) {
            if (cur.dynamic) { scanPrivileges(words, n); unknown(); }
            if (ENV_PLAIN.has(text) || text.startsWith('--unset=') || text.startsWith('--chdir=')) { n++; continue; }
            if (ENV_VALUE.has(text)) { if (n + 1 >= words.length || words[n + 1].dynamic) { scanPrivileges(words, n); unknown(); } n += 2; continue; }
            scanPrivileges(words, n); unknown();
          }
          if (ENV_ASSIGNMENT.test(text)) { unsafeEffect = true; n++; continue; }
          break;
        }
        if (n >= words.length) return;
      } else if (head.text === 'timeout') {
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (TIMEOUT_PLAIN.has(flag) || flag.startsWith('--kill-after=') || flag.startsWith('--signal=')) continue;
          if (TIMEOUT_VALUE.has(flag)) { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
          scanPrivileges(words, n); unknown();
        }
        if (n >= words.length || words[n].dynamic) { scanPrivileges(words, n); unknown(); }
        n++;
        if (n >= words.length) unknown();
      } else if (head.text === 'nice') {
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (flag.startsWith('--adjustment=') || /^-[0-9]+$/.test(flag)) continue;
          if (flag === '-n' || flag === '--adjustment') { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
          scanPrivileges(words, n); unknown();
        }
        if (n >= words.length) unknown();
      } else if (head.text === 'ionice') {
        let hasPid = false;
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (IONICE_PLAIN.has(flag) || flag.startsWith('--class=') || flag.startsWith('--classdata=')) continue;
          if (IONICE_VALUE.has(flag)) { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
          if (IONICE_PID.has(flag)) { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; hasPid = true; continue; }
          scanPrivileges(words, n); unknown();
        }
        if (hasPid && n >= words.length) return;
        if (n >= words.length) unknown();
      } else if (head.text === 'stdbuf') {
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (flag.startsWith('--input=') || flag.startsWith('--output=') || flag.startsWith('--error=') || /^-[ioe](?:[0-9]+[KMGTP]?|L)$/.test(flag)) continue;
          if (STDBUF_VALUE.has(flag)) { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
          scanPrivileges(words, n); unknown();
        }
        if (n >= words.length) unknown();
      } else if (head.text === 'nohup') {
        if (words[n]?.text === '--') n++;
        if (n >= words.length) unknown();
      } else if (head.text === 'setsid') {
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (SETSID_PLAIN.has(flag)) continue;
          scanPrivileges(words, n); unknown();
        }
        if (n >= words.length) unknown();
      } else if (head.text === 'command') {
        let queryOnly = false;
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (flag === '-p') continue;
          if (['-v', '-V', '-pv', '-pV'].includes(flag)) { queryOnly = true; continue; }
          scanPrivileges(words, n); unknown();
        }
        if (queryOnly) return;
        if (n >= words.length) unknown();
      } else if (head.text === 'builtin') {
        if (words[n]?.text === '--') n++;
        if (n >= words.length) unknown();
      } else if (head.text === 'exec') {
        while (words[n]?.text.startsWith('-')) {
          if (words[n].dynamic) { scanPrivileges(words, n); unknown(); }
          const flag = words[n++].text;
          if (flag === '--') break;
          if (flag === '-c' || flag === '-l') continue;
          if (flag === '-a') { if (!words[n] || words[n].dynamic) { scanPrivileges(words, n); unknown(); } n++; continue; }
          scanPrivileges(words, n); unknown();
        }
        if (n >= words.length) unknown();
      }
      invocation(words.slice(n), depth + 1); return;
    }
    if (['sh','bash','dash','zsh'].includes(head.text)) {
      let code = -1;
      for (let n=1; n<words.length && /^[+-]/.test(words[n].text); n++) {
        const flag=words[n]; if (flag.dynamic) unknown();
        if (flag.text==='--') break;
        if (['--noprofile','--norc','--posix','--restricted'].includes(flag.text)) continue;
        if (!/^[+-][abefhkmnprtuvxBCEHPTilrs]*c?[abefhkmnprtuvxBCEHPTilrs]*$/.test(flag.text) || flag.text.startsWith('+') && flag.text.includes('c')) unknown();
        if (flag.text.includes('c')) { code=n+1; break; }
      }
      if (code<0) return;
      if (!words[code] || words[code].dynamic || depth>=16) unknown();
      const inner = commandLineNames(words[code].text, nesting + depth + 1);
      for (const name of inner.names) names.add(name);
      usesSudo ||= inner.usesSudo;
      if (!inner.complete) unknown();
      return;
    }
    checkDangerousFlags(head.text, words);
  }
  function word(depth) {
    let text = '', dynamic = false, quote = '', started = false;
    while (i < source.length) {
      const c = source[i];
      if (!quote && /[ \t;&|()<>]/.test(c)) break;
      started = true;
      if (c === "'" && quote !== '"') { quote = quote === "'" ? '' : "'"; i++; continue; }
      if (c === '"' && quote !== "'") { quote = quote === '"' ? '' : '"'; i++; continue; }
      if (c === '\\' && quote !== "'") {
        i++; if (i === source.length) unknown();
        if (quote === '"' && !['$','`','"','\\'].includes(source[i])) text += '\\';
        text += source[i++]; continue;
      }
      if (c === '$' && quote !== "'") {
        dynamic = true;
        if (source[i+1] === '(' && source[i+2] !== '(') { i += 2; line(depth+1, true); text += '<substitution>'; continue; }
        if (['{','('].includes(source[i+1])) unknown();
        const variable = /^\$(?:[A-Za-z_][A-Za-z0-9_]*|[0-9@*#?$!-])/.exec(source.slice(i));
        if (!variable) unknown(); text += variable[0]; i += variable[0].length; continue;
      }
      if (c === '`' && quote !== "'") {
        const end = source.indexOf('`', i + 1); if (end < 0) unknown();
        const program = source.slice(i + 1, end); if (program.includes('\\')) unknown();
        const inner = commandLineNames(program, nesting + depth + 1);
        for (const name of inner.names) names.add(name); usesSudo ||= inner.usesSudo;
        if (!inner.complete) unknown(); dynamic = true; text += '<substitution>'; i = end + 1; continue;
      }
      if (!quote && /[*?\[\]{}~]/.test(c)) dynamic = true;
      text += c; i++;
    }
    if (!started || quote) unknown();
    return { text, dynamic };
  }
  function line(depth, nested = false) {
    if (depth > 16) unknown();
    let words = [], needCommand = true;
    const flush = () => { invocation(words, depth); words = []; needCommand = false; };
    while (i < source.length) {
      if (/[ \t]/.test(source[i])) { i++; continue; }
      if (source[i] === '#') { i = source.length; break; }
      if (source[i] === ')') {
        if (!nested) unknown(); if (words.length) flush(); if (needCommand) unknown(); i++; return;
      }
      if (source[i] === '(') unknown();
      const descriptor = /^[0-9]+(?=[<>])/.exec(source.slice(i));
      if (descriptor) { i += descriptor[0].length; continue; }
      if (source[i] === '&' && source[i + 1] === '>') {
        i += 2;
        if (source[i] === '>') i++;
        if (source[i] === '(' || source[i] === '&') unknown();
        while (/[ \t]/.test(source[i] ?? '') && i < source.length) i++;
        word(depth); unsafeEffect = true; continue;
      }
      if (/[;&|]/.test(source[i])) {
        if (!words.length) unknown(); flush();
        const operator = source[i++], doubled = source[i] === operator && operator !== ';'; if (doubled) i++;
        needCommand = doubled || operator === '|'; continue;
      }
      if (/[<>]/.test(source[i])) {
        const operator = source[i++];
        let writesFile = operator === '>';
        if (operator === '>') {
          if (source[i] === '>' || source[i] === '|') i++;
        } else {
          if (source[i] === '<') unknown();
          if (source[i] === '>') { i++; writesFile = true; }
        }
        if (source[i] === '(' || source[i] === '&') unknown();
        while (/[ \t]/.test(source[i] ?? '') && i < source.length) i++;
        word(depth);
        if (writesFile) unsafeEffect = true;
        continue;
      }
      words.push(word(depth)); needCommand = true;
    }
    if (nested) unknown();
    if (words.length) flush(); if (needCommand) unknown();
  }
  try { if (!utf8WithinLimit(source, COMMAND_MAX_BYTES) || !source.length || nesting > 16 || /[\r\n\0]/.test(source)) unknown(); line(0); }
  catch { complete = false; }
  return { names: [...names], complete: complete && !unsafeEffect && names.size > 0, usesSudo };
}
