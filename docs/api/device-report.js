'use strict';

/*
  POST /api/device-report/ (trailing slash: docs/vercel.json has trailingSlash true) - files a DAC report from
  contoureq.app/add (v2, or legacy v1 from contoureq.app/report) as a public GitHub issue, and optionally stores
  tester contact details in an isolated private repository.

  GET /api/device-report/?usb=VVVV:PPPP&name=<USB product name> - read-only lookup for the report page.
  A rejected DAC returns { match: null, rejected } here and HTTP 422 on POST. Otherwise look for an open or closed issue.

  Plain Node (req, res), no framework helpers, no dependencies, CommonJS: the site has no package.json, so Vercel
  treats a .js file as CommonJS and needs no build step. Everything in the request is hostile input.

  Env:
    CONTOUR_REPORT_TOKEN   GitHub token that may create/comment issues in CONTOUR_REPORT_REPO.
                           Not set = test mode: the function answers what it would file and calls nothing.
    CONTOUR_REPORT_REPO    owner/name, default Chronosauros/contour.
    CONTOUR_CONTACT_TOKEN  GitHub token that may create issues in CONTOUR_CONTACT_REPO (used ONLY when contact is set).
    CONTOUR_CONTACT_REPO   owner/name, default Chronosauros/contour-dev.

  Rate limit: in memory, per function instance (5 sends per IP per hour; the lookup has its own 30 per IP per hour and
  does not count toward the 5). Best effort only - a Vercel firewall rule on /api/device-report is the durable one.
*/

const rejectedDevices = require('../shared/rejected-devices.json');
const DEFAULT_REPO = 'Chronosauros/contour';
const DEFAULT_CONTACT_REPO = 'Chronosauros/contour-dev';
const DEFAULT_OWNER_LOGIN = 'Chronosauros';
const LABEL = 'device-report';
const CONTACT_LABEL = 'tester-contact';
const { checkReplay } = require('../shared/webhid-probe.js');
const MAX_BODY = 256 * 1024;
const RATE_MAX = 5;
const RATE_WINDOW_MS = 60 * 60 * 1000;
const LOOKUP_RATE_MAX = 30;
const LOOKUP_CACHE_MS = 10 * 60 * 1000;
const LOOKUP_CACHE_MAX = 500;
const SAME_ID_MAX = 3;
const SEARCH_PAGE_SIZE = 30;
const SEARCH_PAGES_MAX = 3;
const ANSWER_MAX = 80;
const TONES = ['500', '1000', '2000', 'none'];
const GITHUB_TIMEOUT_MS = 8000;

const HEX4 = /^[0-9A-F]{4}$/;
const HEX4_ANY = /^[0-9A-Fa-f]{4}$/;
const HEX2 = /^[0-9A-Fa-f]{2}$/;
// Raw bytes, the same patterns as on the page (webhid-probe.js).
const HEX_FRAME = /^([0-9A-F]{2}( [0-9A-F]{2}){0,63})?$/;
const HEX_DESC = /^([0-9A-Fa-f]{2}( [0-9A-Fa-f]{2}){0,511})?$/;
const APP_VER_RE = /^[0-9A-Za-z][0-9A-Za-z.+_-]{0,23}$/;
const CHANNELS = ['release', 'beta', 'cn', 'perf'];
const EP_TYPES = ['ctl', 'iso', 'bulk', 'int'];
const HID_REPORT_KINDS = ['in', 'out', 'feat'];
const VERIFY_STATUSES = ['passed', 'ok', 'failed', 'readback-mismatch', 'restore-mismatch', 'error', 'skipped'];
const PII_KEYS = new Set(['contact', 'email', 'serial', 'serialnumber', 'profiles', 'credit',
  'mac', 'macaddress', 'btaddress', 'address', 'slotnames', 'path', 'filepath', 'proto']);

// Origins that may post: the site, the project's own vercel.app names (contour-lac, contour-chronosauros-projects,
// contour-git-<branch>-chronosauros-projects, contour-<id>-chronosauros-projects) and nothing else.
const ORIGIN_OK = [
  /^https:\/\/contoureq\.app$/,
  /^https:\/\/www\.contoureq\.app$/,
  /^https:\/\/contour-lac\.vercel\.app$/,
  /^https:\/\/contour(-[a-z0-9]+)*-chronosauros-projects\.vercel\.app$/,
];

class Reject extends Error {
  constructor(status, code, reason) {
    super(code);
    this.status = status;
    this.code = code;
    this.reason = reason;
  }
}
const bad = (code, status) => { throw new Reject(status || 400, code); };

/* ---------- text hygiene ---------- */

// @ (mentions), backticks (code), < > (HTML), control characters, zero-width and bidi characters.
const STRIP = /[@`<>\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]/g;
// For private contact only: strips backticks, < >, control, zero-width and bidi characters, but KEEPS @ (emails & Discord handles).
const STRIP_CONTACT = /[`<>\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]/g;

const clean = (s) => String(s).replace(/[\t\n\r]/g, ' ').replace(STRIP, '');
const cleanContact = (s) => String(s).replace(/[\t\n\r]/g, ' ').replace(STRIP_CONTACT, '').trim();
const hasUrl = (s) => /:\/\/|www\./i.test(s);

const isPlainObj = (x) => Boolean(x) && typeof x === 'object' && !Array.isArray(x);
const isStr = (x, max) => typeof x === 'string' && x.length <= max;
const isInt = (x, min, max) => Number.isInteger(x) && x >= min && x <= max;
const isNum = (x, min, max) => typeof x === 'number' && Number.isFinite(x) && x >= min && x <= max;
const absent = (x) => x === undefined || x === null;
const roundNum = (x, d) => {
  const f = Math.pow(10, d);
  return Math.round(x * f) / f;
};

// Recursively drops any forbidden PII key from arbitrary input before and alongside whitelist validation.
function stripPii(x) {
  if (Array.isArray(x)) return x.map(stripPii);
  if (!isPlainObj(x)) return x;
  const out = {};
  for (const k of Object.keys(x)) {
    const norm = k.toLowerCase().replace(/[^a-z0-9]/g, '');
    if (PII_KEYS.has(norm)) continue;
    out[k] = stripPii(x[k]);
  }
  return out;
}

/* ---------- shared field validators ---------- */

function validateCredit(rawCredit) {
  if (absent(rawCredit)) return undefined;
  if (typeof rawCredit !== 'string' || rawCredit.length > 200) bad('bad_credit');
  const raw = rawCredit.trim();
  if (!raw) return undefined;
  if (raw.length > 40) bad('bad_credit');
  const cleaned = clean(raw).trim();
  if (hasUrl(raw) || hasUrl(cleaned)) bad('bad_credit');
  return cleaned || undefined;
}

function validateContact(rawContact) {
  if (absent(rawContact)) return undefined;
  if (typeof rawContact !== 'string' || rawContact.length > 300) bad('bad_contact');
  const raw = rawContact.trim();
  if (!raw) return undefined;
  if (raw.length > 120) bad('bad_contact');
  const cleaned = cleanContact(raw);
  return cleaned || undefined;
}

// One tester answer (public): control, zero-width and bidi characters, @, backticks and < > lost, whitespace collapsed, link-like
// tokens removed, at most 80 characters. A bad answer is dropped (undefined), it never rejects the report.
function cleanAnswer(x) {
  if (typeof x !== 'string') return undefined;
  const text = clean(x.length > 1000 ? x.slice(0, 1000) : x).replace(/\s+/g, ' ').trim();
  const kept = text.split(' ').filter((tok) => tok && !hasUrl(tok)).join(' ');
  const out = kept.slice(0, ANSWER_MAX).trim();
  return out || undefined;
}

// The tester's answers { model?, makerApp?, tone? }: whitelist, anything else inside is dropped; empty = undefined.
function validateAnswers(raw) {
  if (!isPlainObj(raw)) return undefined;
  const out = {};
  const model = cleanAnswer(raw.model);
  if (model) out.model = model;
  const makerApp = cleanAnswer(raw.makerApp);
  if (makerApp) out.makerApp = makerApp;
  if (typeof raw.tone === 'string' && TONES.includes(raw.tone)) out.tone = raw.tone;
  return Object.keys(out).length ? out : undefined;
}

function validateIfaces(list) {
  if (!Array.isArray(list) || list.length > 16) bad('bad_ifaces');
  return list.map((i) => {
    if (!isPlainObj(i)) bad('bad_ifaces');
    if (!isInt(i.n, 0, 255) || !isInt(i.alt, 0, 255) || !isInt(i.cls, 0, 255) || !isInt(i.sub, 0, 255) || !isInt(i.pro, 0, 255)) bad('bad_ifaces');
    if (!Array.isArray(i.eps) || i.eps.length > 8) bad('bad_ifaces');
    const eps = i.eps.map((e) => {
      if (!isPlainObj(e)) bad('bad_ifaces');
      if (typeof e.a !== 'string' || !HEX2.test(e.a)) bad('bad_ifaces');
      if (!EP_TYPES.includes(e.t) || (e.d !== 'in' && e.d !== 'out') || !isInt(e.m, 0, 65535)) bad('bad_ifaces');
      return { a: e.a.toUpperCase(), t: e.t, d: e.d, m: e.m };
    });
    return { n: i.n, alt: i.alt, cls: i.cls, sub: i.sub, pro: i.pro, eps };
  });
}

function validateHidV2(list) {
  if (!Array.isArray(list) || list.length > 16) bad('bad_hid');
  return list.map((item) => {
    if (!isPlainObj(item)) bad('bad_hid');
    // Shape A: Android HID report descriptor { i: int(0..255), desc: string(<= 2048) }
    if (!absent(item.i) || !absent(item.desc)) {
      if (!isInt(item.i, 0, 255) || !isStr(item.desc, 2048) || !HEX_DESC.test(item.desc)) bad('bad_hid');
      return { i: item.i, desc: item.desc };
    }
    // Shape B: WebHID collection summary { page: HEX4, usage: HEX4, reports: [...] }
    if (typeof item.page === 'string' && HEX4_ANY.test(item.page) &&
        typeof item.usage === 'string' && HEX4_ANY.test(item.usage) &&
        Array.isArray(item.reports) && item.reports.length <= 32) {
      const reports = item.reports.map((rep) => {
        if (!isPlainObj(rep) || !HID_REPORT_KINDS.includes(rep.kind)) bad('bad_hid');
        if (!isInt(rep.id, 0, 255) || !isInt(rep.bytes, 0, 65535)) bad('bad_hid');
        const outRep = { kind: rep.kind, id: rep.id, bytes: rep.bytes };
        if (!absent(rep.pages)) {
          if (!Array.isArray(rep.pages) || rep.pages.length > 8) bad('bad_hid');
          outRep.pages = rep.pages.map((pg) => {
            if (typeof pg !== 'string' || !HEX4_ANY.test(pg)) bad('bad_hid');
            return pg.toUpperCase();
          });
        }
        return outRep;
      });
      return { page: item.page.toUpperCase(), usage: item.usage.toUpperCase(), reports };
    }
    bad('bad_hid');
  });
}

// Describe the failed probe limit without echoing any submitted value.
function checkRange(check, value, min, max, field, errCode = 'bad_probe') {
  if (check(value, min, max)) return;
  if (errCode !== 'bad_probe' || typeof value !== 'number') bad(errCode);
  const type = check === isInt ? 'an integer' : 'a number';
  throw new Reject(400, errCode, `${field} must be ${type} from ${min} to ${max}`);
}

function validateBand(b, errCode, allowEnabled, path = '') {
  if (!isPlainObj(b)) bad(errCode);
  checkRange(isInt, b.i, 0, 31, path + '.i', errCode);
  if (typeof b.type !== 'string' || b.type.length < 1 || b.type.length > 24) bad(errCode);
  const type = clean(b.type).trim();
  if (!type || !/^[A-Za-z0-9_-]{1,24}$/.test(type)) bad(errCode);
  checkRange(isNum, b.f, 0, 4294967295, path + '.f', errCode);
  checkRange(isNum, b.g, -1000, 1000, path + '.g', errCode);
  checkRange(isNum, b.q, 0, 100000, path + '.q', errCode);
  const out = {
    i: b.i,
    type,
    f: Number.isInteger(b.f) ? b.f : roundNum(b.f, 3),
    g: roundNum(b.g, 3),
    q: roundNum(b.q, 4),
  };
  if (allowEnabled && !absent(b.enabled)) {
    if (typeof b.enabled !== 'boolean') bad(errCode);
    out.enabled = b.enabled;
  }
  return out;
}

function validateProbeV2(p) {
  if (!isPlainObj(p)) bad('bad_probe');
  if (typeof p.family !== 'string' || p.family.length < 1 || p.family.length > 32) bad('bad_probe');
  const family = clean(p.family).trim();
  if (!family || hasUrl(p.family)) bad('bad_probe');

  const out = { family };

  if (p.firmware === null) {
    out.firmware = null;
  } else if (p.firmware !== undefined) {
    if (!isStr(p.firmware, 32)) bad('bad_probe');
    const fw = clean(p.firmware).trim();
    out.firmware = fw || null;
  }

  if (p.slot === null) {
    out.slot = null;
  } else if (p.slot !== undefined) {
    if (typeof p.slot === 'number') {
      checkRange(isInt, p.slot, 0, 255, 'probe.slot');
      out.slot = p.slot;
    } else if (isPlainObj(p.slot)) {
      checkRange(isInt, p.slot.index, 0, 255, 'probe.slot.index');
      const slotObj = { index: p.slot.index };
      if (p.slot.label === null) {
        slotObj.label = null;
      } else if (p.slot.label !== undefined) {
        if (!isStr(p.slot.label, 32)) bad('bad_probe');
        slotObj.label = clean(p.slot.label).trim() || null;
      }
      out.slot = slotObj;
    } else {
      bad('bad_probe');
    }
  }

  if (p.preampDb === null) {
    out.preampDb = null;
  } else if (p.preampDb !== undefined) {
    checkRange(isNum, p.preampDb, -128, 32, 'probe.preampDb');
    out.preampDb = roundNum(p.preampDb, 3);
  }

  if (p.bandCount === null) {
    out.bandCount = null;
  } else if (p.bandCount !== undefined) {
    checkRange(isInt, p.bandCount, 0, 32, 'probe.bandCount');
    out.bandCount = p.bandCount;
  }

  if (!absent(p.bands)) {
    if (!Array.isArray(p.bands)) bad('bad_probe');
    checkRange(isInt, p.bands.length, 0, 32, 'probe.bands.length');
    out.bands = p.bands.map((b, i) => validateBand(b, 'bad_probe', true, `probe.bands[${i}]`));
  }

  if (!Array.isArray(p.frames) || p.frames.length > 64) bad('bad_probe');
  out.frames = p.frames.map((f) => {
    if (!isPlainObj(f)) bad('bad_probe');
    if (!isStr(f.tx, 256) || !isStr(f.rx, 256) || !HEX_FRAME.test(f.tx) || !HEX_FRAME.test(f.rx)) bad('bad_probe');
    const frame = {};
    if (!absent(f.op)) {
      if (!isStr(f.op, 32)) bad('bad_probe');
      const op = clean(f.op).trim();
      if (op) frame.op = op;
    }
    frame.tx = f.tx;
    frame.rx = f.rx;
    return frame;
  });

  // Free-text findings of the app (e.g. the TestWatch line): at most 8 strings of 1-120 characters, as the page schema checks them.
  if (!absent(p.notes)) {
    if (!Array.isArray(p.notes) || p.notes.length > 8) bad('bad_probe');
    out.notes = p.notes.map((n) => {
      if (typeof n !== 'string' || n.length < 1 || n.length > 120) bad('bad_probe');
      const note = clean(n).trim();
      if (!note || hasUrl(n) || hasUrl(note)) bad('bad_probe');
      return note;
    });
  }

  return out;
}

function validateVerifyV2(v) {
  if (absent(v)) return undefined;
  if (!isPlainObj(v)) bad('bad_verify');
  if (!VERIFY_STATUSES.includes(v.status)) bad('bad_verify');
  if (typeof v.replugTested !== 'boolean') bad('bad_verify');

  const checkNullableBool = (x) => {
    if (absent(x)) return null;
    if (typeof x !== 'boolean') bad('bad_verify');
    return x;
  };

  const out = { status: v.status };
  if (!absent(v.testBand)) out.testBand = validateBand(v.testBand, 'bad_verify', false);
  out.readbackMatch = checkNullableBool(v.readbackMatch);
  out.replugTested = v.replugTested;
  out.persistedAfterReplug = checkNullableBool(v.persistedAfterReplug);
  out.restoredMatch = checkNullableBool(v.restoredMatch);
  return out;
}

// One side of the unplug check: { [slot], preampDb, bands } as read from the DAC; null/absent = it could not be read.
// Whitelist: slot only on "after"; absent slot/preampDb stay absent, null stays null.
function validateReplugSide(s, withSlot) {
  if (absent(s)) return null;
  if (!isPlainObj(s) || !Array.isArray(s.bands) || s.bands.length > 32) bad('bad_replug');
  const out = {};
  if (withSlot) {
    if (s.slot === null) out.slot = null;
    else if (s.slot !== undefined) {
      if (!isInt(s.slot, 0, 255)) bad('bad_replug');
      out.slot = s.slot;
    }
  }
  if (s.preampDb === null) out.preampDb = null;
  else if (s.preampDb !== undefined) {
    if (!isNum(s.preampDb, -128, 128)) bad('bad_replug');
    out.preampDb = roundNum(s.preampDb, 3);
  }
  out.bands = s.bands.map((b) => validateBand(b, 'bad_replug', true));
  return out;
}

// The unplug check of the app: { kept, sent, after, note? }. Anything else inside is dropped.
function validateReplugV2(v) {
  if (absent(v)) return undefined;
  if (!isPlainObj(v)) bad('bad_replug');
  if (typeof v.kept !== 'boolean') bad('bad_replug');
  const out = { kept: v.kept, sent: validateReplugSide(v.sent, false), after: validateReplugSide(v.after, true) };
  if (!absent(v.note)) {
    if (typeof v.note !== 'string' || v.note.length < 1 || v.note.length > 120) bad('bad_replug');
    const note = clean(v.note).trim();
    if (!note || hasUrl(v.note) || hasUrl(note)) bad('bad_replug');
    out.note = note;
  }
  return out;
}

function validateEnvV2(env, src) {
  if (!isPlainObj(env)) bad('bad_env');
  if (src === 'web') {
    if (typeof env.browser !== 'string' || env.browser.length < 1 || env.browser.length > 80) bad('bad_browser');
    const browser = clean(env.browser).trim();
    if (!browser) bad('bad_browser');
    return { browser };
  }
  if (typeof env.phone !== 'string' || env.phone.length < 1 || env.phone.length > 80) bad('bad_phone');
  if (typeof env.android !== 'string' || env.android.length < 1 || env.android.length > 16) bad('bad_android');
  if (!isInt(env.sdk, 1, 99)) bad('bad_sdk');
  if (typeof env.app !== 'string' || !APP_VER_RE.test(env.app)) bad('bad_app');
  if (!CHANNELS.includes(env.channel)) bad('bad_channel');
  const out = {
    phone: clean(env.phone),
    android: clean(env.android),
    sdk: env.sdk,
    app: env.app,
    channel: env.channel,
  };
  if (!absent(env.ver)) {
    if (!isStr(env.ver, 32)) bad('bad_ver');
    const ver = clean(env.ver).trim();
    if (ver) out.ver = ver;
  }
  return out;
}

/* ---------- validation (v1 & v2) ---------- */

function validateV1(r, credit) {
  const src = absent(r.src) ? 'app' : r.src;
  if (src !== 'app' && src !== 'web') bad('bad_src');

  if (!isStr(r.name, 64) || hasUrl(r.name)) bad('bad_name');
  if (!absent(r.maker) && (!isStr(r.maker, 64) || hasUrl(r.maker))) bad('bad_maker');
  if (typeof r.vid !== 'string' || typeof r.pid !== 'string' || !HEX4.test(r.vid) || !HEX4.test(r.pid)) bad('bad_hex');
  if (typeof r.eq !== 'string' || r.eq.length < 1 || r.eq.length > 64) bad('bad_eq');

  const out = { v: 1, src, name: clean(r.name), vid: r.vid, pid: r.pid, eq: clean(r.eq) };
  if (!absent(r.maker) && r.maker !== '') out.maker = clean(r.maker);
  if (credit) out.credit = credit;

  if (src === 'web') {
    if (!Array.isArray(r.ifaces) || r.ifaces.length !== 0) bad('bad_ifaces');
    if (typeof r.browser !== 'string' || r.browser.length < 1 || r.browser.length > 64) bad('bad_browser');
    out.ifaces = [];
    out.browser = clean(r.browser);
    return { version: 1, v1: out, vid: out.vid, pid: out.pid, usbName: out.name, credit };
  }

  if (!absent(r.ver)) {
    if (!isStr(r.ver, 32)) bad('bad_ver');
    out.ver = clean(r.ver);
  }
  out.ifaces = validateIfaces(r.ifaces);
  if (typeof r.phone !== 'string' || r.phone.length < 1 || r.phone.length > 80) bad('bad_phone');
  if (typeof r.android !== 'string' || r.android.length < 1 || r.android.length > 16) bad('bad_android');
  if (!isInt(r.sdk, 1, 99)) bad('bad_sdk');
  if (typeof r.app !== 'string' || !APP_VER_RE.test(r.app)) bad('bad_app');
  if (!CHANNELS.includes(r.channel)) bad('bad_channel');
  out.phone = clean(r.phone);
  out.android = clean(r.android);
  out.sdk = r.sdk;
  out.app = r.app;
  out.channel = r.channel;
  return { version: 1, v1: out, vid: out.vid, pid: out.pid, usbName: out.name, credit };
}

function validateV2(r, credit) {
  if (r.src !== 'web' && r.src !== 'app') bad('bad_src');
  const u = r.usb;
  if (!isPlainObj(u)) bad('bad_usb');
  if (typeof u.vid !== 'string' || typeof u.pid !== 'string' || !HEX4.test(u.vid) || !HEX4.test(u.pid)) bad('bad_hex');
  if (!isStr(u.name, 64) || hasUrl(u.name)) bad('bad_name');
  if (!absent(u.maker) && (!isStr(u.maker, 64) || hasUrl(u.maker))) bad('bad_maker');
  if (!absent(u.bcd) && !isStr(u.bcd, 16)) bad('bad_bcd');
  if (typeof u.eqControl !== 'string' || u.eqControl.length < 1 || u.eqControl.length > 64) bad('bad_eq');
  const eqControl = clean(u.eqControl).trim();
  if (!eqControl) bad('bad_eq');

  const usb = {
    vid: u.vid,
    pid: u.pid,
    name: clean(u.name),
  };
  if (!absent(u.maker) && u.maker !== '') {
    const maker = clean(u.maker).trim();
    if (maker) usb.maker = maker;
  }
  if (!absent(u.bcd) && u.bcd !== '') {
    const bcd = clean(u.bcd).trim();
    if (!bcd || hasUrl(u.bcd)) bad('bad_bcd');
    usb.bcd = bcd;
  }
  usb.eqControl = eqControl;
  if (!absent(u.ifaces)) usb.ifaces = validateIfaces(u.ifaces);
  if (!absent(u.hid)) usb.hid = validateHidV2(u.hid);

  const probe = validateProbeV2(r.probe);
  const verify = validateVerifyV2(r.verify);
  const replug = r.src === 'app' ? validateReplugV2(r.replug) : undefined; // the unplug check exists only in app reports
  const answers = validateAnswers(r.answers);
  const env = validateEnvV2(r.env, r.src);

  // Public machine-readable object: NEVER carries credit, contact, email, serial, serialNumber or profiles.
  const report = { v: 2, src: r.src, usb, probe };
  if (verify !== undefined) report.verify = verify;
  if (r.src === 'app' && r.trial && typeof r.trial === 'object') {
    const trial = {};
    for (const k of ['build', 'sendBuild', 'coldBuild', 'slot']) {
      if (Number.isSafeInteger(r.trial[k]) && r.trial[k] >= 0) trial[k] = r.trial[k];
    }
    if (typeof r.trial.ver === 'string' && /^[0-9][0-9A-Za-z.+_-]{0,31}$/.test(r.trial.ver)) trial.ver = r.trial.ver;
    for (const k of ['attempt', 'unit', 'sendUnit', 'coldUnit', 'before', 'test', 'back', 'restore', 'restored']) {
      if (typeof r.trial[k] === 'string' && /^[0-9a-f]{32,74}$/.test(r.trial[k])) trial[k] = r.trial[k];
    }
    for (const k of ['sendFw', 'coldFw']) {
      if (typeof r.trial[k] === 'string' && /^[0-9]{1,6}\.[0-9]{1,6}$/.test(r.trial[k])) trial[k] = r.trial[k];
    }
    if (['same', 'none', 'changed'].includes(r.trial.unitCheck)) trial.unitCheck = r.trial.unitCheck;
    report.trial = trial;
  }
  if (replug !== undefined) report.replug = replug;
  if (answers !== undefined) report.answers = answers;
  report.env = env;
  if (r.replay !== undefined) {
    try { report.replay = checkReplay(r.replay); }
    catch { bad('bad_replay'); }
  }

  return { version: 2, v2: report, vid: usb.vid, pid: usb.pid, usbName: usb.name, credit };
}

function validateRequest(body) {
  if (!isPlainObj(body.report)) bad('bad_report');
  const rawCredit = !absent(body.credit) ? body.credit : body.report.credit;
  const credit = validateCredit(rawCredit);
  const contact = validateContact(body.contact);

  const stripped = stripPii(body.report);
  if (stripped.v === 1) return { ...validateV1(stripped, credit), contact };
  if (stripped.v === 2) return { ...validateV2(stripped, credit), contact };
  bad('bad_version');
}

// Both request paths supply the same cleaned USB name used for issue matching.
function deviceRejection(vid, pid, usbName) {
  const usb = vid + ':' + pid;
  const entries = rejectedDevices.filter((entry) => entry.usb === usb);
  const match = entries.find((entry) => entry.name !== null && clean(entry.name) === usbName)
    || entries.find((entry) => entry.name === null);
  if (!match) return null;
  const issue = match.issues[0];
  return { reason: match.reason, issue, issueUrl: `https://github.com/${DEFAULT_REPO}/issues/${issue}` };
}

/* ---------- issue formatting ---------- */

const titleNameFrom = (usbName, vid, pid) => (usbName.replace(/\s+/g, ' ').trim() || vid + ':' + pid);
const fence = (text) => '```text\n' + text + '\n```';
const code = (s) => '`' + s + '`';

// Escapes any backticks or angle brackets inside serialized JSON so it can never break out of ```json or </details>.
function safeJsonBlock(obj) {
  const raw = JSON.stringify(obj, null, obj.replay ? 0 : 2)
    .replace(/`/g, '\\u0060')
    .replace(/</g, '\\u003c')
    .replace(/>/g, '\\u003e');
  return '<details><summary>Machine-readable report (v2)</summary>\n\n```json\n' + raw + '\n```\n\n</details>';
}

function ifaceLine(i) {
  const eps = i.eps.map((e) => `, ${e.t} ${e.d} 0x${e.a} ${e.m}`).join('');
  return `IF ${i.n} alt ${i.alt}: class ${i.cls}/${i.sub}/${i.pro}${eps}`;
}

// v1 formatting (preserved for backward compatibility)
function plainTextV1(n) {
  const L = [];
  L.push('Device report: ' + titleNameFrom(n.name, n.vid, n.pid));
  L.push('Name: ' + n.name);
  if (n.maker) L.push('Maker: ' + n.maker);
  L.push('USB ID: ' + n.vid + ':' + n.pid);
  L.push('USB name: "' + n.name + '"');
  L.push('EQ control: ' + n.eq);
  if (n.src === 'web') {
    L.push('Browser: ' + n.browser);
  } else {
    L.push('Phone: ' + n.phone + ', Android ' + n.android);
    L.push('Contour: ' + n.app + ' (' + n.channel + ')');
    if (n.ifaces.length) {
      L.push('Interfaces:');
      n.ifaces.forEach((i) => L.push(ifaceLine(i)));
    } else {
      L.push('Interfaces: none');
    }
  }
  return L.join('\n');
}

function buildIssueV1(n) {
  const web = n.src === 'web';
  const sections = [
    ['Device name', code(n.name.trim() || 'unknown')],
    ['VID:PID', code(n.vid + ':' + n.pid)],
    ['USB product name, exactly as shown', code('"' + n.name + '"')],
    ['How the compatibility page lists it', 'not listed'],
    ['App', web ? 'Not applicable (sent from the website)' : code('Contour ' + n.app + ' (' + n.channel + ')')],
    ['Phone and Android version', web ? 'Computer: ' + code(n.browser) : code(n.phone + ', Android ' + n.android)],
    ['What went wrong', web ? 'Sent from contoureq.app/add on a computer.' : 'Sent from Contour: the DAC shows NEW DAC.'],
    ['Logs (optional)', fence(plainTextV1(n))],
  ];
  if (n.credit) sections.push(['Credit', code(n.credit)]);
  return {
    title: 'Device report: ' + titleNameFrom(n.name, n.vid, n.pid),
    body: sections.map(([h, v]) => '### ' + h + '\n\n' + v).join('\n\n') + '\n',
  };
}

function buildCommentV1(n) {
  const where = n.src === 'web' ? 'contoureq.app/add on a computer' : 'Contour';
  let text = 'Another report of this DAC, sent from ' + where + ':\n\n' + fence(plainTextV1(n));
  if (n.credit) text += '\n\nCredit: ' + code(n.credit);
  return text + '\n';
}

// v2 formatting
const chipCheckNotRun = (probe) => Array.isArray(probe.notes) && probe.notes.includes('chip check not run in the app');

function formatChipSummary(probe) {
  if (probe && probe.family === 'none' && chipCheckNotRun(probe)) return 'not checked';
  if (!probe || probe.family === 'none') return code('none') + ' (new or unrecognised chip)';
  let s = code(probe.family);
  if (probe.firmware) s += ' · firmware ' + code(probe.firmware);
  return s;
}

function formatSlotSummary(slot) {
  if (absent(slot)) return null;
  if (typeof slot === 'number') return 'slot ' + code(String(slot));
  if (slot.label) return 'slot ' + code(slot.index + ' (' + slot.label + ')');
  return 'slot ' + code(String(slot.index));
}

function formatReadEqSummary(probe) {
  if (!probe) return 'not read';
  const parts = [];
  if (typeof probe.bandCount === 'number') parts.push(probe.bandCount + (probe.bandCount === 1 ? ' band' : ' bands'));
  else if (Array.isArray(probe.bands)) parts.push(probe.bands.length + (probe.bands.length === 1 ? ' band' : ' bands'));
  if (typeof probe.preampDb === 'number') parts.push('preamp ' + code((probe.preampDb > 0 ? '+' : '') + probe.preampDb + ' dB'));
  const sl = formatSlotSummary(probe.slot);
  if (sl) parts.push(sl);
  return parts.length ? parts.join(' · ') : 'not read';
}

// hideReplug: the report carries an unplug check, which has its own line; the replug words belonged to the TEST EQ write, which is not what was unplugged.
function formatVerifySummary(verify, hideReplug) {
  if (!verify) return 'not run';
  const details = [];
  if (verify.readbackMatch !== null) details.push(verify.readbackMatch ? 'read-back match' : 'read-back mismatch');
  if (hideReplug) {
    // no replug wording
  } else if (verify.replugTested) {
    if (verify.persistedAfterReplug === true) details.push('persisted after replug');
    else if (verify.persistedAfterReplug === false) details.push('volatile across replug');
    else details.push('replug result unknown');
  } else {
    details.push('replug skipped');
  }
  if (verify.restoredMatch !== null) details.push(verify.restoredMatch ? 'original restored' : 'restore mismatch');
  return code(verify.status) + (details.length ? ' (' + details.join(', ') + ')' : '');
}

function formatSourceSummary(r) {
  if (r.src === 'web') return 'Web (contoureq.app/add) · ' + code(r.env.browser);
  return code('Contour ' + (r.env.ver || r.env.app) + ' (' + r.env.channel + ')') + ' · ' + code(r.env.phone + ', Android ' + r.env.android + ' (SDK ' + r.env.sdk + ')');
}

// One side of the unplug check in the Summary line: "10 bands, preamp `-6 dB`, slot `3`".
function formatReplugSide(side) {
  const parts = [side.bands.length + (side.bands.length === 1 ? ' band' : ' bands')];
  if (typeof side.preampDb === 'number') parts.push('preamp ' + code((side.preampDb > 0 ? '+' : '') + side.preampDb + ' dB'));
  if (typeof side.slot === 'number') parts.push('slot ' + code(String(side.slot)));
  return parts.join(', ');
}

function formatReplugSummary(replug) {
  const parts = [
    !replug.after ? 'EQ state unknown after unplugging' : replug.kept ? 'EQ stayed after unplugging' : 'EQ lost after unplugging',
    replug.sent ? 'sent: ' + formatReplugSide(replug.sent) : 'sent: not kept',
    replug.after ? 'after: ' + formatReplugSide(replug.after) : 'after: not read',
  ];
  if (replug.note) parts.push(code(replug.note));
  return parts.join(' · ');
}

const bandCell = (b) => {
  if (!b) return '-';
  return code(b.type + ' ' + b.f + ' Hz ' + (b.g > 0 ? '+' : '') + b.g + ' dB Q ' + b.q + (b.enabled === false ? ' (off)' : ''));
};

// "### Unplug check" + one row per band index present in either list; '' when there is nothing to tabulate.
function replugTableV2(replug) {
  const sent = new Map();
  const after = new Map();
  ((replug.sent && replug.sent.bands) || []).forEach((b) => { if (!sent.has(b.i)) sent.set(b.i, b); });
  ((replug.after && replug.after.bands) || []).forEach((b) => { if (!after.has(b.i)) after.set(b.i, b); });
  const idx = [...new Set([...sent.keys(), ...after.keys()])].sort((a, b) => a - b);
  if (!idx.length) return '';
  const rows = idx.map((i) => '| ' + i + ' | ' + bandCell(sent.get(i)) + ' | ' + bandCell(after.get(i)) + ' |');
  return '### Unplug check\n\n' + ['| Band | Sent | After unplugging |', '| --- | --- | --- |'].concat(rows).join('\n');
}

/* ---------- why a report has no EQ read ---------- */

// A report is "not read" when it has no bands. Why (the same words and rules as docs/shared/device-report.js notReadReason):
//   unknown   chip family none and the USB EQ control is an HID control ("HID" / "HID · N-byte reports")
//   buttons   the app said "Buttons only", or a computer report whose HID collections are all Consumer-page (000C) short reports
//   noAnswer  a known family but no bands, app report
//   web       a computer report of a known family that did not answer over WebHID
//   nohid     an app report of chip family none whose USB EQ control is "No HID interface" (owner's decision 09.12.2026: every Contour DAC changes its
//             EQ over an HID interface, so it cannot be added unless its maker adds EQ in a firmware update; the API closes the issue, see file())
// Anything else has no reason: null.
function hasBands(probe) {
  return Boolean(probe) && ((Array.isArray(probe.bands) && probe.bands.length > 0) || (typeof probe.bandCount === 'number' && probe.bandCount > 0));
}

function isButtonsOnlyHid(hid) {
  if (!Array.isArray(hid) || !hid.length) return false;
  return hid.every((c) => isPlainObj(c) && c.page === '000C' && Array.isArray(c.reports) &&
    c.reports.every((rep) => rep.bytes < 16 && (!Array.isArray(rep.pages) || rep.pages.every((pg) => pg === '000C'))));
}

function notReadReason(r) {
  if (!r || !r.probe || hasBands(r.probe)) return null;
  // a DAC under test (a known record, or one added with ADD TO CONTOUR) sends its unplug check, not a chip read: no reason applies
  if (r.replug) return null;
  // the app never ran the chip check (a known DAC under test keeps only its USB identity): the chip is not unknown, it was not asked
  if (chipCheckNotRun(r.probe)) return null;
  const family = r.probe.family;
  const eq = r.usb && r.usb.eqControl;
  if (eq === 'Buttons only') return { code: 'buttons' };
  if (r.src === 'web') {
    if (family === 'none') return isButtonsOnlyHid(r.usb && r.usb.hid) ? { code: 'buttons' } : { code: 'unknown' };
    const pipe = family === 'Moondrop gen 1' || (Array.isArray(r.probe.notes) && r.probe.notes.includes('moondrop-gen1-control-pipe'));
    return { code: 'web', reason: pipe ? 'Moondrop first-generation chip, control pipe only' : 'no answer over WebHID' };
  }
  if (family === 'none') {
    if (eq === 'No HID interface') return { code: 'nohid' };
    return typeof eq === 'string' && eq.startsWith('HID') ? { code: 'unknown' } : null;
  }
  return { code: 'noAnswer' };
}

function whyNotReadLine(r) {
  const why = notReadReason(r);
  if (!why) return null;
  const head = '- **Why not read:** ';
  if (why.code === 'unknown') return head + 'chip family unknown. Next: maker app or tool (' + (r.answers && r.answers.makerApp ? "tester's answer above" : 'ask the tester') + ').';
  if (why.code === 'buttons') return head + 'playback buttons only, no EQ interface. Next: close as not planned unless a maker app shows EQ.';
  if (why.code === 'nohid') return head + 'no HID interface. Next: close as not planned unless a maker app shows EQ (' + (r.answers && r.answers.makerApp ? "tester's answer above" : 'ask the tester') + ').';
  if (why.code === 'noAnswer') return head + r.probe.family + ' shape, no answer. Next: a second report with headphones plugged in.';
  return head + 'web only (' + why.reason + '). Next: a report from the Android app.';
}

function answerLines(a) {
  const lines = [];
  if (!a) return lines;
  if (a.model) lines.push('- **Model (tester):** ' + code(a.model));
  if (a.makerApp) lines.push('- **Maker app with EQ (tester):** ' + code(a.makerApp));
  if (a.tone === 'none') lines.push('- **Tone check:** no difference');
  else if (a.tone) lines.push('- **Tone check:** ' + code(a.tone + ' Hz') + ' clearly quieter');
  return lines;
}

// "#7 (open), #4 (closed, not planned)": the other issues with this USB ID (another product name), most recent first, up to 3.
function sameIdText(items) {
  return items.slice(0, SAME_ID_MAX).map((i) => '#' + i.number + ' (' + (i.state === 'closed'
    ? 'closed' + (i.state_reason === 'not_planned' ? ', not planned' : i.state_reason === 'completed' ? ', completed' : '')
    : 'open') + ')').join(', ');
}

function summaryLinesV2(r, credit, sameId) {
  const u = r.usb;
  const devLabel = code(u.name.trim() || 'unknown') + (u.maker ? ' (' + code(u.maker) + ')' : '');
  const usbIdLabel = code(u.vid + ':' + u.pid) + (u.bcd ? ' · bcdDevice ' + code(u.bcd) : '');
  const lines = [
    '- **Device:** ' + devLabel,
    '- **USB ID:** ' + usbIdLabel,
    '- **USB product name:** ' + code('"' + u.name + '"'),
    '- **EQ control:** ' + code(u.eqControl),
    '- **Chip family:** ' + formatChipSummary(r.probe),
    '- **Read EQ' + (r.replug ? ' (before the write test)' : '') + ':** ' + formatReadEqSummary(r.probe),
    '- **Safe write test:** ' + formatVerifySummary(r.verify, Boolean(r.replug)),
  ];
  if (r.replug) lines.push('- **Unplug check:** ' + formatReplugSummary(r.replug));
  answerLines(r.answers).forEach((l) => lines.push(l));
  const why = whyNotReadLine(r);
  if (why) lines.push(why);
  if (sameId && sameId.length) lines.push('- **Same USB ID as:** ' + sameIdText(sameId));
  lines.push('- **Source:** ' + formatSourceSummary(r));
  if (credit) lines.push('- **Credit:** ' + code(credit));
  return lines.join('\n');
}

const replugSectionV2 = (r) => {
  const table = r.replug ? replugTableV2(r.replug) : '';
  return table ? [table] : [];
};

function buildIssueV2(r, credit, sameId) {
  const tName = titleNameFrom(r.usb.name, r.usb.vid, r.usb.pid);
  const body = [
    '### Summary',
    summaryLinesV2(r, credit, sameId),
    ...replugSectionV2(r),
    '### USB product name, exactly as shown\n\n' + code('"' + r.usb.name + '"'),
    safeJsonBlock(r),
  ].join('\n\n') + '\n';
  return { title: 'Device report: ' + tName, body };
}

function buildCommentV2(r, credit) {
  const where = r.src === 'web' ? 'contoureq.app/add on a computer' : 'Contour';
  return [
    'Another report of this DAC, sent from ' + where + ':',
    '### Summary\n\n' + summaryLinesV2(r, credit),
    ...replugSectionV2(r),
    safeJsonBlock(r),
  ].join('\n\n') + '\n';
}

function buildPublicIssue(parsed, sameId) {
  return parsed.version === 1 ? buildIssueV1(parsed.v1) : buildIssueV2(parsed.v2, parsed.credit, sameId);
}

function buildPublicComment(parsed) {
  return parsed.version === 1 ? buildCommentV1(parsed.v1) : buildCommentV2(parsed.v2, parsed.credit);
}

function buildContactIssue(pubRepo, issueRef, parsed, contact) {
  const tName = titleNameFrom(parsed.usbName, parsed.vid, parsed.pid);
  const pubUrl = `https://github.com/${pubRepo}/issues/${issueRef}`;
  const lines = [
    '### Tester contact',
    '',
    `- Public issue: ${pubUrl} (${pubRepo}#${issueRef})`,
    `- Device: ${code(tName)}`,
    `- USB ID: ${code(parsed.vid + ':' + parsed.pid)}`,
    `- USB product name: ${code('"' + parsed.usbName + '"')}`,
    `- Contact: ${code(contact)}`,
    `- Public nick: ${parsed.credit ? code(parsed.credit) : 'none'}`,
    `- Submitted: ${code(new Date().toISOString())}`,
    '',
    'Delete after release or on request.',
  ];
  return {
    title: `Tester contact · contour#${issueRef} · ${tName}`,
    body: lines.join('\n') + '\n',
  };
}

/* ---------- GitHub ---------- */

function repoName() {
  const r = process.env.CONTOUR_REPORT_REPO;
  return r && /^[\w.-]+\/[\w.-]+$/.test(r) ? r : DEFAULT_REPO;
}

function contactRepo() {
  const r = process.env.CONTOUR_CONTACT_REPO;
  return r && /^[\w.-]+\/[\w.-]+$/.test(r) ? r : DEFAULT_CONTACT_REPO;
}

// The account of the reports: only its own issues are matched.
function ownerLogin() {
  const l = process.env.CONTOUR_OWNER_LOGIN;
  return l && /^[\w-]+$/.test(l) ? l : DEFAULT_OWNER_LOGIN;
}
const isOurs = (item) => Boolean(item && item.user) && item.user.login === ownerLogin();

async function gh(token, path, init, logTag) {
  const res = await fetch('https://api.github.com' + path, {
    method: init && init.method,
    body: init && init.body,
    headers: {
      Authorization: 'Bearer ' + token,
      Accept: 'application/vnd.github+json',
      'X-GitHub-Api-Version': '2022-11-28',
      'User-Agent': 'contoureq-device-report',
      'Content-Type': 'application/json',
    },
    signal: AbortSignal.timeout(GITHUB_TIMEOUT_MS),
  });
  if (!res.ok) {
    console.error('device-report:', logTag || 'github', init && init.method ? init.method : 'GET', res.status);
    throw new Reject(502, 'github');
  }
  return res.json();
}

// A filed issue is the same DAC only when it has the same VID:PID AND the same USB product name: several real DACs share
// a VID:PID and differ only by name. The name is compared exactly (after cleaning) against either the v1/v2 USB name
// section or the v2 Summary line; an older issue without either section is matched on its title.
function sameDevice(item, usbName, title) {
  if (!item || !Number.isInteger(item.number)) return false;
  const body = typeof item.body === 'string' ? item.body.replace(/\r\n/g, '\n') : '';
  const exactVal = code('"' + usbName + '"');
  if (body.includes('### USB product name, exactly as shown')) {
    const section = '### USB product name, exactly as shown\n\n' + exactVal;
    return body.includes(section + '\n') || body.endsWith(section);
  }
  if (body.includes('- **USB product name:** ')) {
    const bullet = '- **USB product name:** ' + exactVal;
    return body.includes(bullet + '\n') || body.endsWith(bullet);
  }
  return item.title === title;
}

// True when the issue says it is about this USB ID (the Summary line or the VID:PID section the report writes), not merely mentions it.
function hasUsbId(item, vid, pid) {
  const body = typeof item.body === 'string' ? item.body.replace(/\r\n/g, '\n') : '';
  const primary = /^(?:- \*\*USB ID:\*\* |### VID:PID\n\n)`([0-9A-Fa-f]{4}:[0-9A-Fa-f]{4})`/m.exec(body);
  return Boolean(primary) && primary[1].toUpperCase() === vid + ':' + pid;
}

const stamp = (item) => (typeof item.updated_at === 'string' ? Date.parse(item.updated_at) || 0 : 0);
// Most recently updated first (items without a date keep the search order).
const byRecent = (list) => list.map((item, n) => ({ item, n })).sort((a, b) => (stamp(b.item) - stamp(a.item)) || (a.n - b.n)).map((x) => x.item);

// Open AND closed issues of this USB ID (a "duplicate" closure is skipped): { items } or null when the search failed.
async function searchIssues(token, repo, vid, pid) {
  const q = encodeURIComponent(`"${vid}:${pid}" repo:${repo} is:issue author:${ownerLogin()}`);
  const items = [];
  for (let page = 1; page <= SEARCH_PAGES_MAX; page++) {
    let data;
    try {
      data = await gh(token, `/search/issues?per_page=${SEARCH_PAGE_SIZE}&page=${page}&q=${q}`);
    } catch (e) {
      // Keep matches already found, but do not cache an incomplete search.
      return page === 1 ? null : { items, incomplete: true };
    }
    const batch = data && Array.isArray(data.items) ? data.items : [];
    items.push(...batch.filter((i) => i && Number.isInteger(i.number) && isOurs(i) && !(i.state === 'closed' && i.state_reason === 'duplicate')));
    if (batch.length < SEARCH_PAGE_SIZE || page * SEARCH_PAGE_SIZE >= data.total_count) break;
  }
  return { items };
}

// The issue to comment on: an open match, else the most recently updated closed one. Never reopens, never relabels.
function pickMatch(items, vid, pid, usbName, title) {
  const same = byRecent(items.filter((i) => hasUsbId(i, vid, pid) && sameDevice(i, usbName, title)));
  return same.find((i) => i.state !== 'closed') || same[0] || null;
}

// The other issues with the same USB ID but another product name, most recent first.
function otherSameId(items, vid, pid, usbName, title) {
  return byRecent(items.filter((i) => !sameDevice(i, usbName, title) && hasUsbId(i, vid, pid)));
}

const matchReason = (i) => (i.state === 'closed' ? (i.state_reason === 'not_planned' || i.state_reason === 'completed' ? i.state_reason : null) : null);

function extractIssueNumber(created) {
  if (created && Number.isInteger(created.number) && created.number > 0) return created.number;
  if (created && typeof created.html_url === 'string') {
    const m = /\/issues\/(\d+)(?:$|[/?#])/.exec(created.html_url);
    if (m) return Number(m[1]);
  }
  return null;
}

async function savePrivateContact(pubRepo, issueNumber, parsed) {
  const cToken = process.env.CONTOUR_CONTACT_TOKEN;
  if (!cToken) return false;
  const cRepo = contactRepo();
  const cIssue = buildContactIssue(pubRepo, issueNumber || 'unknown', parsed, parsed.contact);
  try {
    const created = await gh(cToken, `/repos/${cRepo}/issues`, {
      method: 'POST',
      body: JSON.stringify({ title: cIssue.title, body: cIssue.body, labels: [CONTACT_LABEL] }),
    }, 'contact-github');
    return Boolean(created && (typeof created.html_url === 'string' || Number.isInteger(created.number)));
  } catch (e) {
    if (!(e instanceof Reject)) console.error('device-report: contact-github', e && e.name ? e.name : 'error');
    return false;
  }
}

// "No HID interface" report (reason nohid) of a DAC with no answers.makerApp: nothing to wait for, Contour cannot reach an EQ in it (owner's decision
// 09.12.2026). The issue gets a thank-you comment and is closed as not planned. Since 23.12.2026 this comment is not e-mailed (issue-comment.js,
// NOHID_CLOSE_PREFIX): the page already shows the reason. A failure here never fails the report: the issue exists, the owner can close it by hand.
const NOHID_CLOSE_COMMENT = 'Thanks for the report! Unfortunately this DAC gives Contour no way to change its EQ: it has no control interface for it on USB, so we couldn\'t add it even with one here on the desk. If the maker updates its firmware and adds EQ on their side, we will come back to this report. Closing it as not planned until then.';

function shouldCloseNohid(parsed) {
  if (parsed.version !== 2) return false;
  const why = notReadReason(parsed.v2);
  return Boolean(why) && why.code === 'nohid' && !(parsed.v2.answers && parsed.v2.answers.makerApp);
}

async function closeNohid(token, repo, issueNumber) {
  if (issueNumber === null || issueNumber === undefined) {
    console.error('device-report: nohid-close no-issue-number');
    return;
  }
  try {
    await gh(token, `/repos/${repo}/issues/${issueNumber}/comments`, {
      method: 'POST',
      body: JSON.stringify({ body: NOHID_CLOSE_COMMENT }),
    }, 'nohid-comment');
    await gh(token, `/repos/${repo}/issues/${issueNumber}`, {
      method: 'PATCH',
      body: JSON.stringify({ state: 'closed', state_reason: 'not_planned' }),
    }, 'nohid-close');
  } catch (e) {
    if (!(e instanceof Reject)) console.error('device-report: nohid-close', e && e.name ? e.name : 'error');
  }
}

// Reserve room for Markdown within one issue/comment. Split only between frames,
// keeping the initial v2 report and numbering its continuations in posting order.
function publicParts(parsed, body) {
  const max = 60000;
  const report = parsed.v2;
  if (!report?.replay || body.length <= max) return [body];
  const prefix = body.slice(0, body.lastIndexOf('<details>'));
  const empty = { ...report, replay: { format: report.replay.format, frames: [] } };
  const sets = [[]];
  let room = max - prefix.length - safeJsonBlock(empty).length - 100;
  if (room < 0) bad('too_large', 413);
  for (const frame of report.replay.frames) {
    const size = JSON.stringify(frame).length + 1;
    if (size > room) {
      room = max - 512;
      if (size > room) bad('too_large', 413);
      sets.push([]);
    }
    sets[sets.length - 1].push(frame);
    room -= size;
  }
  return sets.map((frames, i) => {
    const replay = { format: report.replay.format, frames };
    const part = i ? { v: 2, replay } : { ...report, replay };
    return (i ? '' : prefix) + 'Replay ' + (i + 1) + '/' + sets.length + '\n\n' + safeJsonBlock(part);
  });
}

async function file(token, parsed) {
  const repo = repoName();
  const title = buildPublicIssue(parsed).title;
  const found = await searchIssues(token, repo, parsed.vid, parsed.pid);
  const existing = found ? pickMatch(found.items, parsed.vid, parsed.pid, parsed.usbName, title) : null;
  let url;
  let duplicate;
  let issueNumber;
  let issueState;
  let stateReason;

  let parts;
  if (existing) {
    parts = publicParts(parsed, buildPublicComment(parsed));
    const c = await gh(token, `/repos/${repo}/issues/${existing.number}/comments`, {
      method: 'POST',
      body: JSON.stringify({ body: parts[0] }),
    });
    url = c && typeof c.html_url === 'string' && c.html_url.startsWith('https://github.com/')
      ? c.html_url
      : `https://github.com/${repo}/issues/${existing.number}`;
    duplicate = true;
    issueNumber = existing.number;
    issueState = existing.state === 'closed' ? 'closed' : 'open';
    if (issueState === 'closed' && matchReason(existing)) stateReason = matchReason(existing);
  } else {
    const sameId = parsed.version === 2 && found ? otherSameId(found.items, parsed.vid, parsed.pid, parsed.usbName, title) : [];
    const issue = buildPublicIssue(parsed, sameId);
    parts = publicParts(parsed, issue.body);
    const created = await gh(token, `/repos/${repo}/issues`, {
      method: 'POST',
      body: JSON.stringify({ title: issue.title, body: parts[0], labels: [LABEL] }),
    });
    if (!created || typeof created.html_url !== 'string' || !created.html_url.startsWith('https://github.com/')) {
      throw new Reject(502, 'github');
    }
    url = created.html_url;
    duplicate = false;
    issueNumber = extractIssueNumber(created);
  }

  for (const body of parts.slice(1)) {
    if (!issueNumber) bad('github', 502);
    await gh(token, '/repos/' + repo + '/issues/' + issueNumber + '/comments', {
      method: 'POST', body: JSON.stringify({ body }),
    });
  }
  const out = { url, duplicate };
  if (issueNumber !== null) out.issueNumber = issueNumber;
  if (issueState) out.issueState = issueState;
  if (stateReason) out.stateReason = stateReason;
  if (parsed.contact) {
    out.contactSaved = await savePrivateContact(repo, issueNumber, parsed);
  }
  if (!existing && shouldCloseNohid(parsed)) await closeNohid(token, repo, issueNumber);
  if (!existing) lookupCache.delete(lookupKey(parsed.vid, parsed.pid, parsed.usbName));
  return out;
}

/* ---------- request plumbing ---------- */

const hits = new Map(); // ip -> [timestamps]
function rateLimited(ip) {
  const now = Date.now();
  const list = (hits.get(ip) || []).filter((t) => now - t < RATE_WINDOW_MS);
  if (list.length >= RATE_MAX) {
    hits.set(ip, list);
    return true;
  }
  list.push(now);
  hits.set(ip, list);
  if (hits.size > 5000) {
    for (const [k, v] of hits) if (!v.some((t) => now - t < RATE_WINDOW_MS)) hits.delete(k);
  }
  return false;
}

const lookupHits = new Map(); // ip -> [timestamps]; the read-only lookup has its own limit
function lookupLimited(ip) {
  const now = Date.now();
  const list = (lookupHits.get(ip) || []).filter((t) => now - t < RATE_WINDOW_MS);
  if (list.length >= LOOKUP_RATE_MAX) {
    lookupHits.set(ip, list);
    return true;
  }
  list.push(now);
  lookupHits.set(ip, list);
  if (lookupHits.size > 5000) {
    for (const [k, v] of lookupHits) if (!v.some((t) => now - t < RATE_WINDOW_MS)) lookupHits.delete(k);
  }
  return false;
}

const lookupCache = new Map(); // "VID:PID|name" -> { at, value }
const lookupKey = (vid, pid, usbName) => vid + ':' + pid + '|' + usbName;
function cacheGet(key) {
  const hit = lookupCache.get(key);
  if (!hit) return undefined;
  if (Date.now() - hit.at >= LOOKUP_CACHE_MS) { lookupCache.delete(key); return undefined; }
  return hit.value;
}
function cacheSet(key, value) {
  const now = Date.now();
  if (lookupCache.size >= LOOKUP_CACHE_MAX) {
    for (const [k, v] of lookupCache) if (now - v.at >= LOOKUP_CACHE_MS) lookupCache.delete(k);
    while (lookupCache.size >= LOOKUP_CACHE_MAX) lookupCache.delete(lookupCache.keys().next().value);
  }
  lookupCache.set(key, { at: now, value });
}

// Check the local decision before consulting the issue cache or GitHub.
async function lookup(url) {
  const usbParam = url.searchParams.get('usb');
  const m = typeof usbParam === 'string' ? /^([0-9A-Fa-f]{4}):([0-9A-Fa-f]{4})$/.exec(usbParam) : null;
  if (!m) bad('bad_usb');
  const nameParam = url.searchParams.get('name');
  if (typeof nameParam !== 'string' || nameParam.length > 64) bad('bad_name');
  const vid = m[1].toUpperCase();
  const pid = m[2].toUpperCase();
  const usbName = clean(nameParam);
  const rejected = deviceRejection(vid, pid, usbName);
  if (rejected) return { match: null, rejected };

  const token = process.env.CONTOUR_REPORT_TOKEN;
  if (!token) return { match: null, test: true };

  const key = lookupKey(vid, pid, usbName);
  const cached = cacheGet(key);
  if (cached) return cached;

  const found = await searchIssues(token, repoName(), vid, pid);
  if (!found) return { match: null }; // a GitHub failure is not cached and never an error for the page
  const hit = pickMatch(found.items, vid, pid, usbName, 'Device report: ' + titleNameFrom(usbName, vid, pid));
  const value = { match: hit ? { number: hit.number, state: hit.state === 'closed' ? 'closed' : 'open', reason: matchReason(hit) } : null };
  if (!found.incomplete) cacheSet(key, value);
  return value;
}

// A browser sends no Origin on a same-origin GET: then Sec-Fetch-Site (or, for an old browser, the Referer) has to say it is our page.
function lookupOriginOk(req) {
  const origin = req.headers.origin;
  if (typeof origin === 'string') return ORIGIN_OK.some((re) => re.test(origin));
  if (req.headers['sec-fetch-site'] === 'same-origin') return true;
  const ref = req.headers.referer;
  if (typeof ref === 'string') {
    try { return ORIGIN_OK.some((re) => re.test(new URL(ref).origin)); } catch (e) { return false; }
  }
  return false;
}

async function handleLookup(req, res) {
  try {
    if (!lookupOriginOk(req)) bad('origin', 403);
    if (lookupLimited(clientIp(req))) {
      console.warn(refusedLine(429, 'rate'));
      send(res, 429, { error: 'rate' }, { 'Retry-After': '3600' });
      return;
    }
    let url;
    try { url = new URL(req.url || '/', 'https://contoureq.app'); } catch (e) { bad('bad_url'); }
    send(res, 200, await lookup(url));
  } catch (e) {
    if (e instanceof Reject && e.status >= 400 && e.status < 500) {
      console.warn(refusedLine(e.status, e.code));
      send(res, e.status, { error: e.code });
    } else {
      // GitHub trouble or anything unexpected: the page shows nothing extra and SEND works as before
      console.error('device-report: lookup', e && e.name);
      send(res, 200, { match: null });
    }
  }
}

function clientIp(req) {
  const xff = req.headers['x-forwarded-for'];
  if (typeof xff === 'string' && xff) return xff.split(',')[0].trim();
  const real = req.headers['x-real-ip'];
  if (typeof real === 'string' && real) return real.trim();
  return (req.socket && req.socket.remoteAddress) || 'unknown';
}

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
    req.on('end', () => { if (!failed) resolve(Buffer.concat(chunks).toString('utf8')); });
    req.on('error', () => { if (!failed) { failed = true; reject(new Reject(400, 'bad_body')); } });
  });
}

function send(res, status, obj, extra) {
  res.statusCode = status;
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('Cache-Control', 'no-store');
  if (extra) for (const k of Object.keys(extra)) res.setHeader(k, extra[k]);
  res.end(JSON.stringify(obj));
}

// One log line per refused request (any 4xx), so a report rejected at SEND leaves a trace in the runtime logs. Only the error code, the status and,
// when the body parsed, src, VID:PID and app version/channel - each taken from the raw input only when it fits its strict pattern, otherwise "-".
// Never a name, phone, contact, credit or IP.
function refusedLine(status, code, body) {
  const parts = ['device-report: refused', String(status), String(code)];
  const r = isPlainObj(body) && isPlainObj(body.report) ? body.report : null;
  if (r) {
    const v2 = r.v === 2 && isPlainObj(r.usb);
    const src = (v2 ? r.src : (absent(r.src) ? 'app' : r.src));
    const usb = v2 ? r.usb : r;
    const env = v2 ? (isPlainObj(r.env) ? r.env : {}) : r;
    const app = src === 'app';
    const ver = [env.ver, env.app].find((x) => typeof x === 'string' && APP_VER_RE.test(x));
    parts.push(src === 'app' || src === 'web' ? src : '-');
    parts.push(typeof usb.vid === 'string' && typeof usb.pid === 'string' && HEX4_ANY.test(usb.vid) && HEX4_ANY.test(usb.pid) ? usb.vid.toUpperCase() + ':' + usb.pid.toUpperCase() : '-');
    parts.push(app && ver ? ver : '-');
    parts.push(app && CHANNELS.includes(env.channel) ? env.channel : '-');
  }
  return parts.join(' ');
}

async function handler(req, res) {
  if (req.method === 'GET') return handleLookup(req, res);
  let body;
  try {
    if (req.method !== 'POST') bad('method', 405);

    const origin = req.headers.origin;
    if (typeof origin !== 'string' || !ORIGIN_OK.some((re) => re.test(origin))) bad('origin', 403);

    const type = String(req.headers['content-type'] || '').toLowerCase();
    if (!type.startsWith('application/json')) bad('type', 415);

    if (rateLimited(clientIp(req))) {
      console.warn(refusedLine(429, 'rate'));
      send(res, 429, { error: 'rate' }, { 'Retry-After': '3600' });
      return;
    }

    const raw = await readBody(req);
    try { body = JSON.parse(raw); } catch (e) { bad('bad_json'); }
    if (!isPlainObj(body)) bad('bad_json');

    // Honeypot: a hidden input that people leave empty.
    if (!absent(body.website) && body.website !== '') bad('rejected');

    const parsed = validateRequest(body);
    const rejected = deviceRejection(parsed.vid, parsed.pid, parsed.usbName);
    if (rejected) {
      console.warn(refusedLine(422, 'device_rejected', body));
      send(res, 422, { error: 'device_rejected', ...rejected });
      return;
    }
    const token = process.env.CONTOUR_REPORT_TOKEN;
    if (!token) {
      const issue = buildPublicIssue(parsed);
      const out = { test: true, title: issue.title, body: issue.body };
      if (parsed.contact) {
        const preview = buildContactIssue(repoName(), 'test', parsed, parsed.contact);
        out.contactSaved = true;
        out.contactPreview = {
          repo: contactRepo(),
          title: preview.title,
          body: preview.body,
          labels: [CONTACT_LABEL],
        };
      }
      if (shouldCloseNohid(parsed)) out.closePreview = { comment: NOHID_CLOSE_COMMENT, state: 'closed', state_reason: 'not_planned' };
      send(res, 200, out);
      return;
    }
    send(res, 200, await file(token, parsed));
  } catch (e) {
    if (e instanceof Reject) {
      if (e.status >= 400 && e.status < 500) console.warn(refusedLine(e.status, e.code, body));
      send(res, e.status, { error: e.code, reason: e.reason });
    } else {
      console.error('device-report: unexpected', e && e.name);
      send(res, 500, { error: 'server' });
    }
  }
}

module.exports = handler;
