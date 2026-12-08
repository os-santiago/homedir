// Regression tests for issue #1525: applicant- and moderator-supplied volunteer
// text must render inert in the admin moderation queue and on the applicant page.
//
// The inline <script> blocks of the real Qute templates are extracted, the Qute
// expressions are stubbed, and the scripts run against a minimal DOM mock with a
// stubbed fetch that returns stored XSS payloads. The HTML assigned to innerHTML
// is then inspected for live markup.
const { test } = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');

const RES_DIR = path.join(__dirname, '..', '..', 'quarkus-app', 'src', 'main', 'resources');
const UTILS_SRC = fs.readFileSync(path.join(RES_DIR, 'META-INF', 'resources', 'js', 'utils.js'), 'utf8');

const PAYLOAD = '<img src=x onerror=alert(1)>';
const BREAKOUT = '</textarea><img src=x onerror=alert(2)>';

function extractPageScript(templateRelPath) {
  const html = fs.readFileSync(path.join(RES_DIR, 'templates', templateRelPath), 'utf8');
  const match = html.match(/<script nonce="\{app:cspNonce\}">([\s\S]*?)<\/script>/);
  assert.ok(match, `inline page script not found in ${templateRelPath}`);
  return match[1]
    .replace(/\{#if [^}]+\}true\{#else\}false\{\/if\}/g, 'true')
    .replace(/\{i18n:([a-z0-9_.]+)\}/gi, '$1')
    .replace(/\{event\.id\}/g, 'evt-1')
    .replace(/\{resolvedLocaleCode\}/g, 'en');
}

function makeEl(tag) {
  const el = {
    tagName: (tag || 'div').toUpperCase(),
    children: [],
    dataset: {},
    style: {},
    innerHTML: '',
    textContent: '',
    value: '',
    hidden: false,
    disabled: false,
    checked: false,
    className: '',
    classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
    addEventListener() {},
    appendChild(child) { this.children.push(child); return child; },
    querySelector() { return makeEl('div'); },
    querySelectorAll() { return []; },
  };
  return el;
}

async function runPageScript(templateRelPath, responses) {
  const elements = {};
  const document = {
    getElementById(id) { return (elements[id] = elements[id] || makeEl('div')); },
    querySelectorAll() { return []; },
    createElement(tag) { return makeEl(tag); },
  };
  const window = {};
  new Function('window', UTILS_SRC)(window);

  const fetch = async (url) => {
    const key = Object.keys(responses).find((suffix) => String(url).split('?')[0].endsWith(suffix));
    const body = key ? responses[key] : {};
    return { ok: true, status: 200, json: async () => body };
  };

  const src = extractPageScript(templateRelPath);
  new Function('window', 'document', 'fetch', 'alert', src)(window, document, fetch, () => {});
  for (let i = 0; i < 10; i++) {
    await new Promise((resolve) => setImmediate(resolve));
  }
  return elements;
}

function assertInert(html, label) {
  assert.ok(html.length > 0, `${label}: nothing was rendered`);
  assert.ok(!/<img\b/i.test(html), `${label}: live <img> tag rendered -> ${html}`);
  assert.ok(!/<\/textarea>\s*<img/i.test(html), `${label}: textarea breakout rendered -> ${html}`);
  assert.ok(html.includes('&lt;img src=x onerror=alert(1)&gt;'), `${label}: payload not shown as escaped text -> ${html}`);
}

test('admin moderation queue escapes applicant_name, about_me, join_reason, differentiator and moderation_note', async () => {
  const item = {
    id: 'sub-1',
    status: 'applied',
    applicant_user_id: PAYLOAD,
    applicant_name: PAYLOAD,
    about_me: PAYLOAD,
    join_reason: PAYLOAD,
    differentiator: PAYLOAD,
    moderation_note: BREAKOUT + PAYLOAD,
    created_at: PAYLOAD,
    updated_at: PAYLOAD,
    rating_weighted: null,
  };
  const elements = await runPageScript('AdminEventVolunteerResource/moderation.html', {
    '/volunteers/submissions': { total: 1, next_offset: null, items: [item] },
  });
  const queue = elements.volQueueList;
  assert.strictEqual(queue.children.length, 1, 'expected one rendered moderation card');
  const html = queue.children[0].innerHTML;
  assertInert(html, 'moderation card');
  for (const field of ['applicant_name', 'about_me', 'join_reason', 'differentiator']) {
    assert.ok(!html.includes(item[field]), `${field} was interpolated raw`);
  }
  assert.ok(html.includes('&lt;/textarea&gt;'), 'moderation_note textarea content was not escaped');
});

test('applicant volunteers page escapes moderator-written moderation_note', async () => {
  const item = {
    id: 'sub-1',
    status: 'not_selected',
    about_me: 'about',
    join_reason: 'reason',
    moderation_note: PAYLOAD,
    created_at: PAYLOAD,
    updated_at: '2026-01-01T00:00:00Z',
  };
  const elements = await runPageScript('EventResource/volunteers.html', {
    '/volunteers/submissions/mine': { items: [item] },
    '/volunteers/submissions/config': { currently_open: true },
  });
  assertInert(elements.volunteerMineInfo.innerHTML, 'applicant status block');
});
