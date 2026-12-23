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

function makeReq({ method = 'POST', origin = ORIGIN, type = 'application/json', body, raw, chunks, contentLength, ip, url, headers } = {}) {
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
  if (url !== undefined) req.url = url;
  req.headers = { 'x-forwarded-for': ip || nextIp(), ...(headers || {}) };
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

test('v2 POST refuses Audiocular D07 (3302:3395) before preview', async () => {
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
  assert.equal(r.status, 422);
  assert.deepEqual(r.json, {
    error: 'device_rejected',
    reason: 'Audiocular lists the D07 as a model without parametric EQ.',
    issue: 33,
    issueUrl: 'https://github.com/Chronosauros/contour/issues/33',
  });
});

test('v1 POST refuses any name on 06CB:1595 before GitHub', async () => {
  for (const name of ['JCally JM6 Pro', '']) {
    const { res, calls } = await fileWithSearch([], { ...v1App, vid: '06CB', pid: '1595', name });
    assert.deepEqual(calls, []);
    assert.equal(res.status, 422);
    assert.deepEqual(res.json, {
      error: 'device_rejected',
      reason: 'No known app or tool can change the EQ on this CX31993 DAC.',
      issue: 10,
      issueUrl: 'https://github.com/Chronosauros/contour/issues/10',
    });
  }
});

test('lookup returns rejected for the exact cleaned USB name before GitHub', async () => {
  const { res, calls } = await lookupWith([], { usb: '3302:29e3', name: 'USB\tAu\u200bdio' });
  assert.deepEqual(calls, []);
  assert.equal(res.status, 200);
  assert.deepEqual(res.json, {
    match: null,
    rejected: {
      reason: 'This adapter only has media and volume buttons on USB, so there is no way to change its EQ.',
      issue: 46,
      issueUrl: 'https://github.com/Chronosauros/contour/issues/46',
    },
  });
});

test('POST accepts KEYX, 31B2:0111, RETRO NANO and other names on 3302:29E3', async () => {
  resetEnv();
  for (const [vid, pid, name] of [
    ['3302', '4362', 'Truthear KEYX'],
    ['31B2', '0111', 'USB Audio'],
    ['0A12', '4007', 'SnowSky RETRO NANO'],
    ['3302', '29E3', 'USB AUDIO'],
    ['3302', '29E3', 'USB Audio '],
    ['3302', '4362', 'Audiocular D07'],
  ]) {
    const report = { ...v2App, usb: { ...v2App.usb, vid, pid, name } };
    const res = await call({ body: { report } });
    assert.equal(res.status, 200, JSON.stringify([vid, pid, name]));
    assert.equal(res.json.test, true);
  }
});

test('no device record, USB name alias or alternate ID is rejected', async () => {
  resetEnv();
  const dir = fileURLToPath(new URL('../../devices/', import.meta.url));
  const hex = (id) => id.toString(16).padStart(4, '0').toUpperCase();
  for (const file of fs.readdirSync(dir).filter((f) => f.endsWith('.json'))) {
    const { transports } = JSON.parse(fs.readFileSync(path.join(dir, file), 'utf8'));
    const { usb, altIds = [] } = transports.find((t) => t.kind === 'usb-hid');
    for (const id of [usb, ...altIds]) {
      const pair = hex(id.vid) + ':' + hex(id.pid);
      for (const name of [id.productName || 'unknown', ...(id.nameAliases || [])]) {
        const res = await call({ method: 'GET', url: lookupUrl(pair, name), type: null });
        const identity = file + ' ' + pair + ' ' + name;
        assert.equal(res.status, 200, identity);
        assert.deepEqual(res.json, { match: null, test: true }, identity);
      }
    }
  }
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
      user: { login: 'Chronosauros' },
      title: 'Device report: Kiwi Ears-Allegro Mini',
      body: '### Device name\n\n`Kiwi Ears-Allegro Mini`\n\n### VID:PID\n\n`31B2:0111`\n\n### USB product name, exactly as shown\n\n`"Kiwi Ears-Allegro Mini"`\n',
    },
    {
      number: 8,
      user: { login: 'Chronosauros' },
      title: 'Device report: KT02H20 HIFI Audio',
      body: '### Summary\n\n- **USB ID:** `31B2:0111`\n- **USB product name:** `"KT02H20 HIFI Audio"`\n\n### USB product name, exactly as shown\n\n`"KT02H20 HIFI Audio"`\n',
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
  assert.ok(links.cases.length > 0);
  for (const c of links.cases) {
    const decoded = await probeMod.decodeFragment(c.link.slice(links.base.length));
    assert.equal(decoded.ok, true, c.name);
    const res = await call({ body: { report: decoded.report, website: '' } });
    assert.equal(res.status, 200, c.name);
    const sent = extractV2Json(res.json.body);
    assert.equal(sent.verify.replugTested, true, c.name);
    assert.equal(sent.verify.persistedAfterReplug, c.persisted, c.name);
    assert.ok(sent.probe.notes.includes(c.note), c.name + ': the TestWatch line stays in probe.notes');
    if (c.name === 'known-under-test-kept') {
      assert.ok(res.json.body.includes('- **Chip family:** not checked\n'));
      assert.doesNotMatch(res.json.body, /unrecognised chip|chip family unknown/);
    }
    if (decoded.report.replug) {
      // a link with an unplug check: it survives the page decoder and the API unchanged and the body shows it
      // the fixture holds the app's raw numbers (float noise included): the page rounds them, so compare after validation
      if (c.replug) assert.deepEqual(decoded.report.replug, probeMod.validateReport({ ...decoded.report, replug: c.replug }).report.replug, c.name + ': replug survives the page decoder unchanged');
      assert.deepEqual(sent.replug, decoded.report.replug, c.name + ': replug survives the API unchanged');
      assert.equal(sent.replug.kept, c.persisted, c.name + ': persistedAfterReplug is replug.kept');
      const verdict = !sent.replug.after ? 'EQ state unknown after unplugging' : sent.replug.kept ? 'EQ stayed after unplugging' : 'EQ lost after unplugging';
      assert.match(res.json.body, new RegExp('- \\*\\*Unplug check:\\*\\* ' + verdict), c.name);
      assert.doesNotMatch(res.json.body.split('<details>')[0], /persisted after replug|volatile across replug|replug tested/, c.name);
    } else {
      assert.match(res.json.body, c.persisted ? /persisted after replug/ : /volatile across replug/, c.name);
    }
    // the answers of the app (model, makerApp, tone) survive the page decoder and the API (spec 09.12.2026)
    const lines = res.json.body.split('\n');
    const lineOf = (label) => lines.find((l) => l.startsWith('- **' + label + '**')) || null;
    if (c.answers) {
      assert.deepEqual(decoded.report.answers, c.answers, c.name + ': answers survive the page decoder unchanged');
      assert.deepEqual(sent.answers, c.answers, c.name + ': answers survive the API unchanged');
      assert.equal(lineOf('Model (tester):'), c.answers.model ? '- **Model (tester):** `' + c.answers.model + '`' : null, c.name);
      assert.equal(lineOf('Maker app with EQ (tester):'), c.answers.makerApp ? '- **Maker app with EQ (tester):** `' + c.answers.makerApp + '`' : null, c.name);
      const tone = lineOf('Tone check:');
      if (c.answers.tone === 'none') assert.equal(tone, '- **Tone check:** no difference', c.name);
      else if (c.answers.tone) assert.equal(tone, '- **Tone check:** `' + c.answers.tone + ' Hz` clearly quieter', c.name);
      else assert.equal(tone, null, c.name);
    } else {
      assert.equal('answers' in decoded.report, false, c.name);
      assert.equal('answers' in sent, false, c.name);
      assert.equal(lineOf('Model (tester):'), null, c.name);
      assert.equal(lineOf('Maker app with EQ (tester):'), null, c.name);
      assert.equal(lineOf('Tone check:'), null, c.name);
    }
  }
});

test('KT probes keep raw frames and reject impossible gains', async () => {
  resetEnv();
  const { buildReport } = require('../shared/webhid-probe.js');
  for (const [vid, pid, name, bytes, g] of [
    ['31B2', '3016', 'Kiwi Ears S-Link', '30 39 33 35', 1464],
    ['3302', '232D', 'Tangzu HE-ZBSM', '32 36 30 35', 1387.4],
  ]) {
    const frames = [{ op: 'REG_26', tx: '26 00 00 00 52 00 00 00 00 00', rx: '26 00 00 00 52 00 ' + bytes }];
    const probe = { family: 'KT Micro', frames };
    const usb = { vid, pid, name, eqControl: 'HID · 10-byte reports' };
    const report = buildReport({ usb, probe }, { env: v2Web.env });
    const accepted = await call({ body: { report } });
    assert.equal(accepted.status, 200);
    assert.deepEqual(extractV2Json(accepted.json.body).probe, probe);
    report.probe.bands = [{ ...v2Web.probe.bands[0], g }];
    const refused = await call({ body: { report } });
    assert.equal(refused.status, 400);
    assert.deepEqual(refused.json, { error: 'bad_probe', reason: 'probe.bands[0].g must be a number from -1000 to 1000' });
  }
});

test('the trial of KT Micro and FiiO passes the page and the API byte for byte, without a slot or firmware nobody read', async () => {
  resetEnv();
  const { validateReport } = require('../shared/webhid-probe.js');
  const kt = (op, a, b) => `26000000${op}00${a}27000000${op}00${b}`;
  const steps = {
    kt: { before: kt('52', '14002c01', 'c6020000'), test: kt('57', 'f6ffe803', 'e8030000'), back: kt('52', 'f6ffe803', 'e8030000'),
      restore: kt('57', '14002c01', 'c6020000'), restored: kt('52', '14002c01', 'c6020000') },
    fiio: { before: 'bb0b0009150800000001040064003bee', test: 'aa0a000a150800fff603e80064002cee', back: 'bb0b000b150800fff603e80064004dee',
      restore: 'aa0a000c150800000001040064005eee', restored: 'bb0b000d150800000001040064006fee' },
  };
  for (const [family, bytes] of Object.entries(steps)) {
    const unit = 'ab'.repeat(32);
    const trial = { build: 90, ver: '2.0.0', attempt: 'cd'.repeat(16), unit, ...bytes, sendBuild: 90, sendUnit: unit, coldBuild: 90, coldUnit: unit };
    const report = { ...v2App, trial: { ...trial, serial: 'SN123', localUnitKey: 'secret' } };
    const page = validateReport(report);
    assert.equal(page.ok, true, page.reason);
    assert.deepEqual(page.report.trial, trial, family);
    const sent = await call({ body: { report: page.report } });
    assert.equal(sent.status, 200);
    assert.deepEqual(extractV2Json(sent.json.body).trial, trial, family);
    // The three outcomes of the unit check pass. Anything else is dropped and never rejects the report.
    for (const unitCheck of ['same', 'none', 'changed', 'SN123', '', 1, null, ['same']]) {
      const marked = validateReport({ ...v2App, trial: { ...trial, unitCheck } });
      assert.equal(marked.ok, true);
      const expected = ['same', 'none', 'changed'].includes(unitCheck) ? { ...trial, unitCheck } : trial;
      assert.deepEqual(marked.report.trial, expected);
      const direct = await call({ body: { report: { ...v2App, trial: { ...trial, unitCheck } } } });
      assert.equal(direct.status, 200);
      assert.deepEqual(extractV2Json(direct.json.body).trial, expected);
    }
  }
});

test('probe refusals identify the field and range', async () => {
  resetEnv();
  for (const [field, value, range] of [['preampDb', 45, '-128 to 32'], ['preampDb', -129, '-128 to 32'], ['bandCount', 200, '0 to 32']]) {
    const probe = { ...v2Web.probe, [field]: value };
    const refused = await call({ body: { report: { ...v2Web, probe } } });
    assert.equal(refused.status, 400);
    assert.equal(refused.json.error, 'bad_probe');
    assert.ok(refused.json.reason.startsWith('probe.' + field + ' '));
    assert.ok(refused.json.reason.endsWith(range));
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

test('honeypot, origin allow-list, HTTP method, content-type, 256 KB body limit and rate-limit', async () => {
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
  assert.equal((await call({ method: 'PUT' })).status, 405);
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

  // Payload > 256 KB via Content-Length -> 413 too_large
  const hugeRaw = JSON.stringify({ report: v2Web, pad: 'x'.repeat(257 * 1024) });
  const r413Header = await call({ raw: hugeRaw });
  assert.equal(r413Header.status, 413);
  assert.equal(r413Header.json.error, 'too_large');

  // Payload > 256 KB via streamed chunks with spoofed small Content-Length -> 413 too_large
  const r413Stream = await call({
    chunks: ['{"pad":"', 'x'.repeat(245 * 1024), 'y'.repeat(15 * 1024), '"}'],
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

/* ---------- unplug check (replug) of the app's report ---------- */

const REPLUG_FREQ = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];
const replugBands = (gain5 = -1.5) => REPLUG_FREQ.map((f, i) => ({ i, type: 'PEAK', f, g: i === 5 ? gain5 : 0, q: 1.41, enabled: true }));
const replugFull = () => ({
  kept: true,
  sent: { preampDb: -6, bands: replugBands() },
  after: { slot: 3, preampDb: -6, bands: replugBands() },
});
const v2Replug = (replug, envExtra = {}) => ({ ...v2App, env: { ...v2App.env, ...envExtra }, ...(replug === undefined ? {} : { replug }) });
const tableRows = (body) => body.split('\n').filter((l) => /^\| \d+ \|/.test(l));

test('replug: the Summary line, the band table, the Read EQ label, the Safe write test and Source lines of a full unplug check', async () => {
  resetEnv();
  const res = await call({ body: { report: v2Replug(replugFull(), { ver: '1.9.6-test5', channel: 'beta' }), website: '' } });
  assert.equal(res.status, 200);
  const b = res.json.body;
  assert.ok(b.includes('- **Read EQ (before the write test):** 10 bands · preamp `-2 dB` · slot `0 (Custom)`\n'));
  assert.ok(b.includes('- **Safe write test:** `passed` (read-back match, original restored)\n'));
  assert.doesNotMatch(b.split('<details>')[0], /replug/i);
  assert.ok(b.includes('- **Unplug check:** EQ stayed after unplugging · sent: 10 bands, preamp `-6 dB` · after: 10 bands, preamp `-6 dB`, slot `3`\n'));
  assert.ok(b.includes('- **Source:** `Contour 1.9.6-test5 (beta)` · `Google Pixel 9 Pro, Android 16 (SDK 36)`\n'));
  // order: Safe write test, Unplug check, Source
  const labels = b.split('\n').filter((l) => l.startsWith('- **')).map((l) => l.slice(0, l.indexOf(':**') + 3));
  assert.deepEqual(labels, [
    '- **Device:**', '- **USB ID:**', '- **USB product name:**', '- **EQ control:**', '- **Chip family:**',
    '- **Read EQ (before the write test):**', '- **Safe write test:**', '- **Unplug check:**', '- **Source:**',
  ]);
  // the table sits under the Summary, before the USB product name section
  assert.ok(b.includes('### Unplug check\n\n| Band | Sent | After unplugging |\n| --- | --- | --- |\n| 0 | `PEAK 31 Hz 0 dB Q 1.41` | `PEAK 31 Hz 0 dB Q 1.41` |\n'));
  assert.ok(b.includes('| 5 | `PEAK 1000 Hz -1.5 dB Q 1.41` | `PEAK 1000 Hz -1.5 dB Q 1.41` |\n'));
  assert.ok(b.indexOf('### Summary') < b.indexOf('### Unplug check'));
  assert.ok(b.indexOf('### Unplug check') < b.indexOf('### USB product name, exactly as shown'));
  assert.equal(tableRows(b).length, 10);
  // the machine-readable block carries the validated replug and the env.ver
  const parsed = extractV2Json(b);
  assert.deepEqual(parsed.replug, replugFull());
  assert.equal(parsed.env.ver, '1.9.6-test5');
  assert.deepEqual(Object.keys(parsed), ['v', 'src', 'usb', 'probe', 'verify', 'replug', 'env']);
});

test('a silent web replug is unknown', async () => {
  resetEnv();
  const verify = { ...v2Web.verify, replugTested: true, persistedAfterReplug: null };
  const res = await call({ body: { report: { ...v2Web, verify } } });
  assert.equal(res.status, 200);
  assert.deepEqual(extractV2Json(res.json.body).verify, verify);
  assert.match(res.json.body, /replug result unknown/);
  assert.doesNotMatch(res.json.body, /volatile across replug|persisted after replug/);
});

test('replug: kept false, sent null with a note, after null with a note, rows for bands present on one side only', async () => {
  resetEnv();
  const lost = await call({ body: { report: v2Replug({ ...replugFull(), kept: false }), website: '' } });
  assert.match(lost.json.body, /- \*\*Unplug check:\*\* EQ lost after unplugging · sent: 10 bands/);

  const sentNull = await call({ body: { report: v2Replug({ kept: false, sent: null, after: { slot: null, preampDb: null, bands: replugBands() }, note: 'sent: not an EQ Contour can open (band 4 type)' }), website: '' } });
  assert.equal(sentNull.status, 200);
  assert.ok(sentNull.json.body.includes('- **Unplug check:** EQ lost after unplugging · sent: not kept · after: 10 bands · `sent: not an EQ Contour can open (band 4 type)`\n'));
  assert.equal(tableRows(sentNull.json.body)[0], '| 0 | - | `PEAK 31 Hz 0 dB Q 1.41` |');
  assert.equal(extractV2Json(sentNull.json.body).replug.after.slot, null);

  const afterNull = await call({ body: { report: v2Replug({ kept: false, sent: { preampDb: null, bands: replugBands().slice(0, 2) }, after: null, note: 'after: not an EQ Contour can open (band 4 type)' }), website: '' } });
  assert.equal(afterNull.status, 200);
  assert.ok(afterNull.json.body.includes('- **Unplug check:** EQ state unknown after unplugging · sent: 2 bands · after: not read · `after: not an EQ Contour can open (band 4 type)`\n'));
  assert.equal(tableRows(afterNull.json.body)[1], '| 1 | `PEAK 62 Hz 0 dB Q 1.41` | - |');

  // different index sets: one row per index present in either list, ascending
  const shifted = await call({ body: { report: v2Replug({ kept: true, sent: { preampDb: 1.5, bands: [{ i: 2, type: 'PEAK', f: 100, g: 2, q: 1 }] }, after: { preampDb: 1.5, bands: [{ i: 2, type: 'PEAK', f: 100, g: 2, q: 1 }, { i: 0, type: 'LOW_SHELF', f: 80, g: -3, q: 0.7 }] } }), website: '' } });
  assert.ok(shifted.json.body.includes('preamp `+1.5 dB`'));
  assert.deepEqual(tableRows(shifted.json.body), ['| 0 | - | `LOW_SHELF 80 Hz -3 dB Q 0.7` |', '| 2 | `PEAK 100 Hz +2 dB Q 1` | `PEAK 100 Hz +2 dB Q 1` |']);

  // a disabled band is marked (off) after its cell text, on the side where it is off
  const off = await call({ body: { report: v2Replug({ kept: false, sent: { preampDb: 0, bands: [{ i: 0, type: 'PEAK', f: 1000, g: -1.5, q: 1.41, enabled: true }] }, after: { preampDb: 0, bands: [{ i: 0, type: 'PEAK', f: 1000, g: -1.5, q: 1.41, enabled: false }] } }), website: '' } });
  assert.deepEqual(tableRows(off.json.body), ['| 0 | `PEAK 1000 Hz -1.5 dB Q 1.41` | `PEAK 1000 Hz -1.5 dB Q 1.41 (off)` |']);

  // nothing to tabulate: the Summary line only
  const empty = await call({ body: { report: v2Replug({ kept: false, sent: null, after: null }), website: '' } });
  assert.ok(empty.json.body.includes('- **Unplug check:** EQ state unknown after unplugging · sent: not kept · after: not read\n'));
  assert.doesNotMatch(empty.json.body, /### Unplug check/);
});

test('replug: a malformed unplug check is rejected with bad_replug (400)', async () => {
  resetEnv();
  const full = replugFull;
  const oneBand = (b) => ({ ...full(), sent: { preampDb: 0, bands: [{ i: 0, type: 'PEAK', f: 1000, g: 0, q: 1, ...b }] } });
  const cases = {
    'not an object': 'yes',
    'an array': [],
    'kept missing': { sent: null, after: null },
    'kept not boolean': { ...full(), kept: 'true' },
    'sent not an object': { ...full(), sent: 5 },
    'sent without bands': { ...full(), sent: { preampDb: 0 } },
    'more than 32 bands': { ...full(), after: { slot: 1, preampDb: 0, bands: Array.from({ length: 33 }, (_, i) => ({ i: i % 32, type: 'PEAK', f: 1000, g: 0, q: 1 })) } },
    'band index out of range': oneBand({ i: 32 }),
    'band type with a space': oneBand({ type: 'PE AK' }),
    'band gain out of range': oneBand({ g: 1001 }),
    'band enabled not boolean': oneBand({ enabled: 'yes' }),
    'preamp out of range': { ...full(), sent: { preampDb: 129, bands: [] } },
    'preamp not a number': { ...full(), sent: { preampDb: '1', bands: [] } },
    'slot out of range': { ...full(), after: { slot: 256, preampDb: 0, bands: [] } },
    'slot not an integer': { ...full(), after: { slot: 1.5, preampDb: 0, bands: [] } },
    'note with a URL': { ...full(), note: 'see https://example.com' },
    'note empty': { ...full(), note: '' },
    'note too long': { ...full(), note: 'x'.repeat(121) },
    'note not a string': { ...full(), note: 7 },
  };
  for (const [name, replug] of Object.entries(cases)) {
    const res = await call({ body: { report: v2Replug(replug), website: '' } });
    assert.equal(res.status, 400, name);
    assert.equal(res.json.error, 'bad_replug', name);
  }
});

test('replug: whatever else the unplug check holds is dropped, text is cleaned, and a web report carries no unplug check', async () => {
  resetEnv();
  const dirty = replugFull();
  dirty.extra = { x: 1 };
  dirty.sent.slot = 9; // slot belongs to "after" only
  dirty.sent.note = 'nope';
  dirty.sent.bands[0].extra = 'drop me';
  dirty.after.bands[1].profiles = ['private'];
  dirty.note = '@everyone <b>look</b> `code`';
  const res = await call({ body: { report: v2Replug(dirty), website: '' } });
  assert.equal(res.status, 200);
  const expected = replugFull();
  expected.note = 'everyone blook/b code';
  assert.deepEqual(extractV2Json(res.json.body).replug, expected);
  assert.doesNotMatch(res.json.body, /@everyone|drop me|private/);
  assert.ok(res.json.body.includes(' · `everyone blook/b code`\n'));

  const web = await call({ body: { report: { ...v2Web, replug: replugFull() }, website: '' } });
  assert.equal(web.status, 200);
  assert.equal('replug' in extractV2Json(web.json.body), false);
  assert.doesNotMatch(web.json.body, /Unplug check/);
});

// The GitHub search answer and the comment POST of a duplicate report.
async function commentOf(report) {
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  const realFetch = globalThis.fetch;
  let comment = null;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('/search/issues')) {
      return { ok: true, status: 200, json: async () => ({ items: [dupItem(7, 'Truthear KEYX')] }) };
    }
    comment = JSON.parse(init.body).body;
    return { ok: true, status: 201, json: async () => ({ html_url: 'https://github.com/Chronosauros/contour/issues/7#issuecomment-1' }) };
  };
  try {
    const res = await call({ body: { report, credit: 'TesterNick' } });
    assert.equal(res.status, 200);
    assert.equal(res.json.duplicate, true);
    return comment;
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
}

test('replug: the comment of a duplicate carries the same Summary line and table', async () => {
  resetEnv();
  const comment = await commentOf(v2Replug(replugFull(), { ver: '1.9.6-test5' }));
  assert.ok(comment.includes('- **Unplug check:** EQ stayed after unplugging · sent: 10 bands, preamp `-6 dB` · after: 10 bands, preamp `-6 dB`, slot `3`\n'));
  assert.ok(comment.includes('### Unplug check\n\n| Band | Sent | After unplugging |\n'));
  assert.ok(comment.includes('- **Read EQ (before the write test):**'));
  assert.ok(comment.indexOf('### Unplug check') < comment.indexOf('<details>'));
});

// The text of a report of an older app (no replug) is pinned: it was produced by the code before replug existed, and stays byte for byte.
const OLD_APP_REPORT = {
  "v": 2,
  "src": "app",
  "usb": {
    "vid": "3302",
    "pid": "4362",
    "name": "Truthear KEYX",
    "maker": "Truthear Co.",
    "bcd": "0100",
    "eqControl": "HID · 64-byte reports"
  },
  "probe": {
    "family": "WalkPlay",
    "firmware": "0.2",
    "slot": {
      "index": 0,
      "label": "Custom"
    },
    "preampDb": -2,
    "bandCount": 2,
    "bands": [
      {
        "i": 0,
        "type": "PEAK",
        "f": 1000,
        "g": -1.5,
        "q": 0.71,
        "enabled": true
      },
      {
        "i": 1,
        "type": "LOW_SHELF",
        "f": 80,
        "g": 3,
        "q": 0.7
      }
    ],
    "frames": [
      {
        "op": "slot",
        "tx": "80 09 00",
        "rx": "80 09 00 00"
      }
    ]
  },
  "verify": {
    "status": "passed",
    "testBand": {
      "i": 0,
      "type": "PEAK",
      "f": 1000,
      "g": -1,
      "q": 1
    },
    "readbackMatch": true,
    "replugTested": true,
    "persistedAfterReplug": true,
    "restoredMatch": true
  },
  "env": {
    "phone": "Google Pixel 9 Pro",
    "android": "16",
    "sdk": 36,
    "app": "1.9.5",
    "channel": "release"
  }
};
const OLD_APP_ISSUE_BODY = "### Summary\n\n- **Device:** `Truthear KEYX` (`Truthear Co.`)\n- **USB ID:** `3302:4362` · bcdDevice `0100`\n- **USB product name:** `\"Truthear KEYX\"`\n- **EQ control:** `HID · 64-byte reports`\n- **Chip family:** `WalkPlay` · firmware `0.2`\n- **Read EQ:** 2 bands · preamp `-2 dB` · slot `0 (Custom)`\n- **Safe write test:** `passed` (read-back match, persisted after replug, original restored)\n- **Source:** `Contour 1.9.5 (release)` · `Google Pixel 9 Pro, Android 16 (SDK 36)`\n- **Credit:** `TesterNick`\n\n### USB product name, exactly as shown\n\n`\"Truthear KEYX\"`\n\n<details><summary>Machine-readable report (v2)</summary>\n\n```json\n{\n  \"v\": 2,\n  \"src\": \"app\",\n  \"usb\": {\n    \"vid\": \"3302\",\n    \"pid\": \"4362\",\n    \"name\": \"Truthear KEYX\",\n    \"maker\": \"Truthear Co.\",\n    \"bcd\": \"0100\",\n    \"eqControl\": \"HID · 64-byte reports\"\n  },\n  \"probe\": {\n    \"family\": \"WalkPlay\",\n    \"firmware\": \"0.2\",\n    \"slot\": {\n      \"index\": 0,\n      \"label\": \"Custom\"\n    },\n    \"preampDb\": -2,\n    \"bandCount\": 2,\n    \"bands\": [\n      {\n        \"i\": 0,\n        \"type\": \"PEAK\",\n        \"f\": 1000,\n        \"g\": -1.5,\n        \"q\": 0.71,\n        \"enabled\": true\n      },\n      {\n        \"i\": 1,\n        \"type\": \"LOW_SHELF\",\n        \"f\": 80,\n        \"g\": 3,\n        \"q\": 0.7\n      }\n    ],\n    \"frames\": [\n      {\n        \"op\": \"slot\",\n        \"tx\": \"80 09 00\",\n        \"rx\": \"80 09 00 00\"\n      }\n    ]\n  },\n  \"verify\": {\n    \"status\": \"passed\",\n    \"testBand\": {\n      \"i\": 0,\n      \"type\": \"PEAK\",\n      \"f\": 1000,\n      \"g\": -1,\n      \"q\": 1\n    },\n    \"readbackMatch\": true,\n    \"replugTested\": true,\n    \"persistedAfterReplug\": true,\n    \"restoredMatch\": true\n  },\n  \"env\": {\n    \"phone\": \"Google Pixel 9 Pro\",\n    \"android\": \"16\",\n    \"sdk\": 36,\n    \"app\": \"1.9.5\",\n    \"channel\": \"release\"\n  }\n}\n```\n\n</details>\n";
const OLD_APP_COMMENT = "Another report of this DAC, sent from Contour:\n\n### Summary\n\n- **Device:** `Truthear KEYX` (`Truthear Co.`)\n- **USB ID:** `3302:4362` · bcdDevice `0100`\n- **USB product name:** `\"Truthear KEYX\"`\n- **EQ control:** `HID · 64-byte reports`\n- **Chip family:** `WalkPlay` · firmware `0.2`\n- **Read EQ:** 2 bands · preamp `-2 dB` · slot `0 (Custom)`\n- **Safe write test:** `passed` (read-back match, persisted after replug, original restored)\n- **Source:** `Contour 1.9.5 (release)` · `Google Pixel 9 Pro, Android 16 (SDK 36)`\n- **Credit:** `TesterNick`\n\n<details><summary>Machine-readable report (v2)</summary>\n\n```json\n{\n  \"v\": 2,\n  \"src\": \"app\",\n  \"usb\": {\n    \"vid\": \"3302\",\n    \"pid\": \"4362\",\n    \"name\": \"Truthear KEYX\",\n    \"maker\": \"Truthear Co.\",\n    \"bcd\": \"0100\",\n    \"eqControl\": \"HID · 64-byte reports\"\n  },\n  \"probe\": {\n    \"family\": \"WalkPlay\",\n    \"firmware\": \"0.2\",\n    \"slot\": {\n      \"index\": 0,\n      \"label\": \"Custom\"\n    },\n    \"preampDb\": -2,\n    \"bandCount\": 2,\n    \"bands\": [\n      {\n        \"i\": 0,\n        \"type\": \"PEAK\",\n        \"f\": 1000,\n        \"g\": -1.5,\n        \"q\": 0.71,\n        \"enabled\": true\n      },\n      {\n        \"i\": 1,\n        \"type\": \"LOW_SHELF\",\n        \"f\": 80,\n        \"g\": 3,\n        \"q\": 0.7\n      }\n    ],\n    \"frames\": [\n      {\n        \"op\": \"slot\",\n        \"tx\": \"80 09 00\",\n        \"rx\": \"80 09 00 00\"\n      }\n    ]\n  },\n  \"verify\": {\n    \"status\": \"passed\",\n    \"testBand\": {\n      \"i\": 0,\n      \"type\": \"PEAK\",\n      \"f\": 1000,\n      \"g\": -1,\n      \"q\": 1\n    },\n    \"readbackMatch\": true,\n    \"replugTested\": true,\n    \"persistedAfterReplug\": true,\n    \"restoredMatch\": true\n  },\n  \"env\": {\n    \"phone\": \"Google Pixel 9 Pro\",\n    \"android\": \"16\",\n    \"sdk\": 36,\n    \"app\": \"1.9.5\",\n    \"channel\": \"release\"\n  }\n}\n```\n\n</details>\n";

test('replug: a report without an unplug check (stable 1.9.5) gives byte for byte the old issue body and the old comment', async () => {
  resetEnv();
  const res = await call({ body: { report: OLD_APP_REPORT, credit: 'TesterNick' } });
  assert.equal(res.status, 200);
  assert.equal(res.json.body, OLD_APP_ISSUE_BODY);
  assert.equal(await commentOf(OLD_APP_REPORT), OLD_APP_COMMENT);
});

test('refused requests log one console.warn line with the error code, the status and only src, VID:PID, app version and channel', async () => {
  resetEnv();
  const realWarn = console.warn;
  const lines = [];
  console.warn = (...a) => { lines.push(a.join(' ')); };
  try {
    // v2 report with a malformed probe: the line of the coordinator's example
    const badProbe = v2Replug(replugFull(), { ver: '1.9.6-test5', channel: 'beta' });
    badProbe.usb = { ...badProbe.usb, vid: '3302', pid: '43EF', name: 'Secret Name', maker: 'Secret Maker' };
    badProbe.probe = { ...badProbe.probe, family: 5 };
    const r1 = await call({ body: { report: badProbe, contact: 'me@example.com', credit: 'Nick' } });
    assert.equal(r1.status, 400);
    assert.deepEqual(lines, ['device-report: refused 400 bad_probe app 3302:43EF 1.9.6-test5 beta']);

    // bad_replug, ver absent: app version is used
    lines.length = 0;
    const r2 = await call({ body: { report: v2Replug({ kept: 'x' }) } });
    assert.equal(r2.json.error, 'bad_replug');
    assert.deepEqual(lines, ['device-report: refused 400 bad_replug app 3302:4362 1.9.0 release']);

    // web report and a v1 report
    lines.length = 0;
    await call({ body: { report: { ...v2Web, probe: { ...v2Web.probe, family: '' } } } });
    await call({ body: { report: { ...v1App, eq: '' } } });
    assert.deepEqual(lines, ['device-report: refused 400 bad_probe web 2972:0088 - -', 'device-report: refused 400 bad_eq app 3302:4362 1.8.4 release']);

    // hostile values are never echoed
    lines.length = 0;
    await call({ body: { report: { v: 2, src: 'app', usb: { vid: 'zz\nINJECT', pid: '1' }, probe: {}, env: { app: 'x y\nz', ver: '9', channel: 'evil' } } } });
    assert.equal(lines.length, 1);
    assert.doesNotMatch(lines[0], /INJECT|evil|\n/);

    // refusals before the body is read, unparsable body, other 4xx
    lines.length = 0;
    await call({ method: 'PUT' });
    await call({ origin: 'https://evil.example' });
    await call({ type: 'text/plain' });
    await call({ raw: '{nope' });
    await call({ body: { report: v2App, website: 'bot' } });
    await call({ body: { report: v2App, credit: 'http://x.example' } });
    assert.deepEqual(lines, [
      'device-report: refused 405 method',
      'device-report: refused 403 origin',
      'device-report: refused 415 type',
      'device-report: refused 400 bad_json',
      'device-report: refused 400 rejected app 3302:4362 1.9.0 release',
      'device-report: refused 400 bad_credit app 3302:4362 1.9.0 release',
    ]);

    // too large and the rate limit
    lines.length = 0;
    const big = await call({ raw: 'x'.repeat(256 * 1024 + 1) });
    assert.equal(big.status, 413);
    const ip = '198.19.0.1';
    for (let i = 0; i < 5; i++) await call({ body: { report: v2App }, ip });
    lines.length = 0;
    const limited = await call({ body: { report: v2App }, ip });
    assert.equal(limited.status, 429);
    assert.deepEqual(lines, ['device-report: refused 429 rate']);

    // accepted requests and 5xx do not log a refusal
    lines.length = 0;
    const ok = await call({ body: { report: v2App } });
    assert.equal(ok.status, 200);
    assert.deepEqual(lines, []);
    for (const l of lines) assert.doesNotMatch(l, /Secret|example\.com|Nick|198\./);
  } finally {
    console.warn = realWarn;
  }
});

/* ============================================================================================================== */
/* Reporting stage 2: tester answers, duplicates (open and closed), reports without a read, the GET lookup          */
/* ============================================================================================================== */

const summaryLabels = (body) => body.split('\n').filter((l) => l.startsWith('- **')).map((l) => l.slice(0, l.indexOf(':**') + 3));

test('answers: good values are kept, cleaned and shown in the JSON block; a bad answer is dropped and never rejects the report', async () => {
  resetEnv();
  const send = async (answers) => call({ body: { report: { ...v2App, answers } } });

  const good = await send({ model: '  JCally   JM6\tPro  ', makerApp: 'FiiO Control', tone: '1000' });
  assert.equal(good.status, 200);
  assert.deepEqual(extractV2Json(good.json.body).answers, { model: 'JCally JM6 Pro', makerApp: 'FiiO Control', tone: '1000' });

  // too long: cut to 80 characters
  const long = await send({ model: 'x'.repeat(200) });
  assert.equal(extractV2Json(long.json.body).answers.model, 'x'.repeat(80));

  // a link inside is removed, the rest stays; a string that was only a link is dropped
  const link = await send({ model: 'Moondrop https://evil.example/x Dawn', makerApp: 'www.example.com' });
  assert.equal(link.status, 200);
  assert.deepEqual(extractV2Json(link.json.body).answers, { model: 'Moondrop Dawn' });
  const hidden = await send({ model: 'a ww​w.example.com b' });
  assert.deepEqual(extractV2Json(hidden.json.body).answers, { model: 'a b' });

  // backticks, < >, @, control, zero-width and bidi characters are lost
  const dirty = await send({ model: 'A`B<script>C\u0007D‮E@F' });
  assert.deepEqual(extractV2Json(dirty.json.body).answers, { model: 'ABscriptCDEF' });

  // a bad tone is dropped, the other answers stay; unknown keys inside are dropped; contact and credit inside never survive
  const mixed = await send({ model: 'Box', tone: '750', note: 'x', contact: 'me@example.com', credit: 'Nick' });
  assert.equal(mixed.status, 200);
  assert.deepEqual(extractV2Json(mixed.json.body).answers, { model: 'Box' });
  assert.doesNotMatch(mixed.json.body, /me@example|Nick/);
  assert.equal((await send({ tone: 1000 })).json.body.includes('"answers"'), false, 'a number is not a tone');

  // empty answers = absent; not an object = absent; "none" is a tone
  for (const empty of [{}, { model: '   ', makerApp: '`' }, 'text', [], null, 5]) {
    const r = await send(empty);
    assert.equal(r.status, 200);
    assert.equal('answers' in extractV2Json(r.json.body), false, JSON.stringify(empty));
  }
  assert.deepEqual(extractV2Json((await send({ tone: 'none' })).json.body).answers, { tone: 'none' });
});

test('answers: lines in the issue and in the comment, after the Unplug check and before Source, in order', async () => {
  resetEnv();
  const report = { ...v2Replug(replugFull(), { ver: '1.9.6-test6', channel: 'beta' }), answers: { model: 'JCally JM6 Pro', makerApp: 'FiiO Control', tone: '1000' } };
  const issue = (await call({ body: { report } })).json.body;
  assert.ok(issue.includes('- **Model (tester):** `JCally JM6 Pro`\n- **Maker app with EQ (tester):** `FiiO Control`\n- **Tone check:** `1000 Hz` clearly quieter\n- **Source:**'));
  assert.deepEqual(summaryLabels(issue).slice(-5), ['- **Unplug check:**', '- **Model (tester):**', '- **Maker app with EQ (tester):**', '- **Tone check:**', '- **Source:**']);
  const comment = await commentOf(report);
  assert.ok(comment.includes('- **Model (tester):** `JCally JM6 Pro`\n- **Maker app with EQ (tester):** `FiiO Control`\n- **Tone check:** `1000 Hz` clearly quieter\n- **Source:**'));

  for (const tone of ['500', '2000']) {
    const b = (await call({ body: { report: { ...v2App, answers: { tone } } } })).json.body;
    assert.ok(b.includes('- **Tone check:** `' + tone + ' Hz` clearly quieter\n'), tone);
    assert.equal(b.includes('Model (tester)'), false);
  }
  const none = (await call({ body: { report: { ...v2App, answers: { tone: 'none' } } } })).json.body;
  assert.ok(none.includes('- **Tone check:** no difference\n'));
});

// a v2 report of a DAC Contour could not read: no bands
const noRead = (over = {}) => ({
  ...v2App,
  usb: { ...v2App.usb, ...(over.usb || {}) },
  probe: { family: 'none', frames: [], ...(over.probe || {}) },
  verify: undefined,
  ...(over.top || {}),
});
const whyLine = (body) => (body.split('\n').find((l) => l.startsWith('- **Why not read:**')) || null);

test('why not read: unknown chip, buttons only, no answer, web - each reason on the issue, in the right place', async () => {
  resetEnv();
  const issue = async (report) => (await call({ body: { report } })).json.body;

  const unknownApp = await issue(noRead({ usb: { eqControl: 'HID · 64-byte reports' } }));
  assert.equal(whyLine(unknownApp), '- **Why not read:** chip family unknown. Next: maker app or tool (ask the tester).');
  assert.ok(unknownApp.includes('- **Read EQ:** not read\n'));
  const unknownAnswered = await issue(noRead({ top: { answers: { makerApp: 'FiiO Control' } } }));
  assert.equal(whyLine(unknownAnswered), "- **Why not read:** chip family unknown. Next: maker app or tool (tester's answer above).");
  // the line comes after the answer lines and before Source
  assert.deepEqual(summaryLabels(unknownAnswered).slice(-3), ['- **Maker app with EQ (tester):**', '- **Why not read:**', '- **Source:**']);
  assert.equal(whyLine(await issue(noRead({ usb: { eqControl: 'HID' } }))), whyLine(unknownApp));

  assert.equal(whyLine(await issue(noRead({ usb: { eqControl: 'Buttons only' } }))),
    '- **Why not read:** playback buttons only, no EQ interface. Next: close as not planned unless a maker app shows EQ.');
  // no HID interface at all (09.12.2026): the line, with the tester's answer or the ask
  assert.equal(whyLine(await issue(noRead({ usb: { eqControl: 'No HID interface' } }))),
    '- **Why not read:** no HID interface. Next: close as not planned unless a maker app shows EQ (ask the tester).');
  const nohidAnswered = await issue(noRead({ usb: { eqControl: 'No HID interface' }, top: { answers: { makerApp: 'FiiO Control' } } }));
  assert.equal(whyLine(nohidAnswered), "- **Why not read:** no HID interface. Next: close as not planned unless a maker app shows EQ (tester's answer above).");
  assert.deepEqual(summaryLabels(nohidAnswered).slice(-3), ['- **Maker app with EQ (tester):**', '- **Why not read:**', '- **Source:**']);
  // not for a known family, a computer report, a read, a unplug check or a chip check that never ran
  assert.equal(whyLine(await issue(noRead({ usb: { eqControl: 'No HID interface' }, probe: { family: 'WalkPlay' } }))),
    '- **Why not read:** WalkPlay shape, no answer. Next: a second report with headphones plugged in.');
  assert.equal(whyLine(await issue(noRead({ usb: { eqControl: 'No HID interface' }, probe: { bandCount: 3 } }))), null);
  assert.equal(whyLine(await issue(noRead({ usb: { eqControl: 'No HID interface' }, probe: { notes: ['chip check not run in the app'] } }))), null);

  assert.equal(whyLine(await issue(noRead({ probe: { family: 'WalkPlay' } }))),
    '- **Why not read:** WalkPlay shape, no answer. Next: a second report with headphones plugged in.');
  // a known family with bands is a read: no line at all
  assert.equal(whyLine(await issue(v2App)), null);
  assert.equal(whyLine(await issue(noRead({ probe: { family: 'WalkPlay', bandCount: 10 } }))), null);

  // computer reports
  const web = (probe, usb) => ({ ...v2Web, usb: { ...v2Web.usb, ...(usb || {}) }, probe: { frames: [], ...probe }, verify: undefined });
  assert.equal(whyLine(await issue(web({ family: 'none' }))), '- **Why not read:** chip family unknown. Next: maker app or tool (ask the tester).');
  assert.equal(whyLine(await issue(web({ family: 'none' }, { hid: [{ page: '000C', usage: '0001', reports: [{ kind: 'in', id: 0, bytes: 3, pages: ['000C'] }] }] }))),
    '- **Why not read:** playback buttons only, no EQ interface. Next: close as not planned unless a maker app shows EQ.');
  // a vendor page next to the media keys is not "buttons only"
  assert.equal(whyLine(await issue(web({ family: 'none' }, { hid: [{ page: '000C', usage: '0001', reports: [{ kind: 'in', id: 0, bytes: 3 }] }, { page: 'FF00', usage: '0001', reports: [{ kind: 'in', id: 1, bytes: 64 }] }] }))),
    '- **Why not read:** chip family unknown. Next: maker app or tool (ask the tester).');
  assert.equal(whyLine(await issue(web({ family: 'KT Micro' }))), '- **Why not read:** web only (no answer over WebHID). Next: a report from the Android app.');
  assert.equal(whyLine(await issue(web({ family: 'Moondrop gen 1', notes: ['moondrop-gen1-control-pipe'] }))),
    '- **Why not read:** web only (Moondrop first-generation chip, control pipe only). Next: a report from the Android app.');
  assert.equal(whyLine(await issue(web({ family: 'FiiO', bandCount: 5 }))), null);

  // the comment of a duplicate carries it too
  const comment = await commentOf(noRead({ usb: { eqControl: 'Buttons only' } }));
  assert.ok(comment.includes('- **Why not read:** playback buttons only'));
});

// ---- "No HID interface": the thank-you comment and the automatic close (owner's decision 09.12.2026) ----

const NOHID_COMMENT = "Thanks for the report! Unfortunately this DAC gives Contour no way to change its EQ: it has no control interface for it on USB, so we couldn't add it even with one here on the desk. If the maker updates its firmware and adds EQ on their side, we will come back to this report. Closing it as not planned until then.";
const nohidReport = (answers) => noRead({ usb: { eqControl: 'No HID interface' }, ...(answers ? { top: { answers } } : {}) });

// live mode with a mocked GitHub: the order of the calls, bodies and the answer of the function
async function fileLive(report, { items = [], contact, fail = {}, number = 77 } = {}) {
  resetEnv();
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  if (contact) process.env.CONTOUR_CONTACT_TOKEN = 'priv-token';
  const realFetch = globalThis.fetch;
  const origErr = console.error;
  const logs = [];
  console.error = (...a) => logs.push(a.join(' '));
  const calls = [];
  globalThis.fetch = async (url, init) => {
    const method = (init && init.method) || 'GET';
    const u = String(url).replace('https://api.github.com', '');
    calls.push({ method, url: u, body: init && init.body ? JSON.parse(init.body) : null });
    const key = method + ' ' + u.replace(/\/\d+/, '/N').replace(/\?.*/, '');
    if (fail[key] === 'throw') throw new DOMException('The operation was aborted', 'TimeoutError');
    if (fail[key]) return { ok: false, status: fail[key], json: async () => ({ message: 'boom pub-token priv-token' }) };
    if (u.includes('/search/issues')) return { ok: true, status: 200, json: async () => ({ items }) };
    if (u.includes('/comments')) return { ok: true, status: 201, json: async () => ({ html_url: 'https://github.com' + u.replace('/comments', '') + '#issuecomment-1' }) };
    if (method === 'PATCH') return { ok: true, status: 200, json: async () => ({ number }) };
    if (u.includes('contour-dev')) return { ok: true, status: 201, json: async () => ({ number: 5, html_url: 'https://github.com/Chronosauros/contour-dev/issues/5' }) };
    return { ok: true, status: 201, json: async () => ({ number, html_url: 'https://github.com/Chronosauros/contour/issues/' + number }) };
  };
  try {
    const res = await call({ body: { report, ...(contact ? { contact } : {}) } });
    return { res, calls: calls.filter((c) => !c.url.includes('/search/')), logs };
  } finally {
    console.error = origErr;
    globalThis.fetch = realFetch;
    resetEnv();
  }
}
const steps = (calls) => calls.map((c) => c.method + ' ' + c.url);

test('no HID interface: a new issue gets the thank-you comment and is closed as not planned, after the contact was saved', async () => {
  const { res, calls } = await fileLive(nohidReport(), { contact: 'tester@example.com' });
  assert.equal(res.status, 200);
  assert.deepEqual(steps(calls), [
    'POST /repos/Chronosauros/contour/issues',
    'POST /repos/Chronosauros/contour-dev/issues',
    'POST /repos/Chronosauros/contour/issues/77/comments',
    'PATCH /repos/Chronosauros/contour/issues/77',
  ]);
  assert.deepEqual(calls[2].body, { body: NOHID_COMMENT });
  assert.deepEqual(calls[3].body, { state: 'closed', state_reason: 'not_planned' });
  assert.match(calls[0].body.body, /- \*\*Why not read:\*\* no HID interface\. Next: close as not planned unless a maker app shows EQ \(ask the tester\)\./);
  // the answer the page reads is the same as for any new issue: no new field
  assert.deepEqual(res.json, { url: 'https://github.com/Chronosauros/contour/issues/77', duplicate: false, issueNumber: 77, contactSaved: true });
});

test('no HID interface: without a contact the same comment and close follow the new issue', async () => {
  const { res, calls } = await fileLive(nohidReport());
  assert.equal(res.status, 200);
  assert.deepEqual(steps(calls), ['POST /repos/Chronosauros/contour/issues', 'POST /repos/Chronosauros/contour/issues/77/comments', 'PATCH /repos/Chronosauros/contour/issues/77']);
  assert.deepEqual(res.json, { url: 'https://github.com/Chronosauros/contour/issues/77', duplicate: false, issueNumber: 77 });
});

test('no HID interface: with the tester\'s maker app answer, an old comment-on-existing path, another reason or a v1 report, nothing is closed', async () => {
  const answered = await fileLive(nohidReport({ makerApp: 'FiiO Control' }), { contact: 'tester@example.com' });
  assert.deepEqual(steps(answered.calls), ['POST /repos/Chronosauros/contour/issues', 'POST /repos/Chronosauros/contour-dev/issues']);
  // only a model name or a tone check is no maker app: still closed
  const modelOnly = await fileLive(nohidReport({ model: 'Box', tone: 'none' }));
  assert.ok(steps(modelOnly.calls).includes('PATCH /repos/Chronosauros/contour/issues/77'));

  // an existing issue of this DAC (open or closed): only the report comment, never the thank-you, never a PATCH
  const existing = dupItem(30, 'Truthear KEYX', { state: 'closed', state_reason: 'not_planned' });
  const dup = await fileLive(nohidReport(), { items: [existing] });
  assert.equal(dup.res.json.duplicate, true);
  assert.deepEqual(steps(dup.calls), ['POST /repos/Chronosauros/contour/issues/30/comments']);
  assert.ok(dup.calls[0].body.body.startsWith('Another report of this DAC'));

  // other reasons and a read
  for (const r of [noRead({ usb: { eqControl: 'HID · 64-byte reports' } }), noRead({ usb: { eqControl: 'Buttons only' } }), noRead({ probe: { family: 'WalkPlay' } }), v2App]) {
    const other = await fileLive(r);
    assert.deepEqual(steps(other.calls), ['POST /repos/Chronosauros/contour/issues'], JSON.stringify(r.usb));
  }
  // a computer report of "No HID interface" is an unknown chip of the web, not this reason
  const web = await fileLive({ ...v2Web, usb: { ...v2Web.usb, eqControl: 'No HID interface' }, probe: { family: 'none', frames: [] }, verify: undefined });
  assert.deepEqual(steps(web.calls), ['POST /repos/Chronosauros/contour/issues']);
  // a v1 report
  const v1 = await fileLive(v1App);
  assert.deepEqual(steps(v1.calls), ['POST /repos/Chronosauros/contour/issues']);
});

test('no HID interface: a failed comment or close never fails the report, is logged, and leaks no token or address', async () => {
  const cases = [
    ['comment 500', { 'POST /repos/Chronosauros/contour/issues/N/comments': 500 }, 3],
    ['comment timeout', { 'POST /repos/Chronosauros/contour/issues/N/comments': 'throw' }, 3],
    ['close 422', { 'PATCH /repos/Chronosauros/contour/issues/N': 422 }, 4],
    ['close timeout', { 'PATCH /repos/Chronosauros/contour/issues/N': 'throw' }, 4],
  ];
  for (const [name, fail, n] of cases) {
    const { res, calls, logs } = await fileLive(nohidReport(), { contact: 'tester@example.com', fail });
    assert.equal(res.status, 200, name);
    assert.deepEqual(res.json, { url: 'https://github.com/Chronosauros/contour/issues/77', duplicate: false, issueNumber: 77, contactSaved: true }, name);
    // a failed comment leaves the issue open (a close without the explanation would tell the tester nothing); a failed close leaves it open too
    assert.equal(calls.length, n, name + ': ' + steps(calls).join(' | '));
    assert.equal(calls.some((c) => c.method === 'PATCH'), n === 4, name);
    assert.ok(logs.length > 0, name + ': logged');
    for (const line of logs) {
      assert.equal(line.includes('pub-token') || line.includes('priv-token') || line.includes('tester@example.com'), false, name + ': ' + line);
    }
  }
});

test('no HID interface, test mode (no token): the answer says what would be posted and nothing leaves', async () => {
  resetEnv();
  const realFetch = globalThis.fetch;
  let fetched = 0;
  globalThis.fetch = async () => { fetched++; throw new Error('no network in test mode'); };
  try {
    const res = await call({ body: { report: nohidReport() } });
    assert.equal(res.status, 200);
    assert.equal(res.json.test, true);
    assert.deepEqual(res.json.closePreview, { comment: NOHID_COMMENT, state: 'closed', state_reason: 'not_planned' });
    assert.match(res.json.body, /- \*\*Why not read:\*\* no HID interface\./);
    const answered = await call({ body: { report: nohidReport({ makerApp: 'FiiO Control' }) } });
    assert.equal('closePreview' in answered.json, false);
    const other = await call({ body: { report: v2App } });
    assert.equal('closePreview' in other.json, false);
    assert.equal(fetched, 0);
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
});

// ---- duplicates: open and closed ----

const dupItem = (number, name, extra = {}) => ({
  number,
  user: { login: 'Chronosauros' },
  title: 'Device report: ' + name,
  state: 'open',
  body: '### Summary\n\n- **USB ID:** `3302:4362`\n- **USB product name:** `"' + name + '"`\n\n### USB product name, exactly as shown\n\n`"' + name + '"`\n',
  ...extra,
});

function searchPage(url, items) {
  const page = Number(new URL(url).searchParams.get('page') || 1);
  return { total_count: items.length, items: items.slice((page - 1) * 30, page * 30) };
}

async function fileWithSearch(items, report = v2App) {
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  const realFetch = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), method: (init && init.method) || 'GET', body: init && init.body ? JSON.parse(init.body) : null });
    if (String(url).includes('/search/issues')) return { ok: true, status: 200, json: async () => searchPage(url, items) };
    if (String(url).includes('/comments')) return { ok: true, status: 201, json: async () => ({ html_url: String(url).replace('api.github.com/repos/', 'github.com/').replace('/comments', '#issuecomment-1') }) };
    return { ok: true, status: 201, json: async () => ({ number: 99, html_url: 'https://github.com/Chronosauros/contour/issues/99' }) };
  };
  try {
    const res = await call({ body: { report } });
    return { res, calls };
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
}

test('dedupe: the search covers open and closed issues, an open match wins, a closed one is commented on and never reopened', async () => {
  resetEnv();
  const closed = dupItem(30, 'Truthear KEYX', { state: 'closed', state_reason: 'not_planned', updated_at: '2026-11-01T10:00:00Z' });
  const closedNew = dupItem(31, 'Truthear KEYX', { state: 'closed', state_reason: 'completed', updated_at: '2026-12-01T10:00:00Z' });
  const open = dupItem(12, 'Truthear KEYX', { updated_at: '2026-10-01T10:00:00Z' });

  // the query: issues of any state, 30 per page, no is:open
  const first = await fileWithSearch([closed], v2App);
  const search = first.calls.find((c) => c.url.includes('/search/issues'));
  const q = decodeURIComponent(search.url.split('q=')[1]);
  assert.equal(q, '"3302:4362" repo:Chronosauros/contour is:issue author:Chronosauros');
  assert.ok(search.url.includes('per_page=30'));

  // only a closed match: comment on it, say so
  assert.equal(first.res.json.duplicate, true);
  assert.equal(first.res.json.issueNumber, 30);
  assert.equal(first.res.json.issueState, 'closed');
  assert.equal(first.res.json.stateReason, 'not_planned');
  assert.deepEqual(first.calls.filter((c) => c.method !== 'GET').map((c) => c.method + ' ' + c.url.replace('https://api.github.com', '')), ['POST /repos/Chronosauros/contour/issues/30/comments']);

  // the most recently updated closed one
  const second = await fileWithSearch([closed, closedNew], v2App);
  assert.equal(second.res.json.issueNumber, 31);
  assert.equal(second.res.json.stateReason, 'completed');

  // an open match wins over a newer closed one
  const third = await fileWithSearch([closedNew, open], v2App);
  assert.equal(third.res.json.issueNumber, 12);
  assert.equal(third.res.json.issueState, 'open');
  assert.equal('stateReason' in third.res.json, false);

  // an issue closed as a duplicate is skipped: a new issue is filed
  const dupClosed = dupItem(40, 'Truthear KEYX', { state: 'closed', state_reason: 'duplicate' });
  const fourth = await fileWithSearch([dupClosed], v2App);
  assert.equal(fourth.res.json.duplicate, false);
  assert.equal(fourth.res.json.issueNumber, 99);
  assert.equal('issueState' in fourth.res.json, false);
  assert.ok(fourth.calls.some((c) => c.method === 'POST' && c.url.endsWith('/repos/Chronosauros/contour/issues')));
  // ... and a live match behind it is still found
  const fifth = await fileWithSearch([dupClosed, open], v2App);
  assert.equal(fifth.res.json.issueNumber, 12);

  // the same USB ID with another name is not the same DAC
  const other = await fileWithSearch([dupItem(50, 'Truthear KEYX Pro', { state: 'closed', state_reason: 'completed' })], v2App);
  assert.equal(other.res.json.duplicate, false);
});

test('Same USB ID as: a new issue names up to 3 other issues of this USB ID (any state but duplicate), most recent first; a comment never does', async () => {
  resetEnv();
  const items = [
    dupItem(21, 'Truthear KEYX Lite', { state: 'closed', state_reason: 'not_planned', updated_at: '2026-09-01T00:00:00Z' }),
    dupItem(22, 'Truthear KEYX Pro', { updated_at: '2026-12-01T00:00:00Z' }),
    dupItem(23, 'Truthear KEYX Max', { state: 'closed', state_reason: 'completed', updated_at: '2026-11-01T00:00:00Z' }),
    dupItem(24, 'Truthear KEYX Mini', { state: 'closed', state_reason: 'duplicate', updated_at: '2026-12-05T00:00:00Z' }),
    dupItem(25, 'Truthear KEYX Old', { updated_at: '2026-01-01T00:00:00Z' }),
    // only mentions the ID in a sentence: not an issue of this USB ID
    { number: 26, user: { login: 'Chronosauros' }, title: 'Question', state: 'open', body: 'is 3302:4362 supported?', updated_at: '2026-12-09T00:00:00Z' },
  ];
  const r = await fileWithSearch(items, v2App);
  assert.equal(r.res.json.duplicate, false);
  const created = r.calls.find((c) => c.method === 'POST' && c.url.endsWith('/repos/Chronosauros/contour/issues'));
  const b = created.body.body;
  assert.ok(b.includes('- **Same USB ID as:** #22 (open), #23 (closed, completed), #21 (closed, not planned)\n- **Source:**'), b);
  assert.equal(b.includes('#24'), false);
  assert.equal(b.includes('#25'), false);
  assert.equal(b.includes('#26'), false);

  // nothing else with this USB ID: no line
  const none = await fileWithSearch([], v2App);
  assert.equal(none.calls.find((c) => c.method === 'POST').body.body.includes('Same USB ID'), false);

  // a comment (same device found) has no such line
  const dup = await fileWithSearch([dupItem(12, 'Truthear KEYX'), items[1]], v2App);
  assert.equal(dup.calls.find((c) => c.method === 'POST').body.body.includes('Same USB ID'), false);

  // a failing search files a new issue without the line
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  const realFetch = globalThis.fetch;
  const posts = [];
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('/search/issues')) return { ok: false, status: 500, json: async () => ({}) };
    posts.push(JSON.parse(init.body));
    return { ok: true, status: 201, json: async () => ({ number: 99, html_url: 'https://github.com/Chronosauros/contour/issues/99' }) };
  };
  try {
    const res = await call({ body: { report: v2App } });
    assert.equal(res.json.duplicate, false);
    assert.equal(posts[0].body.includes('Same USB ID'), false);
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
});

// ---- the read-only lookup ----

const lookupUrl = (usb, name) => '/api/device-report/?usb=' + encodeURIComponent(usb) + '&name=' + encodeURIComponent(name);

async function lookupWith(items, { usb = '3302:4362', name = 'Truthear KEYX', ip, status = 200 } = {}) {
  process.env.CONTOUR_REPORT_TOKEN = 'pub-token';
  const realFetch = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), method: (init && init.method) || 'GET' });
    return { ok: status === 200, status, json: async () => searchPage(url, items) };
  };
  try {
    const res = await call({ method: 'GET', url: lookupUrl(usb, name), type: null, ip });
    return { res, calls };
  } finally {
    globalThis.fetch = realFetch;
    resetEnv();
  }
}

test('duplicates require the primary USB ID', async () => {
  resetEnv();
  const name = 'Shared name DAC';
  const wrong = dupItem(1, name);
  wrong.body = wrong.body.replace('3302:4362', '3302:1111') + 'Another device:\n- **USB ID:** `3302:4362`\n';
  const mention = dupItem(2, name, { body: 'Similar to 3302:4362.' });
  const right = dupItem(3, name, { state: 'closed', state_reason: 'completed' });
  const items = [wrong, mention, right];
  assert.equal((await lookupWith(items, { name })).res.json.match.number, 3);
  const report = { ...v2App, usb: { ...v2App.usb, name } };
  const { calls } = await fileWithSearch(items, report);
  assert.deepEqual(calls.filter((c) => c.method === 'POST').map((c) => new URL(c.url).pathname), ['/repos/Chronosauros/contour/issues/3/comments']);
  assert.equal((await fileWithSearch([wrong, mention], report)).res.json.duplicate, false);
});

test('duplicate search checks up to three pages', async () => {
  resetEnv();
  const name = 'Page two DAC';
  const items = Array.from({ length: 91 }, (_, i) => dupItem(i + 1, 'Other DAC ' + i));
  items[30] = dupItem(31, name);
  const lookup = await lookupWith(items.slice(0, 31), { name });
  assert.equal(lookup.res.json.match.number, 31);
  assert.equal(lookup.calls.length, 2);
  items[0] = dupItem(1, name, { state: 'closed' });
  items[90] = dupItem(91, name, { updated_at: '2026-12-01T10:00:00Z' });
  const { calls } = await fileWithSearch(items, { ...v2App, usb: { ...v2App.usb, name } });
  assert.equal(calls.filter((c) => c.method === 'GET').length, 3);
  assert.ok(calls.find((c) => c.method === 'POST').url.endsWith('/issues/31/comments'));
});

test('issue creation clears a cached miss', async () => {
  resetEnv();
  const name = 'New no-HID DAC';
  assert.deepEqual((await lookupWith([], { name })).res.json, { match: null });
  const report = nohidReport();
  report.usb.name = name;
  const { res } = await fileLive(report, { number: 333 });
  assert.equal(res.json.duplicate, false);
  const found = await lookupWith([dupItem(333, name, { state: 'closed', state_reason: 'not_planned' })], { name });
  assert.equal(found.calls.length, 1);
  assert.deepEqual(found.res.json.match, { number: 333, state: 'closed', reason: 'not_planned' });
});

test('lookup: GET ?usb=&name= answers the matching issue (open, closed as completed, closed as not planned) or null, and files nothing', async () => {
  resetEnv();
  const open = await lookupWith([dupItem(12, 'Lookup Open DAC')], { name: 'Lookup Open DAC' });
  assert.equal(open.res.status, 200);
  assert.deepEqual(open.res.json, { match: { number: 12, state: 'open', reason: null } });
  assert.equal(open.res.headers['cache-control'], 'no-store');
  assert.deepEqual(open.calls.map((c) => c.method), ['GET']);
  assert.ok(open.calls[0].url.includes('/search/issues'));

  const np = await lookupWith([dupItem(13, 'Lookup NP DAC', { state: 'closed', state_reason: 'not_planned' })], { name: 'Lookup NP DAC' });
  assert.deepEqual(np.res.json, { match: { number: 13, state: 'closed', reason: 'not_planned' } });
  const done = await lookupWith([dupItem(14, 'Lookup Done DAC', { state: 'closed', state_reason: 'completed' })], { name: 'Lookup Done DAC' });
  assert.deepEqual(done.res.json, { match: { number: 14, state: 'closed', reason: 'completed' } });

  // an open one wins over a closed one, a duplicate closure is skipped, another name is no match
  const pref = await lookupWith([dupItem(15, 'Lookup Pref DAC', { state: 'closed', state_reason: 'completed' }), dupItem(16, 'Lookup Pref DAC'), dupItem(17, 'Lookup Pref DAC', { state: 'closed', state_reason: 'duplicate' })], { name: 'Lookup Pref DAC' });
  assert.equal(pref.res.json.match.number, 16);
  const none = await lookupWith([dupItem(18, 'Another Name')], { name: 'Lookup None DAC' });
  assert.deepEqual(none.res.json, { match: null });
  const empty = await lookupWith([], { usb: '3302:4363', name: 'Nothing' });
  assert.deepEqual(empty.res.json, { match: null });
});

test('lookup: no token answers { match: null, test: true } with no network call; a bad usb or name is a 400; other origins are refused', async () => {
  resetEnv();
  const realFetch = globalThis.fetch;
  let called = 0;
  globalThis.fetch = async () => { called += 1; throw new Error('no network expected'); };
  try {
    const t = await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null });
    assert.equal(t.status, 200);
    assert.deepEqual(t.json, { match: null, test: true });
    assert.equal(called, 0);

    for (const url of ['/api/device-report/', lookupUrl('3302:436', 'X'), lookupUrl('zzzz:4362', 'X'), '/api/device-report/?usb=3302:4362', lookupUrl('3302:4362', 'x'.repeat(65))]) {
      const r = await call({ method: 'GET', url, type: null });
      assert.equal(r.status, 400, url);
    }
    // the name may be empty (a DAC with no USB name)
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', ''), type: null })).status, 200);

    // origin: a foreign origin is refused, our own is fine, no Origin needs the browser to say same-origin
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: 'https://evil.example' })).status, 403);
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: null })).status, 403);
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: null, headers: { 'sec-fetch-site': 'cross-site' } })).status, 403);
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: null, headers: { 'sec-fetch-site': 'same-origin' } })).status, 200);
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: null, headers: { referer: 'https://contoureq.app/add/' } })).status, 200);
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: null, headers: { referer: 'https://evil.example/add/' } })).status, 403);
    assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'X'), type: null, origin: 'https://contour-lac.vercel.app' })).status, 200);
  } finally {
    globalThis.fetch = realFetch;
  }
});

test('lookup: a GitHub failure is { match: null } (never a 5xx) and is not cached; a result is cached for 10 minutes per usb+name', async () => {
  resetEnv();
  const failed = await lookupWith([], { name: 'Lookup Fail DAC', status: 502 });
  assert.equal(failed.res.status, 200);
  assert.deepEqual(failed.res.json, { match: null });
  // not cached: the next ask goes to GitHub again and finds the issue
  const again = await lookupWith([dupItem(60, 'Lookup Fail DAC')], { name: 'Lookup Fail DAC' });
  assert.equal(again.calls.length, 1);
  assert.equal(again.res.json.match.number, 60);
  // cached: no GitHub call, same answer, even when GitHub would now say something else
  const cached = await lookupWith([], { name: 'Lookup Fail DAC' });
  assert.equal(cached.calls.length, 0);
  assert.equal(cached.res.json.match.number, 60);
  // another name or another usb id is another entry
  const otherName = await lookupWith([], { name: 'Lookup Fail DAC 2' });
  assert.equal(otherName.calls.length, 1);

  // after ten minutes it is asked again
  const realNow = Date.now;
  Date.now = () => realNow() + 11 * 60 * 1000;
  try {
    const stale = await lookupWith([], { name: 'Lookup Fail DAC' });
    assert.equal(stale.calls.length, 1);
    assert.deepEqual(stale.res.json, { match: null });
  } finally {
    Date.now = realNow;
  }
});

test('lookup: its own limit of 30 per IP per hour, apart from the 5 sends per hour', async () => {
  resetEnv();
  const ip = '203.0.113.77';
  const ask = () => call({ method: 'GET', url: lookupUrl('3302:4362', 'Limit DAC'), type: null, ip });
  for (let i = 0; i < 30; i += 1) assert.equal((await ask()).status, 200, 'lookup ' + i);
  const over = await ask();
  assert.equal(over.status, 429);
  assert.equal(over.headers['retry-after'], '3600');
  // the sends of the same IP are not touched by the lookups ...
  for (let i = 0; i < 5; i += 1) assert.equal((await call({ body: { report: v2App }, ip })).status, 200, 'send ' + i);
  assert.equal((await call({ body: { report: v2App }, ip })).status, 429);
  // ... and the sends did not use up the lookups of another IP
  const ip2 = '203.0.113.78';
  for (let i = 0; i < 5; i += 1) await call({ body: { report: v2App }, ip: ip2 });
  assert.equal((await call({ method: 'GET', url: lookupUrl('3302:4362', 'Limit DAC'), type: null, ip: ip2 })).status, 200);
});

test('v2 accepts 120 full exchanges above 32 KiB and strips nested identifying fields', async () => {
  resetEnv();
  const hex = 'AB'.repeat(63) + '00';
  const frames = Array.from({ length: 120 }, (_, gapMs) => ({
    op: 'READ', mode: 'READ_ONLY', tx: hex, rx: hex, gapMs,
  }));
  const replay = { format: 'contour-replay-v1', frames };
  const raw = JSON.stringify({ report: { ...v2App, replay } });
  assert.ok(Buffer.byteLength(raw) > 32768 && Buffer.byteLength(raw) < 256 * 1024);
  const pii = { serial: 'hidden', mac: 'hidden', email: 'hidden', profiles: ['hidden'],
    slotNames: ['hidden'], filePath: 'hidden', unknown: '\x60</details>' };
  const res = await call({ body: { report: { ...v2App, ...pii,
    replay: { ...replay, ...pii, frames: frames.map(f => ({ ...f, ...pii })) } } } });
  assert.equal(res.status, 200);
  assert.deepEqual(extractV2Json(res.json.body).replay, replay);
  assert.ok(!res.json.body.includes('hidden'));
  assert.equal(res.json.body.match(/<\/details>/g).length, 1);
  const padded = raw.padEnd(256 * 1024 - (Buffer.byteLength(raw) - raw.length));
  assert.equal((await call({ raw: padded })).status, 200);
  assert.equal((await call({ raw: padded + ' ' })).status, 413);
});

test('rejects invalid replay format, types, URL, markup, odd hex and out-of-range values', async () => {
  resetEnv();
  const frame = { op: 'SAVE', mode: 'PERSISTENT', dir: 'TX', tx: '00FF', reportId: 7 };
  const replay = { format: 'contour-replay-v1', frames: [frame] };
  for (const bad of [{ format: 'v2' }, { frames: Array(2049).fill(frame) }, { frames: {} },
    ...[{ op: 'https://example.test' }, { op: '\x60</details>' }, { tx: '0' }, { tx: 0 },
      { dir: 'RX' }, { mode: {} }, { gapMs: -1 }, { elapsedMs: 1.5 }, { reportId: 256 }]
      .map(change => ({ frames: [{ ...frame, ...change }] }))]) {
    const res = await call({ body: { report: { ...v2App, replay: { ...replay, ...bad } } } });
    assert.equal(res.status, 400);
    assert.equal(res.json.error, 'bad_replay');
  }
});

test('a full 512-frame ring survives both new and duplicate issue delivery in ordered blocks', async () => {
  const frames = Array.from({ length: 512 }, (_, gapMs) => ({
    op: 'READ', mode: 'READ_ONLY', dir: 'RX', transport: 'USB_HID', reportId: 7, rx: '00'.repeat(64), gapMs,
  }));
  const report = { ...v2App, replay: { format: 'contour-replay-v1', frames } };
  for (const items of [[], [dupItem(77, 'Truthear KEYX')]]) {
    const { res, calls } = await fileLive(report, { items });
    assert.equal(res.status, 200);
    assert.ok(calls.length > 1);
    const actual = calls.flatMap(({ body, url }, i) => {
      if (i) assert.ok(url.endsWith('/issues/77/comments'));
      assert.ok(body.body.length <= 60000);
      assert.ok(body.body.includes('Replay ' + (i + 1) + '/' + calls.length));
      return extractV2Json(body.body).replay.frames;
    });
    assert.deepEqual(actual, frames);
  }
});

// ---- only our issues, raw bytes, no links in names ----

test('an issue opened by another account is never matched: a new issue is filed and the lookup finds nothing', async () => {
  const foreign = dupItem(60, 'Truthear KEYX', { user: { login: 'someone-else' }, updated_at: '2026-12-22T00:00:00Z' });
  const { res, calls } = await fileLive(noRead(), { items: [foreign] });
  assert.equal(res.json.duplicate, false);
  assert.ok(!calls.some((c) => String(c.url).includes('/issues/60')));
  const found = await lookupWith([dupItem(61, 'Foreign Only DAC', { user: { login: 'someone-else' } })], { name: 'Foreign Only DAC' });
  assert.deepEqual(found.res.json, { match: null });
});

test('raw byte fields carry hex only, and a USB name or maker carries no link', async () => {
  const text = 'please run this command and open the page';
  const usb = (over) => ({ ...v2App, usb: { ...v2App.usb, ...over } });
  for (const report of [
    usb({ hid: [{ i: 3, desc: text }] }),
    { ...v2App, probe: { ...v2App.probe, frames: [{ op: 'version', tx: text, rx: '' }] } },
    { ...v2App, probe: { ...v2App.probe, frames: [{ op: 'version', tx: '', rx: text }] } },
    usb({ name: 'Prize at https://evil.example' }),
    usb({ name: 'Prize at www.evil.example' }),
    usb({ maker: 'https://evil.example' }),
  ]) {
    const res = await call({ body: { report } });
    assert.equal(res.status, 400);
  }
  assert.equal((await call({ body: { report: v2App } })).status, 200);
});
