import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { Readable } from 'node:stream';

const require = createRequire(import.meta.url);
const handler = require('./issue-comment.js');

const SECRET = 'test-webhook-secret';
const ENV_KEYS = [
  'CONTOUR_WEBHOOK_SECRET', 'CONTOUR_REPORT_REPO', 'CONTOUR_CONTACT_REPO', 'CONTOUR_CONTACT_TOKEN',
  'BREVO_API_KEY', 'CONTOUR_OWNER_LOGIN', 'CONTOUR_REPORT_TOKEN',
];
const realFetch = globalThis.fetch;
const realConsole = { log: console.log, warn: console.warn, error: console.error };

let calls; // every fetch call: { url, init }
let logs; // every console line
let contactIssues; // what the mocked contact-repo issue list returns (pages of 100, like the GitHub list endpoint)
let brevoFail; // set of addresses Brevo refuses
let commentSeq = 1000;

function resetEnv() {
  for (const k of ENV_KEYS) delete process.env[k];
}

function liveEnv() {
  process.env.CONTOUR_WEBHOOK_SECRET = SECRET;
  process.env.CONTOUR_CONTACT_TOKEN = 'contact-token-x';
  process.env.BREVO_API_KEY = 'brevo-key-x';
}

test.beforeEach(() => {
  resetEnv();
  liveEnv();
  calls = [];
  logs = [];
  contactIssues = [];
  brevoFail = new Set();
  const grab = (...a) => { logs.push(a.map(String).join(' ')); };
  console.log = grab;
  console.warn = grab;
  console.error = grab;
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), init });
    if (/^https:\/\/api\.github\.com\/repos\/[^/]+\/[^/]+\/issues\?/.test(String(url))) {
      const u = new URL(String(url));
      const page = Number(u.searchParams.get('page') || 1);
      const per = Number(u.searchParams.get('per_page') || 30);
      return new Response(JSON.stringify(contactIssues.slice((page - 1) * per, page * per)), { status: 200 });
    }
    if (String(url) === 'https://api.brevo.com/v3/smtp/email') {
      const to = JSON.parse(init.body).to[0].email;
      if (brevoFail.has(to)) return new Response('{}', { status: 500 });
      return new Response('{"messageId":"x"}', { status: 201 });
    }
    throw new Error('unexpected fetch ' + url);
  };
});

test.afterEach(() => {
  globalThis.fetch = realFetch;
  console.log = realConsole.log;
  console.warn = realConsole.warn;
  console.error = realConsole.error;
  resetEnv();
});

function sign(raw, secret = SECRET) {
  return 'sha256=' + crypto.createHmac('sha256', secret).update(raw).digest('hex');
}

function makeReq({ method = 'POST', raw, event = 'issue_comment', signature, secret } = {}) {
  const buf = Buffer.from(raw === undefined ? '' : raw, 'utf8');
  const req = Readable.from(buf.length ? [buf] : []);
  req.method = method;
  req.headers = { 'content-type': 'application/json', 'content-length': String(buf.length) };
  if (event !== null) req.headers['x-github-event'] = event;
  const sig = signature === undefined ? sign(buf, secret) : signature;
  if (sig !== null) req.headers['x-hub-signature-256'] = sig;
  return req;
}

function makeRes() {
  const res = {
    statusCode: 0,
    headers: {},
    body: '',
    setHeader(k, v) { res.headers[k.toLowerCase()] = v; },
    end(s) { res.body = s || ''; },
  };
  return res;
}

async function call(opts) {
  const res = makeRes();
  await handler(makeReq(opts), res);
  return { status: res.statusCode, json: res.body ? JSON.parse(res.body) : null, headers: res.headers };
}

function payload(over = {}) {
  const base = {
    action: 'created',
    repository: { full_name: 'Chronosauros/contour' },
    issue: {
      number: 7,
      title: 'Device report: FiiO KA17 (2972:0047)',
      html_url: 'https://github.com/Chronosauros/contour/issues/7',
      user: { login: 'Chronosauros' },
    },
    comment: {
      id: ++commentSeq,
      user: { login: 'Chronosauros' },
      body: 'Could you replug the DAC and send the report again?',
    },
  };
  return { ...base, ...over, issue: { ...base.issue, ...(over.issue || {}) }, comment: { ...base.comment, ...(over.comment || {}) } };
}

function post(p, opts = {}) {
  return call({ raw: JSON.stringify(p), ...opts });
}

function contactIssue(n, contact, extra = {}) {
  return {
    number: 100 + n,
    title: `Tester contact · contour#${n} · FiiO KA17 (2972:0047)`,
    body: [
      '### Tester contact', '',
      `- Public issue: https://github.com/Chronosauros/contour/issues/${n} (Chronosauros/contour#${n})`,
      '- Device: `FiiO KA17 (2972:0047)`',
      '- USB ID: `2972:0047`',
      `- Contact: \`${contact}\``,
      '- Public nick: none',
      '', 'Delete after release or on request.',
    ].join('\n') + '\n',
    ...extra,
  };
}

const brevoCalls = () => calls.filter((c) => c.url === 'https://api.brevo.com/v3/smtp/email');

/* ---------- signature ---------- */

test('good signature is accepted', async () => {
  const r = await call({ raw: '{}', event: 'ping' });
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { ok: true });
});

test('bad signature gives 401', async () => {
  const r = await call({ raw: '{}', event: 'ping', secret: 'other-secret' });
  assert.equal(r.status, 401);
  assert.deepEqual(r.json, { error: 'signature' });
});

test('signature over a different body gives 401', async () => {
  const raw = JSON.stringify(payload());
  const r = await call({ raw, signature: sign('{"other":1}') });
  assert.equal(r.status, 401);
  assert.equal(calls.length, 0);
});

test('missing signature gives 401', async () => {
  const r = await call({ raw: '{}', event: 'ping', signature: null });
  assert.equal(r.status, 401);
});

test('malformed signature gives 401', async () => {
  for (const sig of ['', 'sha256=zz', 'sha1=' + 'a'.repeat(40), 'sha256=' + 'a'.repeat(63)]) {
    const r = await call({ raw: '{}', event: 'ping', signature: sig });
    assert.equal(r.status, 401, sig);
  }
});

test('secret not set gives 503 not_configured, even for a correctly signed call', async () => {
  delete process.env.CONTOUR_WEBHOOK_SECRET;
  const r = await call({ raw: '{}', event: 'ping' });
  assert.equal(r.status, 503);
  assert.deepEqual(r.json, { error: 'not_configured' });
});

test('only POST is allowed', async () => {
  const r = await call({ method: 'GET' });
  assert.equal(r.status, 405);
});

test('oversized body gives 413', async () => {
  const r = await call({ raw: 'x'.repeat(1024 * 1024 + 10) });
  assert.equal(r.status, 413);
});

/* ---------- events and ignore rules ---------- */

test('ping gives 200 ok', async () => {
  const r = await call({ raw: '{"zen":"x"}', event: 'ping' });
  assert.deepEqual(r.json, { ok: true });
});

test('another event is ignored', async () => {
  const r = await call({ raw: '{}', event: 'issues' });
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { ignored: 'event' });
});

test('a missing event header is ignored', async () => {
  const r = await call({ raw: '{}', event: null });
  assert.deepEqual(r.json, { ignored: 'event' });
});

async function assertIgnored(p, reason) {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const r = await post(p);
  assert.equal(r.status, 200);
  assert.deepEqual(r.json, { ignored: reason });
  assert.equal(calls.length, 0, 'no network call for an ignored event');
}

test('ignored: edited comment', () => assertIgnored(payload({ action: 'edited' }), 'action'));
test('ignored: deleted comment', () => assertIgnored(payload({ action: 'deleted' }), 'action'));
test('ignored: other user', () => assertIgnored(payload({ comment: { user: { login: 'someone-else' } } }), 'author'));
test('ignored: other repository', () => assertIgnored(payload({ repository: { full_name: 'Chronosauros/other' } }), 'repo'));
test('ignored: pull request', () => assertIgnored(payload({ issue: { pull_request: { url: 'https://api.github.com/x' } } }), 'pull_request'));
test('ignored: an issue opened by another account, whatever its title says', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  await assertIgnored(payload({ issue: { user: { login: 'someone-else' } } }), 'issue_author');
  await assertIgnored(payload({ issue: { user: null } }), 'issue_author');
});
test('ignored: the automatic "No HID interface" close of device-report.js', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const source = readFileSync(new URL('./device-report.js', import.meta.url), 'utf8');
  const body = /const NOHID_CLOSE_COMMENT = '(.+)';/.exec(source)[1].replace(/\\'/g, "'");
  await assertIgnored(payload({ comment: { body } }), 'nohid_close');
});
test('nothing from the issue title reaches the mail', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  await post(payload({ issue: { title: 'Device report: win a prize at https://evil.example' } }));
  assert.equal(brevoCalls().length, 1);
  assert.ok(!brevoCalls()[0].init.body.includes('evil.example'));
});
test('ignored: not a device report', () => assertIgnored(payload({ issue: { title: 'Crash on start' } }), 'not_device_report'));
test('ignored: API comment v1', () => assertIgnored(
  payload({ comment: { body: 'Another report of this DAC, sent from Contour:\n\n```\nlogs\n```\n' } }), 'api_comment'));
test('ignored: API comment v2', () => assertIgnored(
  payload({ comment: { body: 'Another report of this DAC, sent from contoureq.app/add on a computer:\n\n### Summary\n' } }), 'api_comment'));

const REPLAY_PART = 'Replay 2/3\n\n<details><summary>Machine-readable report (v2)</summary>\n\n```json\n{"v":2,"replay":{"format":1,"frames":[]}}\n```\n\n</details>';
test('ignored: later part of a long report', () => assertIgnored(payload({ comment: { body: REPLAY_PART } }), 'report_part'));

test('a maintainer reply that starts with Replay is mailed', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const r = await post(payload({ comment: { body: 'Replay 2/3 did not arrive. Could you send the report again?' } }));
  assert.equal(r.json.mailed, 1);
});

test('a similar maintainer reply is mailed', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const body = 'Another report of this DAC confirmed the fix. Please try build 80.';
  const r = await post(payload({ comment: { body } }));
  assert.equal(r.json.mailed, 1);
  assert.ok(JSON.parse(brevoCalls()[0].init.body).textContent.includes(body));
});

test('CONTOUR_OWNER_LOGIN overrides the author', async () => {
  process.env.CONTOUR_OWNER_LOGIN = 'someone-else';
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const r = await post(payload({ issue: { user: { login: 'someone-else' } }, comment: { user: { login: 'someone-else' } } }));
  assert.equal(r.json.mailed, 1);
  const r2 = await post(payload());
  assert.deepEqual(r2.json, { ignored: 'author' });
});

test('CONTOUR_REPORT_REPO overrides the public repo', async () => {
  process.env.CONTOUR_REPORT_REPO = 'Owner/other';
  const r = await post(payload({
    repository: { full_name: 'Owner/other' },
    issue: { html_url: 'https://github.com/Owner/other/issues/7' },
  }));
  assert.equal(r.status, 200);
  assert.ok(!r.json.ignored);
});

test('an issue link outside the public repo skips the event', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const r = await post(payload({ issue: { html_url: 'https://example.com/Chronosauros/contour/issues/7' } }));
  assert.deepEqual(r.json, { ignored: 'link' });
  assert.equal(calls.length, 0);
});

test('a comment that is only an HTML comment is skipped', async () => {
  const r = await post(payload({ comment: { body: '<!-- note to self -->\r\n' } }));
  assert.deepEqual(r.json, { ignored: 'empty' });
  assert.equal(calls.length, 0);
});

/* ---------- recipients ---------- */

test('exact issue number: #5 does not match #50 (and #50 does not match #5)', async () => {
  contactIssues = [
    contactIssue(50, 'wrong50@example.com'),
    contactIssue(5, 'right5@example.com'),
    contactIssue(15, 'wrong15@example.com'),
  ];
  const r = await post(payload({ issue: { number: 5, html_url: 'https://github.com/Chronosauros/contour/issues/5' } }));
  assert.equal(r.json.mailed, 1);
  const sent = brevoCalls().map((c) => JSON.parse(c.init.body).to[0].email);
  assert.deepEqual(sent, ['right5@example.com']);
});

test('e-mail addresses are kept, Discord handles skipped', async () => {
  contactIssues = [
    contactIssue(7, 'tester@example.com'),
    contactIssue(7, 'tester_discord'),
    contactIssue(7, '@handle'),
    contactIssue(7, 'name#1234'),
    contactIssue(7, 'not an@email'),
  ];
  const r = await post(payload());
  assert.deepEqual(r.json, { ok: true, mailed: 1, recipients: 1 });
  assert.deepEqual(brevoCalls().map((c) => JSON.parse(c.init.body).to[0].email), ['tester@example.com']);
});

test('saved e-mail punctuation survives delivery', async () => {
  const report = { v: 1, src: 'web', name: 'FiiO KA17', vid: '2972', pid: '0047', eq: 'HID', ifaces: [], browser: 'Chrome' };
  const addresses = ["o'brien@example.com", 'test+tag!#$%&*-/=?^_{|}~@example.org', '"studio, qa"@example.org'];
  for (const contact of addresses) {
    const req = makeReq({ raw: JSON.stringify({ report, contact }) });
    req.headers.origin = 'https://contoureq.app';
    const res = makeRes();
    await require('./device-report.js')(req, res);
    assert.equal(res.statusCode, 200);
    const { contactPreview } = JSON.parse(res.body);
    contactIssues.push({ ...contactPreview, title: contactPreview.title.replace('#test ', '#7 ') });
  }
  const r = await post(payload());
  assert.equal(r.json.mailed, addresses.length);
  assert.deepEqual(brevoCalls().map((c) => JSON.parse(c.init.body).to[0].email), addresses);
});

test('addresses are trimmed and deduped case-insensitively', async () => {
  contactIssues = [
    contactIssue(7, '  Tester@Example.com '),
    contactIssue(7, 'tester@example.com'),
    contactIssue(7, 'second@example.org'),
  ];
  const r = await post(payload());
  assert.deepEqual(r.json, { ok: true, mailed: 2, recipients: 2 });
  assert.deepEqual(
    brevoCalls().map((c) => JSON.parse(c.init.body).to[0].email),
    ['Tester@Example.com', 'second@example.org'],
  );
});

test('contact lookup lists the contact repo issues: repo, label, token and open issues (not the search API)', async () => {
  process.env.CONTOUR_CONTACT_REPO = 'Owner/private';
  contactIssues = [contactIssue(7, 'tester@example.com')];
  await post(payload());
  const list = calls.find((c) => c.url.startsWith('https://api.github.com/repos/Owner/private/issues?'));
  assert.ok(list, 'the list endpoint of the contact repo is called');
  const u = new URL(list.url);
  assert.equal(u.searchParams.get('labels'), 'tester-contact');
  assert.equal(u.searchParams.get('state'), 'open');
  assert.equal(u.searchParams.get('per_page'), '100');
  assert.equal(list.init.headers.Authorization, 'Bearer contact-token-x');
  assert.ok(!calls.some((c) => c.url.includes('/search/')), 'the search API is not used: it indexes a new issue with a delay');
});

test('contact lookup follows the pages of the list and finds a contact on page 2 (09.12.2026)', async () => {
  contactIssues = [];
  for (let n = 1000; n < 1150; n++) contactIssues.push(contactIssue(n, 'other' + n + '@example.com'));
  contactIssues.push(contactIssue(7, 'late@example.com')); // the 151st issue, on page 2
  const r = await post(payload());
  assert.deepEqual(r.json, { ok: true, mailed: 1, recipients: 1 });
  assert.deepEqual(brevoCalls().map((c) => JSON.parse(c.init.body).to[0].email), ['late@example.com']);
  const pages = calls.filter((c) => c.url.includes('/issues?')).map((c) => new URL(c.url).searchParams.get('page'));
  assert.deepEqual(pages, ['1', '2']);
});

test('contact lookup stops after 10 pages', async () => {
  contactIssues = [];
  for (let n = 1000; n < 2200; n++) contactIssues.push(contactIssue(n, 'other' + n + '@example.com'));
  contactIssues[1100] = contactIssue(7, 'beyond@example.com'); // on page 12: out of reach
  const r = await post(payload());
  assert.deepEqual(r.json, { ok: true, mailed: 0, recipients: 0 });
  assert.equal(calls.filter((c) => c.url.includes('/issues?')).length, 10);
});

test('no recipients: nothing is sent', async () => {
  contactIssues = [contactIssue(7, 'discord_only')];
  const r = await post(payload());
  assert.deepEqual(r.json, { ok: true, mailed: 0, recipients: 0 });
  assert.equal(brevoCalls().length, 0);
  assert.ok(logs.includes('issue-comment: #7 skipped no_recipients'));
});

/* ---------- the mail ---------- */

test('exact subject and body for a sample, and the Brevo request shape', async () => {
  contactIssues = [contactIssue(7, 'tester@example.com')];
  const body = 'Could you replug the DAC?\r\n\r\n<!-- hidden -->\r\nThen **send** it again.  \r\n';
  const r = await post(payload({ comment: { body } }));
  assert.deepEqual(r.json, { ok: true, mailed: 1, recipients: 1 });

  const b = brevoCalls();
  assert.equal(b.length, 1);
  assert.equal(b[0].init.method, 'POST');
  assert.equal(b[0].init.headers['api-key'], 'brevo-key-x');
  assert.equal(b[0].init.headers['Content-Type'], 'application/json');
  const sent = JSON.parse(b[0].init.body);
  assert.deepEqual(Object.keys(sent).sort(), ['replyTo', 'sender', 'subject', 'textContent', 'to']);
  assert.deepEqual(sent.sender, { name: 'Chronosaur', email: 'chronosaur@soundblooms.com' });
  assert.deepEqual(sent.replyTo, { name: 'Chronosaur', email: 'chronosaur@soundblooms.com' });
  assert.deepEqual(sent.to, [{ email: 'tester@example.com' }]);
  assert.equal(sent.subject, 'Contour: a reply to your DAC report #7');
  assert.equal(sent.textContent, [
    'Hi,',
    '',
    'you sent a DAC report to Contour (#7). Chronosaur wrote on it:',
    '',
    'Could you replug the DAC?\n\n\nThen **send** it again.',
    '',
    'Reply to this e-mail, or answer on GitHub: https://github.com/Chronosauros/contour/issues/7',
    '',
    'You get this because you left this address in your report. Reply STOP and it is deleted.',
    '',
  ].join('\n'));
  assert.ok(!sent.textContent.includes('\r'));
  assert.ok(!('htmlContent' in sent));
});

test('one message per recipient; a failed Brevo call does not stop the others', async () => {
  contactIssues = [
    contactIssue(7, 'a@example.com'),
    contactIssue(7, 'b@example.com'),
    contactIssue(7, 'c@example.com'),
  ];
  brevoFail.add('b@example.com');
  const r = await post(payload());
  assert.deepEqual(r.json, { ok: true, mailed: 2, recipients: 3 });
  assert.equal(brevoCalls().length, 3);
  assert.ok(logs.includes('issue-comment: #7 mailed 2 of 3'));
  for (const c of brevoCalls()) assert.equal(JSON.parse(c.init.body).to.length, 1);
});

test('total mail failure allows redelivery', async () => {
  contactIssues = [contactIssue(7, 'a@example.com')];
  brevoFail.add('a@example.com');
  const p = payload();
  const failed = await post(p);
  assert.equal(failed.status, 502);
  assert.deepEqual(failed.json, { ok: false, error: 'brevo', mailed: 0, recipients: 1 });
  brevoFail.clear();
  assert.deepEqual((await post(p)).json, { ok: true, mailed: 1, recipients: 1 });
  assert.deepEqual((await post(p)).json, { ignored: 'duplicate' });
  assert.equal(brevoCalls().length, 2);
});

test('a throwing Brevo call is counted as not sent', async () => {
  contactIssues = [contactIssue(7, 'a@example.com')];
  const inner = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    if (String(url).includes('brevo')) throw Object.assign(new Error('boom a@example.com'), { name: 'TimeoutError' });
    return inner(url, init);
  };
  const r = await post(payload());
  assert.equal(r.status, 502);
  assert.deepEqual(r.json, { ok: false, error: 'brevo', mailed: 0, recipients: 1 });
  assert.ok(!logs.join('\n').includes('a@example.com'));
});

test('a failed contact lookup answers 200 and mails nothing; a redelivery may try again', async () => {
  const inner = globalThis.fetch;
  let fail = true;
  globalThis.fetch = async (url, init) => {
    if (fail && String(url).includes('/issues?')) return new Response('{}', { status: 500 });
    return inner(url, init);
  };
  const p = payload();
  const r1 = await post(p);
  assert.equal(r1.status, 200);
  assert.equal(brevoCalls().length, 0);
  fail = false;
  contactIssues = [contactIssue(7, 'a@example.com')];
  const r2 = await post(p);
  assert.equal(r2.json.mailed, 1);
});

/* ---------- test mode ---------- */

test('test mode: Brevo key not set sends nothing and answers the text', async () => {
  delete process.env.BREVO_API_KEY;
  contactIssues = [contactIssue(7, 'tester@example.com'), contactIssue(7, 'x@example.org')];
  const r = await post(payload());
  assert.equal(r.status, 200);
  assert.equal(r.json.test, true);
  assert.equal(r.json.recipients, 2);
  assert.equal(r.json.subject, 'Contour: a reply to your DAC report #7');
  assert.match(r.json.text, /^Hi,\n\nyou sent a DAC report to Contour \(#7\)\./);
  assert.ok(!JSON.stringify(r.json).includes('@'));
  assert.equal(brevoCalls().length, 0);
});

test('test mode: contact token not set makes no network call at all', async () => {
  delete process.env.CONTOUR_CONTACT_TOKEN;
  const r = await post(payload());
  assert.equal(r.json.test, true);
  assert.equal(r.json.recipients, 0);
  assert.equal(calls.length, 0);
});

/* ---------- privacy and redelivery ---------- */

test('no address and no comment text in any log line or response', async () => {
  contactIssues = [contactIssue(7, 'secret.person@example.com'), contactIssue(7, 'discord_handle')];
  brevoFail.add('secret.person@example.com');
  const text = 'My private question about the firmware';
  const r1 = await post(payload({ comment: { body: text } }));
  delete process.env.BREVO_API_KEY;
  const r2 = await post(payload({ comment: { body: text } }));
  const r3 = await post(payload({ comment: { body: text } }), { signature: 'sha256=' + '0'.repeat(64) });
  const everything = logs.join('\n') + JSON.stringify(r1) + JSON.stringify(r3) + JSON.stringify({ ...r2.json, text: '' });
  assert.ok(!everything.includes('secret.person'));
  assert.ok(!everything.includes('discord_handle'));
  assert.ok(!everything.includes('firmware'));
  assert.ok(logs.length > 0, 'something was logged');
  for (const line of logs) assert.match(line, /^issue-comment: /);
});

test('one log line per handled event', async () => {
  contactIssues = [contactIssue(7, 'a@example.com')];
  await post(payload());
  assert.deepEqual(logs, ['issue-comment: #7 mailed 1 of 1']);
});

test('redelivery of the same comment id is skipped', async () => {
  contactIssues = [contactIssue(7, 'a@example.com')];
  const p = payload();
  const r1 = await post(p);
  assert.equal(r1.json.mailed, 1);
  const r2 = await post(p);
  assert.deepEqual(r2.json, { ignored: 'duplicate' });
  assert.equal(brevoCalls().length, 1);
  assert.ok(logs.includes('issue-comment: #7 skipped duplicate'));
});

test('a different comment id on the same issue is mailed', async () => {
  contactIssues = [contactIssue(7, 'a@example.com')];
  await post(payload());
  const r = await post(payload());
  assert.equal(r.json.mailed, 1);
  assert.equal(brevoCalls().length, 2);
});

test('bad JSON with a valid signature gives 400', async () => {
  const r = await call({ raw: '{nope' });
  assert.equal(r.status, 400);
  assert.deepEqual(r.json, { error: 'bad_json' });
});
