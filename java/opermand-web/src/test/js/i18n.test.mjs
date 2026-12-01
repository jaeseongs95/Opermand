import assert from 'node:assert/strict';
import test from 'node:test';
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

test('EN and KO catalogs have 100% key and placeholder parity', () => {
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
