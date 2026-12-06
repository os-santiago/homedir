const { test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');

// Regression coverage for #1581: a malformed page or browser language must not
// make valid dates disappear. Locale preference: valid page language, then valid
// browser language, then 'en'.
const JS_DIR = path.join(__dirname, '..', '..', 'quarkus-app', 'src', 'main', 'resources', 'META-INF', 'resources', 'js');
const UTILS_SRC = fs.readFileSync(path.join(JS_DIR, 'utils.js'), 'utf8');

function loadUtils(pageLang, browserLang) {
  const documentMock = { documentElement: { lang: pageLang } };
  const navigatorMock = { language: browserLang };
  // eslint-disable-next-line no-new-func
  const fn = new Function('window', 'document', 'navigator', UTILS_SRC + '\nreturn window;');
  return fn({}, documentMock, navigatorMock).HomeDirUtils;
}

const VALID_DATE = '2026-03-15T13:45:00Z';
const expected = (locale, opts) => new Date(VALID_DATE).toLocaleDateString(locale, opts);
const DATE_PRESET = { year: 'numeric', month: 'short', day: 'numeric' };

test('malformed page language falls back to a valid Spanish browser language', () => {
  const utils = loadUtils('bad_locale', 'es');
  assert.strictEqual(utils.formatDate(VALID_DATE), expected('es', DATE_PRESET));
});

test('malformed page and browser languages fall back to en', () => {
  const utils = loadUtils('bad_locale', 'also bad!');
  assert.strictEqual(utils.formatDate(VALID_DATE), expected('en', DATE_PRESET));
});

test('empty page language uses the browser language', () => {
  const utils = loadUtils('', 'es-CL');
  assert.strictEqual(utils.formatDate(VALID_DATE), expected('es-CL', DATE_PRESET));
});

test('missing locale sources fall back to en', () => {
  const utils = loadUtils(undefined, undefined);
  assert.strictEqual(utils.formatDate(VALID_DATE), expected('en', DATE_PRESET));
});

test('a valid page language still wins over the browser language', () => {
  const utils = loadUtils('es', 'en-US');
  assert.strictEqual(utils.formatDate(VALID_DATE), expected('es', DATE_PRESET));
});

test('datetime preset and the formatDateTime alias survive a malformed page language', () => {
  const utils = loadUtils('bad_locale', 'es');
  const out = utils.formatDateTime(VALID_DATE, 'datetime');
  assert.ok(/\d{2}:\d{2}/.test(out), `expected HH:MM in output, got: ${out}`);
});

test('invalid input and invalid Intl options still return an empty string', () => {
  const utils = loadUtils('bad_locale', 'es');
  assert.strictEqual(utils.formatDate(''), '');
  assert.strictEqual(utils.formatDate('not a date'), '');
  assert.strictEqual(utils.formatDate(VALID_DATE, { month: 'invalid-month-style' }), '');
});
