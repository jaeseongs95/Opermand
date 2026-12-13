import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  STRINGS,
  formatBytes,
  formatDateTime,
  formatNumber,
  formatOpKind,
  formatOpState,
  getFormatLocale,
  t,
} from '../../main/resources/static/assets/i18n.js';

function placeholders(str) {
  return [...str.matchAll(/\{([A-Za-z0-9_]+)\}/g)].map(m => m[1]).sort();
}

test('EN and KO catalogs have 100% key and placeholder parity and zero duplicate source keys', () => {
  const enKeys = Object.keys(STRINGS.en).sort();
  const koKeys = Object.keys(STRINGS.ko).sort();
  assert.deepEqual(koKeys, enKeys);
  for (const key of enKeys) {
    assert.deepEqual(
      placeholders(STRINGS.ko[key]),
      placeholders(STRINGS.en[key]),
      `Placeholder mismatch for key: ${key}`
    );
  }

  // Raw source scan catches duplicate object-literal keys that JavaScript silently overwrites at runtime
  const srcPath = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../main/resources/static/assets/i18n.js');
  const src = fs.readFileSync(srcPath, 'utf8');
  for (const locale of ['en', 'ko']) {
    const startRe = new RegExp(`^\\s{2}${locale}:\\s*\\{\\s*$`, 'm');
    const startMatch = startRe.exec(src);
    assert.ok(startMatch, `Expected ${locale}: { block in i18n.js`);
    const afterStart = src.slice(startMatch.index + startMatch[0].length);
    const endMatch = /^\s{2}\},?\s*$/m.exec(afterStart);
    assert.ok(endMatch, `Expected closing brace for ${locale} block in i18n.js`);
    const block = afterStart.slice(0, endMatch.index);
    const seen = new Set();
    const duplicates = [];
    for (const line of block.split(/\r?\n/)) {
      const m = /^\s{4}([A-Za-z0-9_]+)\s*:/.exec(line);
      if (!m) continue;
      if (seen.has(m[1])) duplicates.push(m[1]);
      seen.add(m[1]);
    }
    assert.deepEqual(duplicates, [], `Duplicate keys in i18n.js ${locale} catalog: ${duplicates.join(', ')}`);
  }
  assert.equal(t('revoke', {}, 'ko'), '회수');
  assert.equal(t('oauthRevoke', {}, 'ko'), '폐기');
});

test('t() resists Object.prototype lookup tricks', () => {
  assert.equal(t('__proto__', {}, 'en'), '__proto__');
  assert.equal(t('constructor', {}, 'en'), 'constructor');
  assert.equal(t('toString', {}, 'ko'), 'toString');
  assert.equal(t('connectedMode', Object.create({ mode: 'polluted' }), 'en'), 'Connected ({mode})');
});

test('locale formatting helpers format numbers, bytes, dates, states, and kinds cleanly', () => {
  assert.equal(getFormatLocale('en'), 'en-US');
  assert.equal(getFormatLocale('ko'), 'ko-KR');
  assert.equal(formatNumber(1234, 'en'), '1,234');
  assert.equal(formatBytes(512, 'en'), '512 B');
  assert.match(formatBytes(2048, 'en'), /2 KiB/);
  assert.equal(formatDateTime(0, 'en'), '—');
  assert.equal(formatOpState('completed', 'ko'), '완료');
  assert.equal(formatOpState('never_ran', 'ko'), '미실행');
  assert.equal(formatOpState('never_ran', 'en'), 'Never ran');
  assert.equal(formatOpKind('desktop', 'en'), 'Desktop');
});
