import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  OPERATION_STATE,
  STRINGS,
  THEME_STORAGE_KEY,
  UI_THEME,
  formatBytes,
  formatDateTime,
  formatNumber,
  formatOpKind,
  formatOpState,
  getFormatLocale,
  getLang,
  getLangPreference,
  getThemePreference,
  setLangPreference,
  setThemePreference,
  t,
  UI_LOCALE,
} from '../../main/resources/static/assets/i18n.js';

import { veridgerKind, veridgerCase } from '@jaeseongs95/veridger-test-adapter/veridger-sdk.js';

veridgerKind('UNIT');


function placeholders(str) {
  return [...str.matchAll(/\{([A-Za-z0-9_]+)}/g)].map(m => m[1]).sort();
}

test('EN and KO catalogs have 100% key and placeholder parity and zero duplicate source keys', veridgerCase('SSH_PORTAL-TC-UNIT-3895', () => {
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
    const endMatch = /^\s{2}},?\s*$/m.exec(afterStart);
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
}));

test('t() resists Object.prototype lookup tricks', veridgerCase('SSH_PORTAL-TC-UNIT-3896', () => {
  assert.equal(t('__proto__', {}, 'en'), '__proto__');
  assert.equal(t('constructor', {}, 'en'), 'constructor');
  assert.equal(t('toString', {}, 'ko'), 'toString');
  assert.equal(t('toString', {}, '__proto__'), 'toString');
  assert.equal(t('length', {}, 'toString'), 'length');
  assert.equal(t('name', {}, 'constructor'), 'name');
  assert.equal(t('connectedMode', Object.create({ mode: 'polluted' }), 'en'), 'Connected ({mode})');
}));

test('locale formatting helpers format numbers, bytes, dates, states, and kinds cleanly', veridgerCase('SSH_PORTAL-TC-UNIT-3897', () => {
  assert.equal(getFormatLocale('en'), 'en-US');
  assert.equal(getFormatLocale('ko'), 'ko-KR');
  assert.equal(formatNumber(1234, 'en'), '1,234');
  assert.equal(formatBytes(512, 'en'), '512 B');
  assert.match(formatBytes(2048, 'en'), /2 KiB/);
  assert.equal(formatDateTime(0, 'en'), '—');
  assert.equal(formatOpState('completed', 'ko'), '완료');
  assert.equal(formatOpState('never_ran', 'ko'), '미실행');
  assert.equal(formatOpState('never_ran', 'en'), 'Never ran');
  assert.equal(formatOpState(OPERATION_STATE.STARTING, 'en'), 'Starting');
  assert.equal(formatOpState(OPERATION_STATE.STARTING, 'ko'), '시작 중');
  assert.equal(formatOpState(OPERATION_STATE.TERMINATING, 'en'), 'Terminating');
  assert.equal(formatOpState(OPERATION_STATE.TERMINATING, 'ko'), '종료 중');
  for (const state of Object.values(OPERATION_STATE)) {
    assert.notEqual(formatOpState(state, 'ko'), state, `KO label missing for ${state}`);
    assert.notEqual(formatOpState(state, 'en'), state, `EN label missing for ${state}`);
  }
  assert.equal(formatOpKind('desktop', 'en'), 'Desktop');
}));

test('theme storage helpers handle SecurityError safely and use THEME_STORAGE_KEY', veridgerCase('SSH_PORTAL-TC-UNIT-3898', () => {
  assert.equal(THEME_STORAGE_KEY, 'opermand.theme');
  const blocked = {
    getItem: () => { throw new Error('SecurityError'); },
    setItem: () => { throw new Error('SecurityError'); },
    removeItem: () => { throw new Error('SecurityError'); },
  };
  assert.equal(getThemePreference(blocked), UI_THEME.SYSTEM);
  assert.doesNotThrow(() => setThemePreference(UI_THEME.DARK, blocked));
  const store = new Map();
  const mem = {
    getItem: k => store.get(k) ?? null,
    setItem: (k, v) => store.set(k, v),
    removeItem: k => store.delete(k),
  };
  setThemePreference(UI_THEME.DARK, mem);
  assert.equal(getThemePreference(mem), UI_THEME.DARK);
  setThemePreference('invalid', mem);
  assert.equal(getThemePreference(mem), UI_THEME.SYSTEM);
}));

test('storage helpers survive globalThis.localStorage getter throwing SecurityError', veridgerCase('SSH_PORTAL-TC-UNIT-3899', () => {
  const prevDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
  Object.defineProperty(globalThis, 'localStorage', {
    configurable: true,
    get() {
      const err = new Error('Storage access denied');
      err.name = 'SecurityError';
      throw err;
    },
  });
  try {
    assert.equal(getLangPreference(), UI_LOCALE.AUTO);
    assert.equal(getThemePreference(), UI_THEME.SYSTEM);
    assert.ok(getLang() === UI_LOCALE.EN || getLang() === UI_LOCALE.KO);
    assert.doesNotThrow(() => setLangPreference(UI_LOCALE.KO));
    assert.doesNotThrow(() => setThemePreference(UI_THEME.DARK));
    assert.ok(t('appTitle').length > 0);
  } finally {
    if (prevDesc) {
      Object.defineProperty(globalThis, 'localStorage', prevDesc);
    } else {
      delete globalThis.localStorage;
    }
  }
}));
