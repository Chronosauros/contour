import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { Readable } from 'node:stream';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const handler = require('./device-report.js');

const ORIGIN = 'https://contoureq.app';
let ipSeq = 0;

function nextIp() {
  ipSeq += 1;
  const b3 = Math.floor(ipSeq / 250) % 250;
  const b4 = (ipSeq % 250) + 1;
  return `198.18.${b3}.${b4}`;
}

function makeReq({ method = 'POST', origin = ORIGIN, type = 'application/json', body, raw, chunks, contentLength, ip } = {}) {
  let streamChunks;
  let totalLen = 0;
  if (chunks) {
    streamChunks = chunks.map((c) => (Buffer.isBuffer(c) ? c : Buffer.from(c, 'utf8')));
    totalLen = streamChunks.reduce((acc, c) => acc + c.length, 0);
  } else {
    const text = raw !== undefined ? raw : (body !== undefined ? JSON.stringify(body) : '');
    const buf = Buffer.from(text, 'utf8');
    streamChunks = buf.length ? [buf] : [];
    totalLen = buf.length;
  }
  const req = Readable.from(streamChunks);
  req.method = method;
  req.headers = { 'x-forwarded-for': ip || nextIp() };
  if (type !== null) req.headers['content-type'] = type;
  if (origin !== null) req.headers.origin = origin;
  if (contentLength !== null) {
    if (contentLength !== undefined) req.headers['content-length'] = String(contentLength);
    else if (method === 'POST') req.headers['content-length'] = String(totalLen);
  }
  return req;
}

function makeRes() {
  const res = { statusCode: 200, headers: {}, body: '' };
  res.setHeader = (k, v) => { res.headers[k.toLowerCase()] = v; };
  res.end = (s) => { res.body = s || ''; res._done(); };
  res.finished = new Promise((resolve) => { res._done = resolve; });
  return res;
}

async function call(opts) {
  const req = makeReq(opts);
  const res = makeRes();
  await handler(req, res);
  await res.finished;
  let json = null;
  try { json = JSON.parse(res.body); } catch {}
  return { status: res.statusCode, headers: res.headers, json, rawBody: res.body };
}

function extractV2Json(markdown) {
  const m = /<details><summary>Machine-readable report \(v2\)<\/summary>\n\n```json\n([\s\S]*?)\n```\n\n<\/details>/.exec(markdown);
  assert.ok(m, 'expected collapsible Machine-readable report (v2) JSON block');
  return JSON.parse(m[1]);
}

const v1App = {
  v: 1,
  name: 'Truthear KEYX',
  maker: 'Truthear Co.',
  vid: '3302',
  pid: '4362',
  ifaces: [
    {
      n: 3, alt: 0, cls: 3, sub: 0, pro: 0,
      eps: [
        { a: '86', t: 'int', d: 'in', m: 64 },
        { a: '05', t: 'int', d: 'out', m: 64 },
      ],
    },
  ],
  eq: 'HID · 64-byte reports',
  phone: 'Google Pixel 9',
  android: '16',
  sdk: 36,
  app: '1.8.4',
  channel: 'release',
};

const v1Web = {
  v: 1,
  src: 'web',
  name: 'Truthear KEYX',
  vid: '3302',
  pid: '4362',
  eq: 'HID · 64-byte reports',
  ifaces: [],
  browser: 'Chrome 142 · macOS 15.3',
};

const v2App = {
  v: 2,
  src: 'app',
  usb: {
    vid: '3302',
    pid: '4362',
    name: 'Truthear KEYX',
    maker: 'Truthear Co.',
    bcd: '0100',
    eqControl: 'HID · 64-byte reports',
    ifaces: [
      {
        n: 3, alt: 0, cls: 3, sub: 0, pro: 0,
        eps: [
          { a: '86', t: 'int', d: 'in', m: 64 },
          { a: '05', t: 'int', d: 'out', m: 64 },
        ],
      },
    ],
    hid: [{ i: 3, desc: '06 01 FF 09 01 A1 01 85 4B' }],
  },
  probe: {
    family: 'WalkPlay',
    firmware: '0.2',
    slot: { index: 0, label: 'Custom' },
    preampDb: -2.0,
    bandCount: 10,
    bands: Array.from({ length: 10 }, (_, i) => ({
      i,
      type: 'PEAK',
      f: [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000][i],
      g: i === 5 ? -1.5 : 0,
      q: 0.71,
      enabled: true,
    })),
    frames: [
      { op: 'version', tx: '80 0C 00', rx: '80 0C 00 30 2E 32' },
      { op: 'slot', tx: '80 09 00', rx: '80 09 00 00' },
    ],
  },
  verify: {
    status: 'passed',
    testBand: { i: 0, type: 'PEAK', f: 1000, g: -1.0, q: 1.0 },
    readbackMatch: true,
    replugTested: true,
    persistedAfterReplug: true,
    restoredMatch: true,
  },
  env: {
    phone: 'Google Pixel 9 Pro',
    android: '16',
    sdk: 36,
    app: '1.9.0',
    channel: 'release',
  },
};

const v2Web = {
  v: 2,
  src: 'web',
  usb: {
    vid: '2972',
    pid: '0088',
    name: 'FIIO BTR17',
    eqControl: 'HID · 64-byte reports',
    hid: [
      {
        page: 'FF00',
        usage: '0001',
        reports: [
          { kind: 'in', id: 7, bytes: 64, pages: ['FF00'] },
          { kind: 'out', id: 7, bytes: 64, pages: ['FF00'] },
        ],
      },
    ],
  },
  probe: {
    family: 'FiiO',
    firmware: null,
    slot: 160,
    preampDb: 0,
    bandCount: 10,
    bands: [{ i: 0, type: 'PEAK', f: 1000, g: 0, q: 1.0, enabled: true }],
    frames: [{ op: 'slot', tx: 'BB 0B 00 00 16 00 2D EE', rx: 'BB 0B 00 00 16 01 A0 8D EE' }],
  },
  verify: {
    status: 'ok',
    testBand: { i: 0, type: 'PEAK', f: 1000, g: -1.0, q: 1.0 },
    readbackMatch: true,
    replugTested: false,
    persistedAfterReplug: null,
    restoredMatch: true,
  },
  env: {
    browser: 'Chrome 142 · macOS 15.3',
  },
};

function resetEnv() {
  delete process.env.CONTOUR_REPORT_TOKEN;
  delete process.env.CONTOUR_REPORT_REPO;
  delete process.env.CONTOUR_CONTACT_TOKEN;
  delete process.env.CONTOUR_CONTACT_REPO;
}

test('v1 backward compatibility (app and web, test mode)', async () => {
  resetEnv();
  const rApp = await call({ body: { report: v1App, website: '' } });
  assert.equal(rApp.status, 200);
  assert.equal(rApp.json.test, true);
  assert.equal(rApp.json.title, 'Device report: Truthear KEYX');
  assert.match(rApp.json.body, /### VID:PID\n\n`3302:4362`/);
  assert.match(rApp.json.body, /### USB product name, exactly as shown\n\n`"Truthear KEYX"`/);
  assert.match(rApp.json.body, /IF 3 alt 0: class 3\/0\/0, int in 0x86 64, int out 0x05 64/);

  const rWeb = await call({ body: { report: v1Web, website: '' } });
  assert.equal(rWeb.status, 200);
  assert.equal(rWeb.json.test, true);
  assert.match(rWeb.json.body, /Browser: Chrome 142/);
  assert.doesNotMatch(rWeb.json.body, /Phone:/);
});

test('v2 app and web payloads in test mode (probe + verify + collapsible JSON)', async () => {
  resetEnv();
  const rApp = await call({ body: { report: v2App, credit: 'TesterNick', website: '' } });
  assert.equal(rApp.status, 200);
  assert.equal(rApp.json.test, true);
  assert.equal(rApp.json.title, 'Device report: Truthear KEYX');
  assert.equal(rApp.json.contactSaved, undefined);
  assert.match(rApp.json.body, /### Summary/);
  assert.match(rApp.json.body, /- \*\*USB ID:\*\* `3302:4362` · bcdDevice `0100`/);
  assert.match(rApp.json.body, /### USB product name, exactly as shown\n\n`"Truthear KEYX"`/);
  assert.match(rApp.json.body, /- \*\*Chip family:\*\* `WalkPlay` · firmware `0\.2`/);
  assert.match(rApp.json.body, /- \*\*Read EQ:\*\* 10 bands · preamp `-2 dB` · slot `0 \(Custom\)`/);
  assert.match(rApp.json.body, /- \*\*Safe write test:\*\* `passed` \(read-back match, persisted after replug, original restored\)/);
  assert.match(rApp.json.body, /- \*\*Credit:\*\* `TesterNick`/);

  const parsed = extractV2Json(rApp.json.body);
  assert.equal(parsed.v, 2);
  assert.equal(parsed.usb.vid, '3302');
  assert.equal(parsed.probe.bandCount, 10);
  assert.equal(parsed.verify.status, 'passed');
  assert.equal('credit' in parsed, false);
  assert.equal('contact' in parsed, false);

  const rWeb = await call({ body: { report: v2Web, website: '' } });
  assert.equal(rWeb.status, 200);
  assert.match(rWeb.json.body, /Web \(contoureq\.app\/add\) · `Chrome 142 · macOS 15\.3`/);
  assert.match(rWeb.json.body, /slot `160`/);
  const parsedWeb = extractV2Json(rWeb.json.body);
  assert.equal(parsedWeb.usb.hid[0].page, 'FF00');
  assert.equal(parsedWeb.verify.status, 'ok');
});

test('Synaptics CAPE report of an Audiocular D07 (3302:3395, empty bands) is accepted whatever the page switch says', async () => {
  resetEnv();
  const d07 = {
    v: 2,
    src: 'web',
    usb: { vid: '3302', pid: '3395', name: 'Audiocular D07', maker: 'TTGK Technology Co.,Ltd', bcd: '0100', eqControl: 'HID · 61-byte reports', ifaces: [], hid: [] },
    probe: {
      family: 'Synaptics CAPE',
      slot: { index: 0 },
      bandCount: 0,
      frames: [
        { op: 'PRESET', tx: '00 0D 00 5A 01 00 23 2D B3 5A', rx: '00 0D 00 5A 81 00 23 2D B3 5A' + ' 00'.repeat(27) + ' 01 00 00 00 01' },
        { op: 'BAND1', tx: '00 0D 00 DD 01 00 23 2D B3 01', rx: '00 0D 00 DD 81 00 23 2D B3 01' },
      ],
    },
    env: { browser: 'Chrome 142 · macOS 15.3' },
  };
  const r = await call({ body: { report: d07, website: '' } });
  assert.equal(r.status, 200);
  assert.equal(r.json.title, 'Device report: Audiocular D07');
  assert.match(r.json.body, /- \*\*USB ID:\*\* `3302:3395`/);
  assert.match(r.json.body, /- \*\*Chip family:\*\* `Synaptics CAPE`/);
  const parsed = extractV2Json(r.json.body);
  assert.equal(parsed.probe.family, 'Synaptics CAPE');
  assert.equal(parsed.probe.bandCount, 0);
  assert.equal(parsed.probe.frames.length, 2);
});

test('v2 app report: probe.notes (the TestWatch line) stay in the JSON block; a URL, 9 notes or a non-string are rejected', async () => {
  resetEnv();
  const line = 'TestWatch 06CB:1595: first send saved=true, unplug seen=true, card=true';
  const withNotes = (notes) => ({ ...v2App, probe: { ...v2App.probe, notes } });
  const ok = await call({ body: { report: withNotes([line, 'BAND1 answered with an empty band']), website: '' } });
  assert.equal(ok.status, 200);
  assert.deepEqual(extractV2Json(ok.json.body).probe.notes, [line, 'BAND1 answered with an empty band']);
  // a report without notes carries no notes key
  assert.equal('notes' in extractV2Json((await call({ body: { report: v2App, website: '' } })).json.body).probe, false);

  for (const notes of [[line + ' https://example.com'], ['see www.example.com'], Array(9).fill('x'), [''], ['x'.repeat(121)], [42], 'x']) {
    const r = await call({ body: { report: withNotes(notes), website: '' } });
    assert.equal(r.status, 400, JSON.stringify(notes).slice(0, 40));
    assert.equal(r.json.error, 'bad_probe');
  }
  assert.equal((await call({ body: { report: withNotes(Array(8).fill('x')), website: '' } })).status, 200);
});

test('test mode with private contact returns contactPreview without network calls', async () => {
  resetEnv();
  const realFetch = globalThis.fetch;
  let fetchCalled = false;
  globalThis.fetch = async () => { fetchCalled = true; throw new Error('must not call fetch in test mode'); };
  try {
    const r = await call({
      body: {
        report: v2Web,
        credit: 'AudioFan',
        contact: 'tester@example.com',
        website: '',
      },
    });
    assert.equal(fetchCalled, false);
    assert.equal(r.status, 200);
    assert.equal(r.json.test, true);
    assert.equal(r.json.contactSaved, true);
    assert.equal(r.json.contactPreview.repo, 'Chronosauros/contour-dev');
    assert.deepEqual(r.json.contactPreview.labels, ['tester-contact']);
    assert.equal(r.json.contactPreview.title, 'Tester contact · contour#test · FIIO BTR17');
    assert.match(r.json.contactPreview.body, /- Contact: `tester@example\.com`/);
    assert.match(r.json.contactPreview.body, /Delete after release or on request\./);
    assert.equal(r.json.body.includes('tester@example.com'), false);
  } finally {
    globalThis.fetch = realFetch;
  }
});

test('hard PII stripping removes contact, email, serial, serialNumber and profiles at all depths', async () => {
  resetEnv();
  const dirtyReport = {
    ...v2App,
    contact: 'leak-root@example.com',
    email: 'leak-email@example.com',
    serial: 'SN-999999',
    serialNumber: 'SN-888888',
    profiles: [{ name: 'My Secret Harman' }],
    usb: {
      ...v2App.usb,
      serial: 'USB-SERIAL-1234',
      serialNumber: 'USB-SERIAL-5678',
      contact: '@secret_usb',
    },
    probe: {
      ...v2App.probe,
      email: 'probe@example.com',
      profiles: ['p1'],
    },
    env: {
      ...v2App.env,
      serialNumber: 'ANDROID-SN-001',
      contact: 'env-leak@example.com',
    },
  };

  const r = await call({ body: { report: dirtyReport, website: '' } });
  assert.equal(r.status, 200);
  const body = r.json.body;
  for (const forbidden of [
    'leak-root', 'leak-email', 'SN-999999', 'SN-888888', 'My Secret Harman',
    'USB-SERIAL-1234', 'USB-SERIAL-5678', 'secret_usb', 'probe@example.com',
    'ANDROID-SN-001', 'env-leak',
  ]) {
    assert.equal(body.includes(forbidden), false, `public body must not contain ${forbidden}`);
  }
  const machine = extractV2Json(body);
  for (const key of ['contact', 'email', 'serial', 'serialNumber', 'profiles', 'credit']) {
    assert.equal(key in machine, false);
    assert.equal(key in machine.usb, false);
    assert.equal(key in machine.probe, false);
    assert.equal(key in machine.env, false);
  }
});

test('credit validation: sanitization, max length 40, URL rejection', async () => {
  resetEnv();
  const rUrl1 = await call({ body: { report: v2Web, credit: 'check https://spam.example' } });
  assert.equal(rUrl1.status, 400);
  assert.equal(rUrl1.json.error, 'bad_credit');

  const rUrl2 = await call({ body: { report: v2Web, credit: 'visit www.spam.example' } });
  assert.equal(rUrl2.status, 400);
  assert.equal(rUrl2.json.error, 'bad_credit');

  const rLong = await call({ body: { report: v2Web, credit: 'a'.repeat(41) } });
  assert.equal(rLong.status, 400);
  assert.equal(rLong.json.error, 'bad_credit');

  const rClean = await call({ body: { report: v2Web, credit: '  @octo`<b>`cat\u202e  ' } });
  assert.equal(rClean.status, 200);
  assert.match(rClean.json.body, /- \*\*Credit:\*\* `octobcat`/);
  assert.equal('credit' in extractV2Json(rClean.json.body), false);
});

test('live GitHub routing: contact with @ goes ONLY to contour-dev, wrapped in backticks', async () => {
  resetEnv();
  process.env.CONTOUR_REPORT_TOKEN = 'pub-secret-token-111';
  process.env.CONTOUR_CONTACT_TOKEN = 'priv-secret-token-222';

  const realFetch = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({
      url: String(url),
      method: (init && init.method) || 'GET',
      auth: init && init.headers && init.headers.Authorization,
      body: init && init.body ? JSON.parse(init.body) : null,
    });
    if (String(url).includes('/search/issues')) {
      return { ok: true, status: 200, json: async () => ({ items: [] }) };
    }
    if (String(url).includes('/repos/Chronosauros/contour/issues')) {
      return { ok: true, status: 201, json: async () => ({ number: 42, html_url: 'https://github.com/Chronosauros/contour/issues/42' }) };
    }
    if (String(url).includes('/repos/Chronosauros/contour-dev/issues')) {
      return { ok: true, status: 201, json: async () => ({ number: 9, html_url: 'https://github.com/Chronosauros/contour-dev/issues/9' }) };
    }
    throw new Error('unexpected URL: ' + url);
  };

  try {
    const out = await call({
      body: {
        report: v2App,
        credit: 'ChronoTester',
        contact: '  @discord_user`<script>`\r\n  ',
      },
    });
    assert.equal(out.status, 200);
    assert.equal(out.json.url, 'https://github.com/Chronosauros/contour/issues/42');
    assert.equal(out.json.duplicate, false);
    assert.equal(out.json.issueNumber, 42);
    assert.equal(out.json.contactSaved, true);

    const pubPost = calls.find((c) => c.method === 'POST' && c.url.endsWith('/repos/Chronosauros/contour/issues'));
    const privPost = calls.find((c) => c.method === 'POST' && c.url.endsWith('/repos/Chronosauros/contour-dev/issues'));
    assert.ok(pubPost);
    assert.ok(privPost);
    assert.equal(pubPost.auth, 'Bearer pub-secret-token-111');
    assert.equal(privPost.auth, 'Bearer priv-secret-token-222');

    // Public issue has ZERO trace of contact
    assert.equal(pubPost.body.body.includes('discord_user'), false);
    assert.deepEqual(pubPost.body.labels, ['device-report']);

    // Private issue has @ preserved inside backticks, link to contour#42, label tester-contact, retention note
    assert.deepEqual(privPost.body.labels, ['tester-contact']);
    assert.equal(privPost.body.title, 'Tester contact · contour#42 · Truthear KEYX');
    assert.match(privPost.body.body, /https:\/\/github\.com\/Chronosauros\/contour\/issues\/42/);
    assert.match(privPost.body.body, /- USB ID: `3302:4362`/);
    assert.match(privPost.body.body, /- Contact: `@discord_userscript`/);
    assert.match(privPost.body.body, /- Public nick: `ChronoTester`/);
    assert.match(privPost.body.body, /Delete after release or on request\./);
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
});

test('email contact with @ preserved in contour-dev and absent contact makes 0 calls to contour-dev', async () => {
  resetEnv();
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  process.env.CONTOUR_CONTACT_TOKEN = 'priv-token';

  const realFetch = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), method: (init && init.method) || 'GET', body: init && init.body ? JSON.parse(init.body) : null });
    if (String(url).includes('/search/issues')) return { ok: true, status: 200, json: async () => ({ items: [] }) };
    return { ok: true, status: 201, json: async () => ({ number: 15, html_url: 'https://github.com/Chronosauros/contour/issues/15' }) };
  };

  try {
    // 1. No contact -> 0 calls to contour-dev
    const noContact = await call({ body: { report: v2Web } });
    assert.equal(noContact.status, 200);
    assert.equal(calls.some((c) => c.url.includes('contour-dev')), false);
    assert.equal(noContact.json.contactSaved, undefined);

    // 2. Contact that cleans to empty -> 0 calls to contour-dev
    calls.length = 0;
    const emptyAfterClean = await call({ body: { report: v2Web, contact: '  <>``\u200b  ' } });
    assert.equal(emptyAfterClean.status, 200);
    assert.equal(calls.some((c) => c.url.includes('contour-dev')), false);

    // 3. Email contact -> 1 call to contour-dev with user@example.com intact
    calls.length = 0;
    const withEmail = await call({ body: { report: v2Web, contact: 'user.name+dac@example.com' } });
    assert.equal(withEmail.status, 200);
    assert.equal(withEmail.json.contactSaved, true);
    const priv = calls.find((c) => c.url.includes('contour-dev'));
    assert.ok(priv);
    assert.match(priv.body.body, /- Contact: `user\.name\+dac@example\.com`/);

    // 4. Oversize contact (> 120 chars) -> 400 bad_contact
    const tooLong = await call({ body: { report: v2Web, contact: 'u'.repeat(121) } });
    assert.equal(tooLong.status, 400);
    assert.equal(tooLong.json.error, 'bad_contact');
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
});

test('missing CONTOUR_CONTACT_TOKEN or contour-dev failure still returns 200 with public URL and contactSaved: false', async () => {
  resetEnv();
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token-only';

  const realFetch = globalThis.fetch;
  const origErr = console.error;
  const logs = [];
  console.error = (...args) => logs.push(args.join(' '));

  try {
    // Case A: Missing CONTOUR_CONTACT_TOKEN
    let calls = [];
    globalThis.fetch = async (url, init) => {
      calls.push(String(url));
      if (String(url).includes('/search/issues')) return { ok: true, status: 200, json: async () => ({ items: [] }) };
      return { ok: true, status: 201, json: async () => ({ number: 21, html_url: 'https://github.com/Chronosauros/contour/issues/21' }) };
    };
    const rNoToken = await call({ body: { report: v2Web, contact: 'alice@example.com' } });
    assert.equal(rNoToken.status, 200);
    assert.equal(rNoToken.json.url, 'https://github.com/Chronosauros/contour/issues/21');
    assert.equal(rNoToken.json.issueNumber, 21);
    assert.equal(rNoToken.json.contactSaved, false);
    assert.equal(calls.some((u) => u.includes('contour-dev')), false);

    // Case B: CONTOUR_CONTACT_TOKEN set, but contour-dev returns 500
    process.env.CONTOUR_CONTACT_TOKEN = 'priv-token-secret-xyz';
    calls = [];
    globalThis.fetch = async (url) => {
      calls.push(String(url));
      if (String(url).includes('/search/issues')) return { ok: true, status: 200, json: async () => ({ items: [] }) };
      if (String(url).includes('contour-dev')) return { ok: false, status: 500, json: async () => ({ message: 'boom alice@example.com priv-token-secret-xyz' }) };
      return { ok: true, status: 201, json: async () => ({ number: 22, html_url: 'https://github.com/Chronosauros/contour/issues/22' }) };
    };
    const rFail500 = await call({ body: { report: v2Web, contact: 'alice@example.com' } });
    assert.equal(rFail500.status, 200);
    assert.equal(rFail500.json.url, 'https://github.com/Chronosauros/contour/issues/22');
    assert.equal(rFail500.json.issueNumber, 22);
    assert.equal(rFail500.json.contactSaved, false);

    // Case C: contour-dev throws network timeout error
    globalThis.fetch = async (url) => {
      if (String(url).includes('/search/issues')) return { ok: true, status: 200, json: async () => ({ items: [] }) };
      if (String(url).includes('contour-dev')) throw new DOMException('The operation was aborted', 'TimeoutError');
      return { ok: true, status: 201, json: async () => ({ number: 23, html_url: 'https://github.com/Chronosauros/contour/issues/23' }) };
    };
    const rTimeout = await call({ body: { report: v2Web, contact: 'alice@example.com' } });
    assert.equal(rTimeout.status, 200);
    assert.equal(rTimeout.json.url, 'https://github.com/Chronosauros/contour/issues/23');
    assert.equal(rTimeout.json.contactSaved, false);

    // Logs must never leak tokens or contact PII
    for (const line of logs) {
      assert.equal(line.includes('pub-token-only'), false);
      assert.equal(line.includes('priv-token-secret-xyz'), false);
      assert.equal(line.includes('alice@example.com'), false);
    }
  } finally {
    console.error = origErr;
    globalThis.fetch = realFetch;
    resetEnv();
  }
});

test('dedupe by VID:PID + exact USB product name across v1 and v2 (including 31B2:0111 and trailing space)', async () => {
  resetEnv();
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  const realFetch = globalThis.fetch;

  const openIssues = [
    {
      number: 5,
      title: 'Device report: Kiwi Ears-Allegro Mini',
      body: '### Device name\n\n`Kiwi Ears-Allegro Mini`\n\n### VID:PID\n\n`31B2:0111`\n\n### USB product name, exactly as shown\n\n`"Kiwi Ears-Allegro Mini"`\n',
    },
    {
      number: 8,
      title: 'Device report: KT02H20 HIFI Audio',
      body: '### Summary\n\n- **USB product name:** `"KT02H20 HIFI Audio"`\n\n### USB product name, exactly as shown\n\n`"KT02H20 HIFI Audio"`\n',
    },
  ];

  async function submitShared(usbName) {
    const calls = [];
    globalThis.fetch = async (url, init) => {
      calls.push({ url: String(url), method: (init && init.method) || 'GET', body: init && init.body ? JSON.parse(init.body) : null });
      if (String(url).includes('/search/issues')) return { ok: true, status: 200, json: async () => ({ items: openIssues }) };
      if (String(url).includes('/comments')) return { ok: true, status: 201, json: async () => ({ html_url: String(url).replace('api.github.com/repos/', 'github.com/').replace('/comments', '#issuecomment-1') }) };
      return { ok: true, status: 201, json: async () => ({ number: 99, html_url: 'https://github.com/Chronosauros/contour/issues/99' }) };
    };
    const report = {
      ...v2Web,
      usb: { ...v2Web.usb, vid: '31B2', pid: '0111', name: usbName },
      probe: { family: 'KT Micro', frames: [{ op: 'eqSwitch', tx: '24 00 00 00 52 00 00 00 00 00', rx: '24 00 00 00 52 03 00 00 00 00' }] },
      verify: null,
    };
    const res = await call({ body: { report } });
    return { res, calls };
  }

  try {
    // Matches v2 issue #8
    const hit8 = await submitShared('KT02H20 HIFI Audio');
    assert.equal(hit8.res.status, 200);
    assert.equal(hit8.res.json.duplicate, true);
    assert.equal(hit8.res.json.issueNumber, 8);
    const commentPost = hit8.calls.find((c) => c.method === 'POST');
    assert.ok(commentPost.url.endsWith('/issues/8/comments'));
    assert.ok(extractV2Json(commentPost.body.body));

    // Matches v1 issue #5
    const hit5 = await submitShared('Kiwi Ears-Allegro Mini');
    assert.equal(hit5.res.json.duplicate, true);
    assert.equal(hit5.res.json.issueNumber, 5);

    // Different name on 31B2:0111 -> new issue
    const missOther = await submitShared('Kiwi Ears-Allegro PRO');
    assert.equal(missOther.res.json.duplicate, false);
    assert.equal(missOther.res.json.issueNumber, 99);

    // Trailing space in USB name -> distinct USB product name -> new issue
    const missSpace = await submitShared('Kiwi Ears-Allegro Mini ');
    assert.equal(missSpace.res.json.duplicate, false);
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
});

test('XSS and Markdown / JSON fence injection neutralisation', async () => {
  resetEnv();
  const hostile = {
    ...v2App,
    usb: {
      ...v2App.usb,
      name: 'Evil ```\n</details><script>alert(1)</script> @everyone \u202e\u0007 ',
      maker: 'Bad `Maker` <b>bold</b> @admin\r\nline2',
    },
    probe: {
      ...v2App.probe,
      firmware: '1.0`</details>@here',
      slot: { index: 0, label: 'Custom```<img onerror=1>' },
    },
    verify: null,
  };

  const r = await call({ body: { report: hostile, credit: '@evil`<b>`' } });
  assert.equal(r.status, 200);
  const body = r.json.body;
  // Exactly one fenced block (2 triple-backtick occurrences: opening ```json and closing ```)
  assert.equal((body.match(/```/g) || []).length, 2);
  assert.equal(body.includes('<script>'), false);
  assert.equal(body.includes('@everyone'), false);
  assert.equal(body.includes('@admin'), false);
  assert.equal(body.includes('@here'), false);
  assert.equal(body.includes('\u202e'), false);
  assert.equal(body.includes('\u0007'), false);
  // Trailing space on USB name preserved after cleaning control/bidi chars
  assert.match(body, /`"Evil  \/detailsscriptalert\(1\)\/script everyone  "`/);
  // Embedded JSON parses cleanly
  const parsed = extractV2Json(body);
  assert.equal(parsed.v, 2);
});

test('the app\'s REPORT link after a replug passes the page decoder and the API with replugTested, persistedAfterReplug (kept and lost) and the TestWatch line', async () => {
  resetEnv();
  const probeMod = require('../shared/webhid-probe.js');
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
  const links = JSON.parse(fs.readFileSync(path.join(root, 'android', 'core', 'src', 'test', 'resources', 'replug', 'replug-links.json'), 'utf8'));
  assert.equal(links.cases.length, 3);
  for (const c of links.cases) {
    const decoded = await probeMod.decodeFragment(c.link.slice(links.base.length));
    assert.equal(decoded.ok, true, c.name);
    const res = await call({ body: { report: decoded.report, website: '' } });
    assert.equal(res.status, 200, c.name);
    const sent = extractV2Json(res.json.body);
    assert.equal(sent.verify.replugTested, true, c.name);
    assert.equal(sent.verify.persistedAfterReplug, c.persisted, c.name);
    assert.ok(sent.probe.notes.includes(c.note), c.name + ': the TestWatch line stays in probe.notes');
    assert.match(res.json.body, c.persisted ? /persisted after replug/ : /volatile across replug/, c.name);
  }
});

test('v2 schema boundary rejections and webhid-probe.js interoperability', async () => {
  resetEnv();

  // Unknown version v: 3 -> bad_version
  const badVer = await call({ body: { report: { ...v2Web, v: 3 } } });
  assert.equal(badVer.status, 400);
  assert.equal(badVer.json.error, 'bad_version');

  // Bad USB hex -> bad_hex
  assert.equal((await call({ body: { report: { ...v2Web, usb: { ...v2Web.usb, vid: '297g' } } } })).json.error, 'bad_hex');

  // Bad HID -> bad_hid
  assert.equal((await call({ body: { report: { ...v2Web, usb: { ...v2Web.usb, hid: [{ nope: 1 }] } } } })).json.error, 'bad_hid');

  // Preamp out of range (-128..32) -> bad_probe
  assert.equal((await call({ body: { report: { ...v2Web, probe: { ...v2Web.probe, preampDb: 45 } } } })).json.error, 'bad_probe');

  // Unknown verify status -> bad_verify
  assert.equal((await call({ body: { report: { ...v2Web, verify: { ...v2Web.verify, status: 'bogus' } } } })).json.error, 'bad_verify');

  // Interop with docs/shared/webhid-probe.js validateReport
  const probeMod = require('../shared/webhid-probe.js');
  const checked = probeMod.validateReport(v2Web);
  assert.equal(checked.ok, true);
  const res = await call({ body: { report: checked.report } });
  assert.equal(res.status, 200);
  assert.equal(res.json.test, true);
});

test('honeypot, origin allow-list, HTTP method, content-type, 32 KB body limit and rate-limit', async () => {
  resetEnv();

  // Honeypot
  const hp = await call({ body: { report: v2Web, website: 'https://bot.example' } });
  assert.equal(hp.status, 400);
  assert.equal(hp.json.error, 'rejected');

  // Origins
  for (const good of [
    'https://contoureq.app',
    'https://www.contoureq.app',
    'https://contour-lac.vercel.app',
    'https://contour-chronosauros-projects.vercel.app',
    'https://contour-git-wip-device-report-chronosauros-projects.vercel.app',
  ]) {
    const ok = await call({ origin: good, body: { report: v2Web } });
    assert.equal(ok.status, 200, `expected 200 for ${good}`);
  }
  for (const badOrigin of [
    null,
    'http://contoureq.app',
    'https://evil.example',
    'https://evil-chronosauros-projects.vercel.app',
    'https://contour-lac.vercel.app.evil.com',
  ]) {
    const rej = await call({ origin: badOrigin, body: { report: v2Web } });
    assert.equal(rej.status, 403);
    assert.equal(rej.json.error, 'origin');
  }

  // Method & Content-Type & Bad JSON
  assert.equal((await call({ method: 'GET' })).status, 405);
  assert.equal((await call({ type: 'text/plain', body: { report: v2Web } })).status, 415);
  assert.equal((await call({ raw: '{broken' })).status, 400);

  // Payload > 8 KB but < 32 KB succeeds (18 KB v2 payload with descriptors & frames)
  const mediumReport = {
    ...v2App,
    usb: {
      ...v2App.usb,
      hid: Array.from({ length: 8 }, (_, i) => ({ i, desc: '4B '.repeat(500).trim() })),
    },
    probe: {
      ...v2App.probe,
      frames: Array.from({ length: 40 }, (_, i) => ({
        op: `band_${i % 10}`,
        tx: '80 09 00 00 00 00',
        rx: '80 09 18 ' + 'AA '.repeat(30).trim(),
      })),
    },
  };
  const mediumRaw = JSON.stringify({ report: mediumReport });
  assert.ok(Buffer.byteLength(mediumRaw) > 12 * 1024 && Buffer.byteLength(mediumRaw) < 32 * 1024);
  const mediumRes = await call({ raw: mediumRaw });
  assert.equal(mediumRes.status, 200);

  // Payload > 32 KB via Content-Length -> 413 too_large
  const hugeRaw = JSON.stringify({ report: v2Web, pad: 'x'.repeat(33 * 1024) });
  const r413Header = await call({ raw: hugeRaw });
  assert.equal(r413Header.status, 413);
  assert.equal(r413Header.json.error, 'too_large');

  // Payload > 32 KB via streamed chunks with spoofed small Content-Length -> 413 too_large
  const r413Stream = await call({
    chunks: ['{"pad":"', 'x'.repeat(20 * 1024), 'y'.repeat(15 * 1024), '"}'],
    contentLength: 100,
  });
  assert.equal(r413Stream.status, 413);
  assert.equal(r413Stream.json.error, 'too_large');

  // Rate limit: 5/hour per IP, 6th returns 429 with Retry-After, other IP unaffected
  const fixedIp = '203.0.113.240';
  for (let i = 0; i < 5; i += 1) {
    assert.equal((await call({ ip: fixedIp, body: { report: v2Web } })).status, 200);
  }
  const sixth = await call({ ip: fixedIp, body: { report: v2Web } });
  assert.equal(sixth.status, 429);
  assert.equal(sixth.json.error, 'rate');
  assert.equal(sixth.headers['retry-after'], '3600');
  assert.equal((await call({ ip: '203.0.113.241', body: { report: v2Web } })).status, 200);
});
