'use strict';

/*
  POST /api/issue-comment/ (trailing slash: docs/vercel.json has trailingSlash true) - a GitHub webhook for the public
  repository that receives the DAC reports. When the developer (account Chronosauros) comments on a "Device report: ..."
  issue, the comment is e-mailed from Chronosaur through Brevo to every e-mail address the tester left for that issue
  (private contact issues in the contact repository, label tester-contact; see device-report.js).

  Plain Node (req, res), no framework helpers, no dependencies, CommonJS, same plumbing as device-report.js.
  The webhook content type must be application/json. Everything in the request is hostile input until the signature
  has been verified.

  The mail names the issue by number only. Only issues of the reports account are relayed, and the automatic "No HID interface" close
  (device-report.js) is not: the report page already shows that reason.

  Env:
    CONTOUR_WEBHOOK_SECRET  secret of the GitHub webhook (X-Hub-Signature-256). Not set = 503, nothing is accepted.
    CONTOUR_REPORT_REPO     owner/name of the public repo, default Chronosauros/contour (same as device-report.js).
    CONTOUR_CONTACT_REPO    owner/name of the private contact repo, default Chronosauros/contour-dev.
    CONTOUR_CONTACT_TOKEN   GitHub token that may read issues in CONTOUR_CONTACT_REPO.
    BREVO_API_KEY           Brevo API key (transactional e-mail).
    CONTOUR_OWNER_LOGIN     GitHub login whose comments are mailed, default Chronosauros.
  If BREVO_API_KEY or CONTOUR_CONTACT_TOKEN is missing the function runs in test mode: it does everything except the
  send and answers what it would send (no address in the answer).

  Privacy: an address or the comment text never appears in a log line or in a response (except the test-mode "text",
  which has no address).
*/

const crypto = require('node:crypto');

const DEFAULT_REPO = 'Chronosauros/contour';
const DEFAULT_CONTACT_REPO = 'Chronosauros/contour-dev';
const DEFAULT_OWNER_LOGIN = 'Chronosauros';
const CONTACT_LABEL = 'tester-contact';
const TITLE_PREFIX = 'Device report: ';
const API_COMMENT_PREFIX = 'Another report of this DAC, sent from '; // shared by buildCommentV1 and buildCommentV2
const REPORT_PART = /^Replay \d+\/\d+\s*<details><summary>Machine-readable report/; // parts 2+ from publicParts in device-report.js
const NOHID_CLOSE_PREFIX = 'Thanks for the report! Unfortunately this DAC gives Contour no way to change its EQ: it has no control interface for it on USB'; // NOHID_CLOSE_COMMENT in device-report.js
const SENDER = { name: 'Chronosaur', email: 'chronosaur@soundblooms.com' };
const MAX_BODY = 1024 * 1024;
const GITHUB_TIMEOUT_MS = 8000;
const BREVO_TIMEOUT_MS = 10000;
const SEEN_MAX = 500;
const CONTACT_PAGES_MAX = 10;

// validateContact keeps punctuation, including apostrophes and quoted local parts.
const EMAIL_RE = /^(?:"(?:[^"\\<>`]|\\.)+"|[^\s@<>`]+)@[^\s@<>`]+\.[^\s@<>`]+$/;

// Comment ids already handled by this function instance (best effort against GitHub redeliveries).
const seen = new Set();

class Reject extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}
const bad = (code, status) => { throw new Reject(status || 400, code); };

const isPlainObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);

function repoName() {
  const r = process.env.CONTOUR_REPORT_REPO;
  return r && /^[\w.-]+\/[\w.-]+$/.test(r) ? r : DEFAULT_REPO;
}

function contactRepo() {
  const r = process.env.CONTOUR_CONTACT_REPO;
  return r && /^[\w.-]+\/[\w.-]+$/.test(r) ? r : DEFAULT_CONTACT_REPO;
}

function ownerLogin() {
  const l = process.env.CONTOUR_OWNER_LOGIN;
  return l && /^[\w-]+$/.test(l) ? l : DEFAULT_OWNER_LOGIN;
}

/* ---------- request plumbing ---------- */

function readBody(req) {
  return new Promise((resolve, reject) => {
    const declared = Number(req.headers['content-length']);
    if (declared > MAX_BODY) return reject(new Reject(413, 'too_large'));
    const chunks = [];
    let size = 0;
    let failed = false;
    req.on('data', (c) => {
      if (failed) return;
      size += c.length;
      if (size > MAX_BODY) {
        failed = true;
        chunks.length = 0;
        reject(new Reject(413, 'too_large'));
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => { if (!failed) resolve(Buffer.concat(chunks)); });
    req.on('error', () => { if (!failed) { failed = true; reject(new Reject(400, 'bad_body')); } });
  });
}

function send(res, status, obj) {
  res.statusCode = status;
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  res.end(JSON.stringify(obj));
}

function signatureOk(rawBuf, header, secret) {
  if (typeof header !== 'string') return false;
  const m = /^sha256=([0-9a-f]{64})$/i.exec(header.trim());
  if (!m) return false;
  const given = Buffer.from(m[1], 'hex');
  const expected = crypto.createHmac('sha256', secret).update(rawBuf).digest();
  return given.length === expected.length && crypto.timingSafeEqual(given, expected);
}

/* ---------- text ---------- */

// The comment as plain text: CRLF to LF, HTML comments removed, trimmed; markdown kept as written.
function plainComment(body) {
  return String(body).replace(/\r\n?/g, '\n').replace(/<!--[\s\S]*?-->/g, '').trim();
}

// The issue number, not the device name: the name is free text of the report.
function buildMail(issueNumber, comment, issueUrl) {
  return {
    subject: 'Contour: a reply to your DAC report #' + issueNumber,
    text: [
      'Hi,',
      '',
      'you sent a DAC report to Contour (#' + issueNumber + '). Chronosaur wrote on it:',
      '',
      comment,
      '',
      'Reply to this e-mail, or answer on GitHub: ' + issueUrl,
      '',
      'You get this because you left this address in your report. Reply STOP and it is deleted.',
      '',
    ].join('\n'),
  };
}

/* ---------- GitHub: recipients ---------- */

async function gh(token, path) {
  const res = await fetch('https://api.github.com' + path, {
    headers: {
      Authorization: 'Bearer ' + token,
      Accept: 'application/vnd.github+json',
      'X-GitHub-Api-Version': '2022-11-28',
      'User-Agent': 'contoureq-issue-comment',
    },
    signal: AbortSignal.timeout(GITHUB_TIMEOUT_MS),
  });
  if (!res.ok) {
    console.error('issue-comment: github GET', res.status);
    throw new Reject(502, 'github');
  }
  return res.json();
}

// The list endpoint of the contact repo, not the search API (decision 09.12.2026): search indexes a new issue with a delay, and the
// automatic close of a "No HID interface" report (device-report.js) comments a second after the contact was saved. Pages of 100, at most 10.
async function listContactIssues(token) {
  const items = [];
  for (let page = 1; page <= CONTACT_PAGES_MAX; page++) {
    const data = await gh(token, `/repos/${contactRepo()}/issues?state=open&labels=${CONTACT_LABEL}&per_page=100&page=${page}`);
    if (!Array.isArray(data)) break;
    items.push(...data);
    if (data.length < 100) break;
  }
  return items;
}

// E-mail addresses saved for public issue #n: the "- Contact: `...`" line of every open contact issue whose title is
// exactly "Tester contact · contour#<n> · ...". Discord handles are skipped; deduped case-insensitively.
async function findRecipients(token, issueNumber) {
  const titlePrefix = `Tester contact · contour#${issueNumber} · `;
  const items = await listContactIssues(token);
  const out = [];
  const have = new Set();
  for (const item of items) {
    if (!item || typeof item.title !== 'string' || !item.title.startsWith(titlePrefix)) continue;
    const body = typeof item.body === 'string' ? item.body.replace(/\r\n?/g, '\n') : '';
    const m = /^- Contact: `([^`\n]*)`/m.exec(body);
    if (!m) continue;
    const value = m[1].trim();
    if (value.length > 254 || !EMAIL_RE.test(value)) continue;
    const key = value.toLowerCase();
    if (have.has(key)) continue;
    have.add(key);
    out.push(value);
  }
  return out;
}

/* ---------- Brevo ---------- */

async function sendBrevo(apiKey, to, mail) {
  try {
    const res = await fetch('https://api.brevo.com/v3/smtp/email', {
      method: 'POST',
      headers: {
        'api-key': apiKey,
        'Content-Type': 'application/json',
        Accept: 'application/json',
      },
      body: JSON.stringify({
        sender: SENDER,
        to: [{ email: to }],
        replyTo: SENDER,
        subject: mail.subject,
        textContent: mail.text,
      }),
      signal: AbortSignal.timeout(BREVO_TIMEOUT_MS),
    });
    if (!res.ok) {
      console.error('issue-comment: brevo', res.status);
      return false;
    }
    return true;
  } catch (e) {
    console.error('issue-comment: brevo', e && e.name ? e.name : 'error');
    return false;
  }
}

/* ---------- handler ---------- */

// Returns null when the event should be acted on, otherwise the reason it is ignored.
function ignoreReason(payload) {
  if (payload.action !== 'created') return 'action';
  const repo = payload.repository;
  if (!isPlainObj(repo) || repo.full_name !== repoName()) return 'repo';
  const comment = payload.comment;
  if (!isPlainObj(comment) || !isPlainObj(comment.user) || comment.user.login !== ownerLogin()) return 'author';
  const issue = payload.issue;
  if (!isPlainObj(issue)) return 'issue';
  if (issue.pull_request) return 'pull_request';
  if (!isPlainObj(issue.user) || issue.user.login !== ownerLogin()) return 'issue_author';
  if (typeof issue.title !== 'string' || !issue.title.startsWith(TITLE_PREFIX)) return 'not_device_report';
  if (typeof comment.body !== 'string') return 'body';
  if (comment.body.trim().startsWith(API_COMMENT_PREFIX)) return 'api_comment';
  if (REPORT_PART.test(comment.body.trim())) return 'report_part';
  if (comment.body.trim().startsWith(NOHID_CLOSE_PREFIX)) return 'nohid_close';
  return null;
}

async function handle(payload) {
  const issue = payload.issue;
  const comment = payload.comment;
  const n = issue.number;
  if (!Number.isInteger(n) || n < 1 || !Number.isInteger(comment.id)) return { status: 200, out: { ignored: 'number' } };

  const prefix = `https://github.com/${repoName()}/issues/`;
  if (typeof issue.html_url !== 'string' || !issue.html_url.startsWith(prefix)) {
    console.log(`issue-comment: #${n} skipped link`);
    return { status: 200, out: { ignored: 'link' } };
  }

  const text = plainComment(comment.body);
  if (!text) {
    console.log(`issue-comment: #${n} skipped empty`);
    return { status: 200, out: { ignored: 'empty' } };
  }

  if (seen.has(comment.id)) {
    console.log(`issue-comment: #${n} skipped duplicate`);
    return { status: 200, out: { ignored: 'duplicate' } };
  }
  seen.add(comment.id);
  if (seen.size > SEEN_MAX) seen.delete(seen.values().next().value);

  const mail = buildMail(n, text, issue.html_url);
  const brevoKey = process.env.BREVO_API_KEY;
  const contactToken = process.env.CONTOUR_CONTACT_TOKEN;

  let recipients = [];
  if (contactToken) {
    try {
      recipients = await findRecipients(contactToken, n);
    } catch (e) {
      if (!(e instanceof Reject)) console.error('issue-comment: lookup', e && e.name ? e.name : 'error');
      seen.delete(comment.id); // nothing was mailed: a redelivery may try again
      console.log(`issue-comment: #${n} skipped lookup_failed`);
      return { status: 200, out: { ok: false, error: 'lookup' } };
    }
  }

  if (!brevoKey || !contactToken) {
    console.log(`issue-comment: #${n} skipped test_mode`);
    return { status: 200, out: { test: true, recipients: recipients.length, subject: mail.subject, text: mail.text } };
  }

  if (!recipients.length) {
    console.log(`issue-comment: #${n} skipped no_recipients`);
    return { status: 200, out: { ok: true, mailed: 0, recipients: 0 } };
  }
  let mailed = 0;
  for (const to of recipients) {
    if (await sendBrevo(brevoKey, to, mail)) mailed += 1;
  }
  console.log(`issue-comment: #${n} mailed ${mailed} of ${recipients.length}`);
  if (mailed === 0) {
    seen.delete(comment.id);
    return { status: 502, out: { ok: false, error: 'brevo', mailed, recipients: recipients.length } };
  }
  return { status: 200, out: { ok: true, mailed, recipients: recipients.length } };
}

async function handler(req, res) {
  try {
    if (req.method !== 'POST') bad('method', 405);

    const secret = process.env.CONTOUR_WEBHOOK_SECRET;
    if (!secret) bad('not_configured', 503);

    const raw = await readBody(req);
    if (!signatureOk(raw, req.headers['x-hub-signature-256'], secret)) bad('signature', 401);

    const event = req.headers['x-github-event'];
    if (event === 'ping') { send(res, 200, { ok: true }); return; }
    if (event !== 'issue_comment') { send(res, 200, { ignored: 'event' }); return; }

    let payload;
    try { payload = JSON.parse(raw.toString('utf8')); } catch (e) { bad('bad_json'); }
    if (!isPlainObj(payload)) bad('bad_json');

    const why = ignoreReason(payload);
    if (why) { send(res, 200, { ignored: why }); return; }

    const result = await handle(payload);
    send(res, result.status, result.out);
  } catch (e) {
    if (e instanceof Reject) {
      send(res, e.status, { error: e.code });
    } else {
      console.error('issue-comment: unexpected', e && e.name);
      send(res, 500, { error: 'server' });
    }
  }
}

module.exports = handler;
