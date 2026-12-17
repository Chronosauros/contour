// node --test docs/shared/webhid-probe.test.mjs
// Mocks of WebHID HIDDevice for the four chip families; no real device is touched.
import { test } from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const require = createRequire(import.meta.url);
const HERE = path.dirname(fileURLToPath(import.meta.url));
const P = require("./webhid-probe.js");

/* ------------------------------------------------------------------ helpers ------------------------------------------------------------------ */

const hex = (b) => Array.from(b).map((x) => x.toString(16).padStart(2, "0").toUpperCase()).join(" ");
const trim0 = (a) => { const b = Array.from(a); while (b.length && b[b.length - 1] === 0) b.pop(); return b; };

function crc8(d, n) {
  let crc = 0;
  for (let i = 0; i < n; i++) { crc ^= d[i]; for (let k = 0; k < 8; k++) crc = crc & 1 ? (crc >>> 1) ^ 0x8c : crc >>> 1; }
  return crc;
}

/** One HID report: reportCount bytes, with an explicit usage page on its item when [page] is given (the high 16 bits of HIDReportItem.usages). */
const rep = (id, bytes, page) => ({ reportId: id, items: [{ reportSize: 8, reportCount: bytes, usages: page === undefined ? [] : [((page << 16) | 1) >>> 0] }] });
const col = (page, usage, inputs, outputs, children = []) => ({ usagePage: page, usage, inputReports: inputs, outputReports: outputs, featureReports: [], children });
const sameCol = (page, usage, id, bytes, itemPage) => col(page, usage, [rep(id, bytes, itemPage)], [rep(id, bytes, itemPage)]);

class MockHid extends EventTarget {
  constructor({ vendorId, productId, productName = "Test DAC", collections, handler }) {
    super();
    Object.assign(this, { vendorId, productId, productName, collections, opened: false });
    this.handler = handler || (() => null);
    this.sent = [];
    this.active = new Set();
    this.failNextRead = 0;
  }
  async open() { this.opened = true; }
  async close() { this.opened = false; }
  addEventListener(type, fn, o) { if (type === "inputreport") this.active.add(fn); super.addEventListener(type, fn, o); }
  removeEventListener(type, fn, o) { if (type === "inputreport") this.active.delete(fn); super.removeEventListener(type, fn, o); }
  async sendReport(id, data) {
    const bytes = Uint8Array.from(data);
    this.sent.push({ id, bytes });
    const replies = this.handler(id, bytes, this);
    for (const r of [].concat(replies || [])) {
      const buf = Uint8Array.from(r);
      queueMicrotask(() => { const ev = new Event("inputreport"); ev.reportId = id; ev.data = new DataView(buf.buffer); this.dispatchEvent(ev); });
    }
  }
}

const pad = (a, n) => { const o = new Uint8Array(n); o.set(a); return o; };

/* ------------------------------------------------------------------ family mocks ------------------------------------------------------------------ */

function walkPlay({ vid = 0x3302, pid = 0x1234, bands = 10, slot = 0, preamp = -3, beyond = "silent", answerPreamp = true, answerVersion = true } = {}) {
  const st = { violations: [], applied: 0, records: [], preamp, bands: [] };
  const bandLen = vid === 0x35d8 ? 0x21 : 0x18;
  for (let i = 0; i < bands; i++) {
    const r = new Uint8Array(63);
    r.set([0x80, 0x09, bandLen, 0, i, 0, 0]);
    r.set(P.computeIir(100 * (i + 1), 0, 0.75, 2, 96000), 7);
    const f = 100 * (i + 1); r[27] = f & 255; r[28] = f >> 8; r[29] = 192; r[30] = 0; r[31] = 0; r[32] = 0; r[33] = 2; r[35] = slot;
    st.records.push(r);
  }
  st.bands = st.records;
  const dev = new MockHid({
    vendorId: vid, productId: pid, collections: [sameCol(0x0c, 1, 0x4b, 63, 0xff01)],
    handler(id, d, self) {
      if (id !== 0x4b) { st.violations.push("id " + id); return null; }
      if (self.failNextRead > 0 && d[0] === 0x80 && d[1] === 0x09) { self.failNextRead--; throw new Error("usb error"); }
      if (d[0] === 0x80) {
        if (d[1] === 0x0c) return answerVersion ? pad([0x80, 0x0c, 0, 0x30, 0x2e, 0x32], 63) : null;
        if (d[1] === 0x0f) return pad([0x80, 0x0f, 0, slot], 63);
        if (d[1] === 0x23) {
          const preReg = Math.round(st.preamp * 256) & 0xffff;
          return answerPreamp ? pad([0x80, 0x23, 0, preReg & 255, (preReg >> 8) & 255], 63) : null;
        }
        if (d[1] === 0x09) {
          const i = d[4];
          if (i < bands) return st.records[i];
          // the owner's Echo-A (3302:12C5, SchemeNo11, 8 bands, 02.12.2026): asked for bands 8 and 9 it answers all the same, from past its table (bytes 7 to 35 of the reply as logged)
          if (beyond === "over-read" && (i === 8 || i === 9)) {
            const dump = i === 8
              ? "1f 00 3e 00 7d 00 fa 00 f4 01 e8 03 d0 07 a0 0f c0 00 c0 00 c0 00 00 00 02 02 00 00 00"
              : "c0 00 c0 00 c0 00 c0 00 c0 00 c0 00 00 00 00 00 00 00 00 00 c0 00 00 00 02 02 00 00 00";
            const r = new Uint8Array(63); r.set([0x80, 0x09, bandLen, 0, i, 0, 0]); r.set(dump.split(" ").map((h) => parseInt(h, 16)), 7); return r;
          }
          if (beyond === "uninit") { const r = new Uint8Array(63); r.set([0x80, 0x09, bandLen, 0, i]); r[27] = r[28] = r[29] = r[30] = r[31] = r[32] = 0xff; return r; }
          return null;
        }
        if (d[1] === 0x03) return answerPreamp ? pad([0x80, 0x03, 0, 0, st.preamp & 255], 63) : null;
        st.violations.push("read " + hex(d.subarray(0, 4)));
        return null;
      }
      if (d[0] === 0x01 && d[1] === 0x09) { const i = d[4]; st.records[i].set(d.subarray(7, 37), 7); return null; }
      if (d[0] === 0x01 && d[1] === 0x0a) { st.applied++; return null; }
      st.violations.push("write " + hex(d.subarray(0, 4)));
      return null;
    },
  });
  dev.st = st;
  return dev;
}

function ktMicro({ vid = 0x31b2, pid = 0x0999, answerBands = true, flags = true, gainReg = [0, 0, 0, 0] } = {}) {
  const st = { violations: [], regs: new Map() };
  st.regs.set(0x24, [3, 0, 0, 0]); st.regs.set(0x04, [0x31, 0x2e, 0x30, 0x2e]); st.regs.set(0x66, gainReg); if (flags) st.regs.set(0x01, [0, 2, 0, 0]);
  for (let i = 0; i < 5; i++) { st.regs.set(0x26 + 2 * i, [0, 0, 100 + i, 0]); st.regs.set(0x27 + 2 * i, [0xe8, 3, 0, 0]); }
  const dev = new MockHid({
    vendorId: vid, productId: pid, collections: [sameCol(0x0c, 1, 0x4b, 10, 0xff01)],
    handler(id, d) {
      if (id !== 0x4b) { st.violations.push("id " + id); return null; }
      const reg = d[0];
      if (d[4] === 0x52) {
        if (!answerBands && reg >= 0x26 && reg <= 0x2f) return null;
        if (!st.regs.has(reg)) return null; // a register the unit does not answer
        return pad([reg, 0, 0, 0, 0x52, 0, ...st.regs.get(reg)], 10);
      }
      if (d[4] === 0x57 && (reg === 0x26 || reg === 0x27)) { st.regs.set(reg, Array.from(d.subarray(6, 10))); return pad([reg, 0, 0, 0, 0x57, 0, 3, 0, 0, 0], 10); }
      st.violations.push(`cmd ${d[4].toString(16)} reg ${reg.toString(16)}`);
      return null;
    },
  });
  dev.st = st;
  return dev;
}

function fiioReplyFrame(seq, cmd, data) {
  const f = [0xbb, 0x0b, 0, seq, cmd, data.length, ...data];
  f.push(crc8(f, f.length), 0xee);
  return pad(f, 63);
}

function fiio({ slot = 7, count = 10, preamp = -30, answerPreamp = true, pid = 0x0999, qDrift = false } = {}) {
  const st = { violations: [], slot, count, preamp, writes: [], bands: [] };
  for (let i = 0; i < count; i++) st.bands.push({ gain: 0, freq: 100 * (i + 1), q: 100, type: 0 });
  const w16 = (v) => [(v >> 8) & 255, v & 255];
  const dev = new MockHid({
    vendorId: 0x2972, productId: pid, productName: "UNKNOWN FIIO TEST", collections: [sameCol(0x0c, 1, 7, 63, 0xff00)],
    handler(id, d, self) {
      if (id !== 7) { st.violations.push("id " + id); return null; }
      const cmd = d[4], seq = d[3], len = d[5];
      if (d[6 + len] !== crc8(d, 6 + len) || d[7 + len] !== 0xee) { st.violations.push("crc"); return null; }
      if (d[0] === 0xbb) {
        if (self.failNextRead > 0 && cmd === 0x15) { self.failNextRead--; throw new Error("usb error"); }
        if (cmd === 0x16) return fiioReplyFrame(seq, 0x16, [st.slot]);
        if (cmd === 0x18) return fiioReplyFrame(seq, 0x18, [st.count]);
        if (cmd === 0x17) return answerPreamp ? fiioReplyFrame(seq, 0x17, w16(st.preamp & 0xffff)) : null;
        if (cmd === 0x15) { const b = st.bands[d[6]]; return fiioReplyFrame(seq, 0x15, [d[6], ...w16(b.gain & 0xffff), ...w16(b.freq), ...w16(b.q), b.type]); }
        st.violations.push("get " + cmd.toString(16));
        return null;
      }
      if (d[0] === 0xaa && cmd === 0x15) {
        const i = d[6];
        const g = (d[7] << 8) | d[8];
        st.bands[i] = { gain: g > 32767 ? g - 65536 : g, freq: (d[9] << 8) | d[10], q: ((d[11] << 8) | d[12]) + (qDrift ? 1 : 0), type: d[13] };
        st.writes.push(i);
        return pad(d.subarray(0, 16), 63);
      }
      st.violations.push("set " + cmd.toString(16));
      return null;
    },
  });
  dev.st = st;
  return dev;
}

/**
 * [cape]: the JCally JM6 Pro's ids (06CB:1595, or the [vid] and [pid] given) and the version command; [eq]: "bands", "error" (-1056 in the length of every EQ reply), "echo" (the request comes back without the reply bit),
 * "empty" or "emptyN" (the Audiocular D07 of issue 45: every band acknowledged, all band fields zero, the band number at offset 13 0 or n).
 */
function gen1({ answer = true, cape = false, vid = cape ? 0x06cb : 0x35d8, pid = cape ? 0x1595 : 0x2222, eq = "bands" } = {}) {
  const st = { violations: [] };
  const dev = new MockHid({
    vendorId: vid, productId: pid, collections: [sameCol(0x0c, 1, 1, 61)],
    handler(id, d) {
      if (id !== 1) { st.violations.push("id " + id); return null; }
      if (d[4] !== 1 || d[0] !== 0 || d[1] !== 0x0d) { st.violations.push("write " + hex(d.subarray(0, 6))); return null; }
      if (!answer) return null;
      const r = new Uint8Array(61);
      if (eq === "echo") return d;
      r.set(d.subarray(0, 9)); r[4] = 0x81;
      if (cape && d[3] === 0x03) { r[1] = 4; r[9] = 1; r[13] = 2; r[17] = 3; r[21] = 4; return r; }
      if (eq === "error") { r[1] = 0xe0; r[2] = 0xfb; return r; }
      if (eq.startsWith("empty") && d[3] === 0x5a) { r[9] = 0x5a; r[37] = 1; r[41] = 1; return r; }
      if (eq.startsWith("empty") && d[3] === 0xdd) { r[9] = d[9]; if (eq === "emptyN") r[13] = d[9]; return r; }
      if (d[3] === 0x5a) { r[13] = 1; return r; }
      if (d[3] === 0xdd) { const n = d[9]; r[13] = n; r[17] = (n * 100) & 255; r[18] = (n * 100) >> 8; r[21] = 0; r[22] = 1; r[25] = 0; r[29] = n === 2 ? 0xfd : 0; r[30] = n === 2 ? 0xff : 0; r[31] = n === 2 ? 0xff : 0; return r; }
      st.violations.push("cmd " + d[3]);
      return null;
    },
  });
  dev.st = st;
  return dev;
}

const CAPE_PAIRS = [[0x06cb, 0x1594], [0x06cb, 0x1595], [0x3302, 0x33b4], [0x3302, 0x3395], [0x3302, 0x3366], [0x3302, 0x3365], [0x3302, 0x33a7]];
const FAST = { timeoutMs: 5, settleMs: 0 };
/** The Synaptics CAPE tests state the switch themselves (the seam), so they mean the same whatever CAPE_READ_TESTER is. */
const CAPE_ON = { ...FAST, capeRead: true };
const frameWritesOnly = (dev) => dev.sent.filter((s) => (s.id === 0x4b && s.bytes[0] === 0x01 && !(s.bytes.length === 10 && s.bytes[4] === 0x52)) || (s.id === 7 && s.bytes[0] === 0xaa)).map((s) => s.bytes);

/* ------------------------------------------------------------------ maths ------------------------------------------------------------------ */

test("WalkPlay biquad: PEAK -1 dB 1 kHz Q 1 at 96 kHz Q30 matches the reference", () => {
  assert.deepEqual(Array.from(P.computeIir(1000, -1, 1, 2, 96000)), [22, 89, 196, 63, 36, 222, 140, 132, 29, 152, 242, 59, 220, 33, 115, 123, 205, 14, 73, 196]);
});

test("WalkPlay biquad: 0 dB peak has b0 = 2^30 and b1 = -(-a1); an overflowing Q30 coefficient is refused", () => {
  const b = P.computeIir(1000, 0, 1, 2, 96000);
  assert.deepEqual(Array.from(b.subarray(0, 4)), [0, 0, 0, 0x40]);
  const dv = new DataView(b.buffer);
  assert.equal(dv.getInt32(4, true), -dv.getInt32(12, true));
  assert.ok(P.q30Violation(10000, 30, 0.1, 2, 96000));
  assert.throws(() => P.computeIir(10000, 30, 0.1, 2, 96000), /Q30/);
});

/* ------------------------------------------------------------------ catalog ------------------------------------------------------------------ */

// /add/ links to the stable pages generated by gen_device_pages.py.
test("KNOWN_DEVICES lists exactly the stable records of devices/*.json", () => {
  const dir = path.resolve(HERE, "../../devices");
  const files = fs.readdirSync(dir).filter((f) => f.endsWith(".json"));
  const expected = files.map(f => JSON.parse(fs.readFileSync(path.join(dir, f), "utf8")))
    .filter(d => d.stage === "stable")
    .sort((a, b) => a.id < b.id ? -1 : a.id > b.id ? 1 : 0)
    .map(d => {
      const { usb, altIds } = d.transports.find(t => t.kind === "usb-hid");
      const entry = {
        id: d.id, name: d.name, family: d.family, status: d.id === "moondrop-echo-a" ? "records-only" : "stable",
        bands: d.peqModel.stored.bands.value, vid: usb.vid, pid: usb.pid, productName: usb.productName ?? "unknown",
        matchByName: usb.matchByName, nameAliases: usb.nameAliases ?? []
      };
      if (altIds?.length) entry.altIds = altIds.map(a => ({
        ...(a.vid != null && a.vid !== usb.vid ? { vid: a.vid } : {}), pid: a.pid, productName: a.productName
      }));
      return entry;
    });
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(HERE, "known-devices.json"), "utf8")), expected);
  assert.deepEqual(P.KNOWN_DEVICES, expected);
  assert.equal(new Set(expected.map(k => k.id)).size, expected.length);
  assert.ok(!expected.some(k => k.id === "jcally-pj3"));
  for (const k of expected) {
    assert.equal(P.findKnownDevice(k.vid, k.pid, k.productName)?.id, k.id);
    for (const a of k.altIds || []) assert.equal(P.findKnownDevice(a.vid ?? k.vid, a.pid, a.productName)?.id, k.id);
  }
});

test("probe source contains no embedded model VID/PID rows", () => {
  const code = fs.readFileSync(path.join(HERE, "webhid-probe.js"), "utf8");
  assert.doesNotMatch(code, /["']?vid["']?\s*:\s*(?:0x[0-9a-f]+|[1-9][0-9]*)\s*,\s*["']?pid["']?\s*:\s*[0-9]/i);
  for (const { id } of P.KNOWN_DEVICES) assert.ok(!code.includes('"' + id + '"'), id);
});

test("findKnownDevice: by name where the record says so, by VID/PID otherwise", () => {
  assert.equal(P.findKnownDevice(0x2972, 0x0104, "anything").id, "fiio-ka15");
  assert.equal(P.findKnownDevice(0x3302, 0xc20f, "").id, "crinear-protocol-micro");
  assert.equal(P.findKnownDevice(0x31b2, 0x0113, "Chu2 DSP").id, "moondrop-chu-ii-dsp");
  assert.equal(P.findKnownDevice(0x31b2, 0x0113, "Chu2 DSP "), null);
  assert.equal(P.findKnownDevice(0x31b2, 0x0113, "chu2 dsp"), null);
  assert.equal(P.findKnownDevice(0x35d8, 0x011d, "DAWN PRO2").id, "moondrop-dawn-pro-2");
  assert.equal(P.findKnownDevice(0x35d8, 0x011d, "DAWN PRO 2"), null);
  assert.equal(P.findKnownDevice(0x3302, 0x4325, "TP65").id, "epz-tp65");
  assert.equal(P.findKnownDevice(0x3302, 0x4325, "TP66"), null);
  assert.equal(P.findKnownDevice(0x0a12, 0x4007, "RETRO NANO").id, "snowsky-retro-nano");
  assert.equal(P.findKnownDevice(0x0a12, 0x4007, "OTHER"), null);
  assert.equal(P.findKnownDevice(0x31b2, 0x0111, "KT02H20 HIFI Audio").id, "jcally-jm12");
  assert.equal(P.findKnownDevice(0x31b2, 0x0111, "Kiwi Ears-Allegro Mini").id, "kiwi-ears-allegro-mini");
  assert.equal(P.findKnownDevice(0x31b2, 0x0111, "Kiwi Ears Allegro Mini").id, "kiwi-ears-allegro-mini");
  assert.equal(P.findKnownDevice(0x31b2, 0x0111, "Something else"), null);
  assert.equal(P.findKnownDevice(0x2972, 0x9999, "FIIO KA15"), null);
  // usb.altIds: a FiiO set to UAC 1.0 has another PID; found only with its exact USB name
  for (const [pid, name, id] of [[0x0150, "JadeAudio JIEZI", "fiio-jiezi"], [0x0101, "JadeAudio JA11", "fiio-ja11"], [0x0103, "FIIO KA15", "fiio-ka15"], [0x0127, "SNOWSKY Melody", "snowsky-melody"], [0x0146, "SNOWSKY TINY A", "snowsky-tiny-a"]]) {
    assert.equal(P.findKnownDevice(0x2972, pid, name).id, id);
    for (const other of [undefined, "", name + " ", name.toLowerCase(), "FIIO KA13"]) assert.equal(P.findKnownDevice(0x2972, pid, other), null, id + " " + other);
    assert.equal(P.findKnownDevice(0x3302, pid, name), null);
  }
});

/* ------------------------------------------------------------------ blocks and gate ------------------------------------------------------------------ */

test("isDeviceBlocked: DFU interface and VID 0x0A12 (unless a record names the device)", () => {
  const dev = walkPlay();
  assert.equal(P.isDeviceBlocked(dev, null), null);
  assert.equal(P.isDeviceBlocked(dev, { hasDfu: true }), "dfu");
  assert.equal(P.isDeviceBlocked(dev, { ifaces: [{ cls: 1 }, { cls: 0xfe }] }), "dfu");
  assert.equal(P.isDeviceBlocked(dev, { ifaces: [{ cls: 1 }, { cls: 3 }] }), null);
  assert.equal(P.isDeviceBlocked({ vendorId: 0x0a12, productId: 0x1, productName: "X" }), "shared-bluetooth-vid");
  assert.equal(P.isDeviceBlocked({ vendorId: 0x0a12, productId: 0x4007, productName: "RETRO NANO" }), null);
});

test("matchFamilyGate: the four families by VID and descriptor shape", () => {
  assert.equal(P.matchFamilyGate(walkPlay()).label, "WalkPlay");
  assert.equal(P.matchFamilyGate(walkPlay({ vid: 0x35d8 })).label, "WalkPlay");
  assert.equal(P.matchFamilyGate(ktMicro()).label, "KT Micro");
  assert.equal(P.matchFamilyGate(ktMicro({ vid: 0x3302 })).label, "KT Micro");
  assert.equal(P.matchFamilyGate(fiio()).label, "FiiO");
  assert.equal(P.matchFamilyGate(gen1()).label, "Moondrop gen 1");
  assert.equal(P.matchFamilyGate(gen1({ cape: true }), undefined, true).label, "Synaptics CAPE");
  for (const [vid, pid] of CAPE_PAIRS) assert.equal(P.matchFamilyGate(gen1({ cape: true, vid, pid }), undefined, true).label, "Synaptics CAPE", hex([vid >> 8, vid & 255, pid >> 8, pid & 255]));
  for (const [vid, pid] of [[0x06cb, 0x0000], [0x06cb, 0x1596], [0x06cb, 0x00bd], [0x06cb, 0x1499], [0x06cb, 0x3395], [0x3302, 0x1594], [0x3302, 0x1595], [0x3302, 0x33a8], [0x3302, 0x3394]]) assert.equal(P.matchFamilyGate(gen1({ cape: true, vid, pid }), undefined, true), null, "another product of the vendors gets no frame");
  assert.deepEqual(P.CAPE_PAIRS, CAPE_PAIRS);
  // the switch: off through the seam, none of the seven pairs gets a family; the other 3302 families do not care
  for (const [vid, pid] of CAPE_PAIRS) assert.equal(P.matchFamilyGate(gen1({ cape: true, vid, pid }), undefined, false), null);
  assert.equal(P.matchFamilyGate(walkPlay({ vid: 0x3302, pid: 0x3395 }), undefined, false).label, "WalkPlay");
  assert.equal(P.matchFamilyGate(ktMicro({ vid: 0x3302, pid: 0x3395 }), undefined, false).label, "KT Micro");
  assert.equal(P.matchFamilyGate(gen1({ cape: true, vid: 0x3302, pid: 0x3395 })) !== null, P.CAPE_READ_TESTER, "the default follows the constant");
  const g = P.matchFamilyGate(fiio());
  assert.equal(g.reportId, 7); assert.equal(g.outputBytes, 63);
});

test("matchFamilyGate: pages - consumer wrapper accepted, any other explicit vendor page refused", () => {
  const mk = (vid, c) => ({ vendorId: vid, productId: 1, productName: "x", collections: [c] });
  // Chrome: top-level Consumer, items on 0xFF01
  assert.ok(P.matchFamilyGate(mk(0x3302, sameCol(0x0c, 1, 0x4b, 63, 0xff01))));
  // top-level Consumer, items without usages
  assert.ok(P.matchFamilyGate(mk(0x3302, sameCol(0x0c, 1, 0x4b, 63))));
  // top-level vendor 0xFF01
  assert.ok(P.matchFamilyGate(mk(0x3302, sameCol(0xff01, 1, 0x4b, 63))));
  // another explicit page on the items always refuses
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0x0c, 1, 0x4b, 63, 0xff00))), null);
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0x0c, 1, 0x4b, 63, 0x01))), null);
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0xff01, 1, 0x4b, 63, 0xff00))), null);
  // no item usages, collection on a foreign page
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0xff00, 1, 0x4b, 63))), null);
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0x01, 2, 0x4b, 63))), null);
  // wrong sizes, ids and VIDs
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0x0c, 1, 0x4b, 62, 0xff01))), null);
  assert.equal(P.matchFamilyGate(mk(0x3302, sameCol(0x0c, 1, 0x4c, 63, 0xff01))), null);
  assert.equal(P.matchFamilyGate(mk(0x1234, sameCol(0x0c, 1, 0x4b, 63, 0xff01))), null);
  // Input and Output in different collections
  assert.equal(P.matchFamilyGate(mk(0x3302, { usagePage: 0x0c, usage: 1, inputReports: [], outputReports: [], children: [col(0xff01, 1, [rep(0x4b, 63, 0xff01)], []), col(0xff01, 2, [], [rep(0x4b, 63, 0xff01)])] })), null);
  // nested collection is found
  assert.ok(P.matchFamilyGate(mk(0x3302, { usagePage: 0x0c, usage: 1, inputReports: [], outputReports: [], children: [sameCol(0xff01, 1, 0x4b, 63)] })));
  // 0x4B 10 bytes on 0x35D8 is not a KT row
  assert.equal(P.matchFamilyGate(mk(0x35d8, sameCol(0x0c, 1, 0x4b, 10, 0xff01))), null);
  // FiiO: 63 and 65 bytes, vendor pages or the Undefined Generic Desktop collection
  assert.ok(P.matchFamilyGate(mk(0x2972, sameCol(0xff00, 1, 7, 65, 0xff00))));
  assert.ok(P.matchFamilyGate(mk(0x2972, sameCol(0x01, 0, 7, 63))));
  assert.equal(P.matchFamilyGate(mk(0x2972, sameCol(0x01, 6, 7, 63))), null);
  assert.equal(P.matchFamilyGate(mk(0x2972, sameCol(0xff00, 1, 7, 64, 0xff00))), null);
  assert.equal(P.matchFamilyGate(mk(0x2972, sameCol(0x0c, 1, 7, 63, 0x01))), null);
  // gen 1 needs the Consumer page
  assert.ok(P.matchFamilyGate(mk(0x35d8, sameCol(0x0c, 1, 1, 61))));
  assert.equal(P.matchFamilyGate(mk(0x35d8, sameCol(0xff01, 1, 1, 61))), null);
});

test("matchFamilyGate: a blocked device never gets a family", () => {
  assert.equal(P.matchFamilyGate(walkPlay(), { hasDfu: true }), null);
  assert.equal(P.matchFamilyGate({ vendorId: 0x0a12, productId: 0x1, productName: "x", collections: [sameCol(0x0c, 1, 0x4b, 63, 0xff01)] }), null);
});

test("isPlainAdapter: only short Consumer-page key reports", () => {
  const keys = { vendorId: 0x1111, productId: 1, collections: [col(0x0c, 1, [rep(1, 2)], [])] };
  assert.equal(P.isPlainAdapter(keys), true);
  assert.equal(P.isPlainAdapter({ ...keys, collections: [col(0x0c, 1, [rep(1, 16)], [])] }), false);
  assert.equal(P.isPlainAdapter({ ...keys, collections: [col(0xff00, 1, [rep(1, 2)], [])] }), false);
  assert.equal(P.isPlainAdapter({ ...keys, collections: [col(0x0c, 1, [rep(1, 2, 0xff00)], [])] }), false);
  assert.equal(P.isPlainAdapter({ ...keys, collections: [col(0x01, 6, [rep(1, 2)], [])] }), false);
  assert.equal(P.isPlainAdapter({ ...keys, collections: [] }), false);
  assert.equal(P.isPlainAdapter(walkPlay()), false);
});

/* ------------------------------------------------------------------ validateFrame ------------------------------------------------------------------ */

const F = P.FAMILIES;
const refused = (fn, code) => assert.throws(fn, (e) => e instanceof P.ProbeSafetyError && (!code || e.code === code), code);
const WPCTX = { vid: 0x3302, slot: 0 };

function wpWrite(slot = 0, type = 2, band = 0, isMoondrop = false) {
  const f = new Uint8Array(37);
  f.set([0x01, 0x09, isMoondrop ? 0x21 : 0x18, 0, band, 0, 0]);
  f.set(P.computeIir(1000, -1, 1, 2, 96000), 7);
  f[33] = type; f[35] = slot;
  return f;
}
function fiioFrame(set, cmd, data, seq = 0) {
  const f = [set ? 0xaa : 0xbb, set ? 0x0a : 0x0b, 0, seq, cmd, data.length, ...data];
  f.push(crc8(f, f.length), 0xee);
  return pad(f, 63);
}
const fiioBand0 = (slot) => fiioFrame(true, 0x15, [0, 0xff, 0xf6, 3, 0xe8, 0, 100, 0]);

test("validateFrame: report id - never 0x54, never another id than the family's", () => {
  refused(() => P.validateFrame(F.walkplay, 0x54, [0x80, 0x0c, 0], "read"), "report-0x54");
  refused(() => P.validateFrame(F.ktmicro, 0x54, ktRead(0x24), "read"), "report-0x54");
  refused(() => P.validateFrame(F.fiio, 0x54, fiioFrame(false, 0x16, []), "read"), "report-0x54");
  refused(() => P.validateFrame(F.walkplay, 0x07, [0x80, 0x0c, 0], "read"), "wrong-report-id");
  refused(() => P.validateFrame(F.fiio, 0x4b, fiioFrame(false, 0x16, []), "read"), "wrong-report-id");
  refused(() => P.validateFrame(F.walkplay, 0x4b, [0x80, 0x0c, 0], "other"), "bad-mode");
  refused(() => P.validateFrame("nope", 0x4b, [0x80, 0x0c, 0], "read"), "unknown-family");
});

function ktRead(reg) { return [reg, 0, 0, 0, 0x52, 0, reg === 0x24 ? 3 : 0, 0, 0, 0]; }
const ktWr = (reg, cmd = 0x57) => [reg, 0, 0, 0, cmd, 0, 0xf6, 0xff, 0xe8, 3];

test("validateFrame: WalkPlay read opcodes are listed, every write opcode throws", () => {
  const ok = (a) => P.validateFrame(F.walkplay, 0x4b, a, "read");
  ok([0x80, 0x0c, 0]); ok([0x80, 0x09, 0]); ok([0x80, 0x09, 0, 0, 3, 0]); ok([0x80, 0x03, 0]); ok([0x80, 0x03, 1]); ok([0x80, 0x0f, 0]);
  ok([0x80, 0x09, 0x18, 0, 2, 0]); ok([0x80, 0x23, 0]); ok(pad([0x80, 0x0c, 0], 63));
  refused(() => ok([0x01, 0x05, 0]), "write-opcode");
  refused(() => ok([0x01, 0xff, 0]), "write-opcode");
  refused(() => ok([0x01, 0x09, 0x18, 0, 0, 0, 0]), "write-opcode");
  refused(() => ok([0x80, 0xda, 0]), "unknown-opcode");
  refused(() => ok([0x80, 0x22, 0]), "unknown-opcode");
  refused(() => ok([0x80, 0x0c, 0, 0, 1]), "unknown-opcode");
  refused(() => ok([0x7f, 0x0c, 0]), "unknown-opcode");
  refused(() => ok(new Array(64).fill(0)), "bad-size");
});

test("validateFrame: WalkPlay rejects every write test, including band 0 and RAM apply", () => {
  const blocked = (a, ctx = WPCTX) => refused(() => P.validateFrame(F.walkplay, 0x4b, a, "write-test", ctx), "write-forbidden");
  assert.equal(F.walkplay.canWriteTest, false);
  blocked(wpWrite(0)); blocked(pad(wpWrite(0), 63)); blocked([0x01, 0x0a, 0x04, 0, 0, 0xff, 0xff, 0]);
  for (const cmd of [0x05, 0x17, 0x01, 0x04, 0x03, 0xff, 0x1b, 0x60, 0x22, 0xd3, 0x24]) blocked([0x01, cmd, 0, 0]);
  blocked([0x01, 0x05, 0x01, 0, 0xff]);
  blocked([0x01, 0x42, 0]);
  blocked([0x80, 0x0c, 0]);
  blocked(wpWrite(0, 2, 1));
  blocked(wpWrite(0, 9));
  blocked([0x01, 0x0a, 0x04, 0, 0, 0xff, 0xff, 1]);
  blocked(wpWrite(0), null);
  blocked(wpWrite(5), { vid: 0x3302, slot: 0 });
  for (const s of [0, 1, 2, 3, 4, 5, 6, 7, 9]) blocked(wpWrite(s, 2, 0, true), { vid: 0x35d8, slot: s });
  blocked(wpWrite(7, 2, 0, false), { vid: 0x35d8, slot: 7 });
});

test("validateFrame: KT Micro - reads 0x52 of the listed registers, write test only 0x57 on 0x26/0x27", () => {
  const rd = (a) => P.validateFrame(F.ktmicro, 0x4b, a, "read");
  for (const r of [0x24, 0x04, 0x66, 0x01, 0x26, 0x27, 0x28, 0x2f]) rd(ktRead(r));
  refused(() => rd(ktRead(0x30)), "unknown-register");
  refused(() => rd(ktRead(0x3b)), "unknown-register");
  refused(() => rd(ktWr(0x26)), "write-opcode");
  refused(() => rd(ktWr(0x24, 0x43)), "write-opcode");
  refused(() => rd(ktWr(0, 0x53)), "write-opcode");
  const wr = (a) => P.validateFrame(F.ktmicro, 0x4b, a, "write-test", {});
  wr(ktWr(0x26)); wr(ktWr(0x27));
  refused(() => wr(ktWr(0x28)), "not-band-0");
  refused(() => wr(ktWr(0, 0x43)), "forbidden-opcode");
  refused(() => wr(ktWr(0, 0x53)), "forbidden-opcode");
  refused(() => wr(ktWr(0x66)), "forbidden-opcode");
  refused(() => wr(ktWr(0x3b)), "forbidden-opcode");
  refused(() => wr(ktWr(0x24)), "forbidden-opcode");
  refused(() => wr(ktRead(0x26)), "not-a-write-test-frame");
});

test("validateFrame: FiiO - reads 16/18/17/15 with a good CRC, write test only the band-0 write on a USER slot, never 0x21", () => {
  const rd = (a) => P.validateFrame(F.fiio, 7, a, "read");
  rd(fiioFrame(false, 0x16, [])); rd(fiioFrame(false, 0x18, [])); rd(fiioFrame(false, 0x17, [])); rd(fiioFrame(false, 0x15, [3]));
  refused(() => rd(fiioFrame(false, 0x21, [])), "forbidden-opcode");
  refused(() => rd(fiioFrame(true, 0x21, [1, 0])), "forbidden-opcode");
  refused(() => rd(fiioFrame(false, 0x19, [])), "unknown-opcode");
  refused(() => rd(fiioFrame(false, 0x30, [0])), "unknown-opcode");
  refused(() => rd(fiioBand0()), "write-opcode");
  const bad = fiioFrame(false, 0x16, []); bad[6] ^= 1;
  refused(() => rd(bad), "bad-crc");
  const noEnd = fiioFrame(false, 0x16, []); noEnd[7] = 0;
  refused(() => rd(noEnd), "bad-terminator");
  const wr = (a, slot) => P.validateFrame(F.fiio, 7, a, "write-test", { vid: 0x2972, slot });
  wr(fiioBand0(), 7); wr(fiioBand0(), 160); wr(fiioBand0(), 169);
  for (const s of [0, 1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12, 15, 170, 240, 255]) refused(() => wr(fiioBand0(), s), "factory-slot");
  refused(() => P.validateFrame(F.fiio, 7, fiioBand0(), "write-test", null), "no-context");
  refused(() => wr(fiioFrame(true, 0x21, [1, 0]), 7), "forbidden-opcode");
  refused(() => wr(fiioFrame(true, 0x19, [1, 7]), 7), "forbidden-opcode");
  refused(() => wr(fiioFrame(true, 0x16, [7]), 7), "forbidden-opcode");
  refused(() => wr(fiioFrame(true, 0x15, [1, 0xff, 0xf6, 3, 0xe8, 0, 100, 0]), 7), "not-band-0");
  refused(() => wr(fiioFrame(true, 0x15, [0, 0xff, 0xf6, 3, 0xe8, 0, 0, 0]), 7), "unrestorable-backup");
  refused(() => wr(fiioFrame(false, 0x15, [0]), 7), "not-a-write-test-frame");
});

test("validateFrame: Moondrop gen 1 - reads only, no write test at all", () => {
  const g1 = (cmd, arg, flag = 1) => pad([0, 0x0d, 0, cmd, flag, 0, 0x23, 0x2d, 0xb3, arg, 0, 0, 0], 61);
  P.validateFrame(F.moondropGen1, 1, g1(0x5a, 0x5a), "read");
  for (let n = 1; n <= 9; n++) P.validateFrame(F.moondropGen1, 1, g1(0xdd, n), "read");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0xdd, 10), "read"), "bad-argument");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0xdd, 0), "read"), "bad-argument");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0xdc, 0, 0), "read"), "write-opcode");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0x5a, 0x5a, 0), "read"), "write-opcode");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0x77, 1), "read"), "unknown-opcode");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0x5a, 0x5a), "write-test", { vid: 0x35d8 }), "write-forbidden");
});

test("validateFrame: Synaptics CAPE - the version, the preset and the bands, never an update, reset or write command", () => {
  const f = (cmd, arg, flag = 1) => pad([0, 0x0d, 0, cmd, flag, 0, 0x23, 0x2d, 0xb3, arg, 0, 0, 0], 61);
  const passed = [];
  for (let cmd = 0; cmd < 256; cmd++) for (const flag of [0, 1, 2, 0x80]) for (const arg of [0, 1, 9, 10, 0x5a, 0xff]) {
    try { P.validateFrame(F.synapticsCape, 1, f(cmd, arg, flag), "read"); passed.push([cmd, flag, arg].map((x) => x.toString(16)).join(" ")); } catch (e) { assert.ok(e instanceof P.ProbeSafetyError); }
    assert.throws(() => P.validateFrame(F.synapticsCape, 1, f(cmd, arg, flag), "write-test", { vid: 0x06cb, slot: 0 }), (e) => e.code === "write-forbidden");
  }
  assert.deepEqual(passed, ["3 1 0", "5a 1 5a", "dd 1 1", "dd 1 9"]);
  refused(() => P.validateFrame(F.moondropGen1, 1, f(0x03, 0), "read"), "unknown-opcode");
});

/* ------------------------------------------------------------------ Step 1 ------------------------------------------------------------------ */

test("Step 1 WalkPlay 10 bands: read only, full result and immutable backup", async () => {
  const dev = walkPlay({ bands: 10, slot: 0, preamp: -3 });
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.family, "WalkPlay");
  assert.equal(r.probe.family, "WalkPlay");
  assert.equal(r.probe.firmware, "0.2");
  assert.deepEqual(r.probe.slot, { index: 0, label: "Custom" });
  assert.equal(r.probe.preampDb, -3);
  assert.equal(r.probe.bandCount, 10);
  assert.equal(r.probe.bands.length, 10);
  assert.deepEqual(r.probe.bands[2], { i: 2, type: "PEAK", f: 300, g: 0, q: 0.75, enabled: true });
  assert.equal(r.canVerifyWrite, false);
  assert.equal(r.verifyBlockedReason, "not-restorable");
  assert.equal(r.backupSnapshot.complete, true);
  assert.equal(r.backupSnapshot.bands.length, 10);
  assert.ok(Object.isFrozen(r.backupSnapshot) && Object.isFrozen(r.backupSnapshot.bands[0]) && Object.isFrozen(r.backupSnapshot.bands[0].raw));
  assert.throws(() => { "use strict"; r.backupSnapshot.slot = 9; }, TypeError);
  assert.equal(r.probe.frames[0].op, "VERSION");
  assert.equal(r.probe.frames[0].tx, "80 0C");
  assert.match(r.probe.frames[0].rx, /^80 0C 00 30 2E 32$/);
  for (const f of r.probe.frames) { assert.match(f.tx, /^[0-9A-F]{2}( [0-9A-F]{2})*$/); assert.ok(f.rx.split(" ").length <= 64); assert.ok(!/ 00$/.test(f.tx)); }
  assert.equal(frameWritesOnly(dev).length, 0);
  assert.deepEqual(dev.st.violations, []);
  assert.ok(dev.sent.every((s) => s.id === 0x4b && s.bytes.length === 63));
  assert.equal(dev.active.size, 0);
  assert.equal(dev.opened, false);
});

test("Step 1 WalkPlay: a unit that answers past its table (the Echo-A, bands 8 and 9 as 192 Hz, Q 0, type 0) has the bands before them, 8, and is complete", async () => {
  const dev = walkPlay({ bands: 8, beyond: "over-read" });
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.probe.bandCount, 8);
  assert.equal(r.probe.bands.length, 8);
  assert.equal(r.backupSnapshot.bands.length, 8);
  assert.equal(r.backupSnapshot.complete, true);
  assert.equal(r.canVerifyWrite, false);
  // the same rule on a type code outside 1-5, a Q of 0 and a frequency of 0 or above 24000 in the middle of a table: the read stops there
  for (const patch of [(x) => { x[33] = 0; }, (x) => { x[29] = 0; x[30] = 0; }, (x) => { x[27] = 0; x[28] = 0; }, (x) => { x[27] = 0xc1; x[28] = 0x5d; }]) {
    const d2 = walkPlay({ bands: 10 }); patch(d2.st.records[6]);
    const r2 = await P.probeDevice(d2, FAST);
    assert.equal(r2.probe.bandCount, 6, "the first reply that is not a band ends the count");
  }
});

test("Step 1 WalkPlay 8 bands: silence or uninitialised records after the last band end the read", async () => {
  for (const beyond of ["silent", "uninit"]) {
    const dev = walkPlay({ bands: 8, beyond });
    const r = await P.probeDevice(dev, FAST);
    assert.equal(r.probe.bandCount, 8, beyond);
    assert.equal(r.canVerifyWrite, false, beyond);
    assert.equal(r.backupSnapshot.complete, true, beyond);
    assert.equal(r.backupSnapshot.bands.length, 8);
    assert.equal(dev.active.size, 0);
  }
});

test("Step 1 WalkPlay on Moondrop VID 0x35D8: factory and editable slots are read only", async () => {
  const factory = await P.probeDevice(walkPlay({ vid: 0x35d8, slot: 3 }), FAST);
  assert.equal(factory.outcome, "ok");
  assert.equal(factory.canVerifyWrite, false);
  assert.equal(factory.verifyBlockedReason, "not-restorable");
  assert.equal(factory.probe.slot.index, 3);
  const editable = await P.probeDevice(walkPlay({ vid: 0x35d8, slot: 7 }), FAST);
  assert.equal(editable.canVerifyWrite, false);
  assert.equal(editable.verifyBlockedReason, "not-restorable");
});

test("Step 1 WalkPlay: no preamp answer means an incomplete backup and no write test", async () => {
  const dev = walkPlay({ answerPreamp: false });
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.canVerifyWrite, false);
  assert.equal(r.verifyBlockedReason, "not-restorable");
  assert.equal(r.backupSnapshot.complete, false);
  assert.equal(frameWritesOnly(dev).length, 0);
  assert.throws(() => P.createVerifySession(dev, r, { consent: true }), (e) => e.code === "verify-blocked");
});

test("Step 1 KT Micro 5 bands", async () => {
  const dev = ktMicro();
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.family, "KT Micro");
  assert.equal(r.probe.bandCount, 5);
  assert.equal(r.probe.firmware, "1.0.");
  assert.equal(r.probe.bands[1].f, 101);
  assert.equal(r.probe.bands[0].q, 1);
  assert.equal(r.canVerifyWrite, true);
  assert.ok(r.backupSnapshot.registers.some((x) => x.reg === 0x26));
  assert.equal(frameWritesOnly(dev).length, 0);
  assert.deepEqual(dev.st.violations, []);
  assert.ok(dev.sent.every((s) => s.bytes[4] === 0x52 && s.bytes.length === 10));
  assert.equal(dev.active.size, 0);
});

test("Step 1 KT Micro: the channel flags 0x01 are read and kept in the backup; a unit that does not answer them and holds a nonzero 0x66 says so in the notes", async () => {
  const ok = await P.probeDevice(ktMicro(), FAST);
  assert.ok(ok.backupSnapshot.registers.some((x) => x.reg === 0x01), "0x01 is in the backup");
  assert.ok(!(ok.probe.notes || []).some((n) => n.includes("channel flags")));
  const silent = await P.probeDevice(ktMicro({ flags: false, gainReg: [0, 2, 0, 0] }), FAST);
  assert.ok((silent.probe.notes || []).some((n) => n.includes("channel flags (0x01) not answered")), JSON.stringify(silent.probe.notes));
  const zero = await P.probeDevice(ktMicro({ flags: false }), FAST);
  assert.ok(!(zero.probe.notes || []).some((n) => n.includes("channel flags")), "a zero 0x66 needs no flags");
});

test("Step 1 KT Micro: a silent band register leaves the backup incomplete", async () => {
  const r = await P.probeDevice(ktMicro({ answerBands: false }), FAST);
  assert.equal(r.canVerifyWrite, false);
  assert.equal(r.verifyBlockedReason, "incomplete-backup");
});

test("Step 1 KT Micro: the chips with another register layout and bands that do not look like bands never unlock the write test", async () => {
  // devicePEQ and the maker's table: KT_1132L (0x1132, 0x3006, 0x3001, 0x3030) and KT_3016L (0x3016) keep their bands at 0x35 and up: report only, reads unchanged
  for (const pid of [0x1132, 0x3006, 0x3016, 0x3001, 0x3030]) {
    const dev = ktMicro({ pid });
    const r = await P.probeDevice(dev, FAST);
    assert.equal(r.canVerifyWrite, false, "pid " + pid.toString(16));
    assert.equal(r.verifyBlockedReason, "kt-other-register-layout");
    assert.equal(r.probe.bands, undefined);
    assert.equal(frameWritesOnly(dev).length, 0);
    assert.throws(() => P.createVerifySession(dev, r, { consent: true }), (e) => e.code === "verify-blocked");
  }
  // five registers that are not bands: a type code outside 0, 3, 4, a frequency below 10 Hz, a Q of 0, a Q above 20
  const odd = (patch) => {
    const dev = ktMicro();
    patch(dev.st.regs);
    return P.probeDevice(dev, FAST);
  };
  for (const [name, patch] of [
    ["type 9", (m) => m.set(0x27, [0xe8, 3, 9, 0])],
    ["frequency 5", (m) => m.set(0x26, [0, 0, 5, 0])],
    ["frequency 30000", (m) => m.set(0x28, [0, 0, 0x30, 0x75])],
    ["Q 0", (m) => m.set(0x29, [0, 0, 0, 0])],
    ["Q 21", (m) => m.set(0x2b, [0xd0, 0x52, 0, 0])],
    ["gain 31 dB", (m) => m.set(0x2c, [0x36, 0x01, 100, 0])],
  ]) {
    const r = await odd(patch);
    assert.equal(r.canVerifyWrite, false, name);
    assert.equal(r.verifyBlockedReason, "kt-bands-not-plausible", name);
  }
});

test("Step 1 FiiO: USER slot unlocks, factory preset 0..6 and bypass never", async () => {
  const dev = fiio({ slot: 7 });
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.family, "FiiO");
  assert.deepEqual(r.probe.slot, { index: 7, label: "USER1" });
  assert.equal(r.probe.bandCount, 10);
  assert.equal(r.probe.preampDb, -3);
  assert.equal(r.canVerifyWrite, true);
  assert.equal(frameWritesOnly(dev).length, 0);
  assert.deepEqual(dev.st.violations, []);
  assert.ok(dev.sent.every((s) => s.bytes[0] === 0xbb && s.bytes[7 + s.bytes[5]] === 0xee));
  for (const [slot, reason] of [[0, "factory-slot"], [3, "factory-slot"], [6, "factory-slot"], [8, "factory-slot"], [9, "factory-slot"], [10, "bypass-slot"], [11, "bypass-slot"], [240, "bypass-slot"]]) {
    const x = await P.probeDevice(fiio({ slot }), FAST);
    assert.equal(x.outcome, "ok", String(slot));
    assert.equal(x.canVerifyWrite, false, String(slot));
    assert.equal(x.verifyBlockedReason, reason, String(slot));
  }
  assert.equal((await P.probeDevice(fiio({ slot: 160 }), FAST)).canVerifyWrite, true);
  assert.equal((await P.probeDevice(fiio({ slot: 169 }), FAST)).canVerifyWrite, true);
});

test("Step 1 Moondrop gen 1: read only, canVerifyWrite is false", async () => {
  const dev = gen1();
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.family, "Moondrop gen 1");
  assert.deepEqual(r.probe.slot, { index: 1, label: null });
  assert.equal(r.probe.bandCount, 9);
  assert.equal(r.probe.bands[1].g, -3);
  assert.equal(r.canVerifyWrite, false);
  assert.equal(r.verifyBlockedReason, "not-restorable");
  assert.deepEqual(dev.st.violations, []);
  assert.ok(dev.sent.every((s) => s.id === 1 && s.bytes[4] === 1 && s.bytes.length === 61));
  assert.throws(() => P.createVerifySession(dev, r, { consent: true }), (e) => e.code === "verify-blocked");
});

test("Step 1 Synaptics CAPE: bands, an error and an echo all end in a report that says what came, and the link is accepted", async () => {
  const env = { browser: "Chrome 142 · macOS 15.3" };
  const ok = await P.probeDevice(gen1({ cape: true }), CAPE_ON);
  assert.equal(ok.outcome, "ok");
  assert.equal(ok.probe.family, "Synaptics CAPE");
  assert.equal(ok.probe.firmware, "1.2.3.4");
  assert.equal(ok.probe.bandCount, 9);
  assert.equal(ok.canVerifyWrite, false);
  const dev = gen1({ cape: true, eq: "error" });
  const err = await P.probeDevice(dev, CAPE_ON);
  assert.deepEqual(dev.st.violations, []);
  assert.equal(err.probe.firmware, "1.2.3.4");
  assert.equal(err.probe.bandCount, 0);
  assert.deepEqual(err.probe.frames.map((f) => [f.op, f.rx]).slice(1), [["PRESET", "00 E0 FB 5A 81 00 23 2D B3"], ["BAND1", "00 E0 FB DD 81 00 23 2D B3"]]);
  assert.deepEqual(err.probe.notes, ["PRESET answered with error -1056", "BAND1 answered with error -1056"]);
  assert.equal(err.canVerifyWrite, false);
  const echo = await P.probeDevice(gen1({ cape: true, eq: "echo" }), CAPE_ON);
  assert.equal(echo.outcome, "noAnswer");
  assert.deepEqual(echo.probe.frames.map((f) => f.rx), echo.probe.frames.map((f) => f.tx));
  for (const r of [ok, err, echo]) {
    const back = await P.decodeFragment(await P.encodeFragmentV2(P.buildReport(r, { env })));
    assert.equal(back.ok, true);
    assert.deepEqual(back.report.probe.frames, r.probe.frames);
    assert.equal(back.report.probe.family, "Synaptics CAPE");
  }
});

test("Step 1 Synaptics CAPE on the Audiocular D07 (issue 45): empty bands are an answer - no band, a note, no 'no answer'", async () => {
  for (const eq of ["empty", "emptyN"]) {
    const dev = gen1({ cape: true, vid: 0x3302, pid: 0x3395, eq });
    const r = await P.probeDevice(dev, CAPE_ON);
    assert.deepEqual(dev.st.violations, [], eq);
    assert.equal(r.outcome, "ok", eq);
    assert.equal(r.probe.family, "Synaptics CAPE", eq);
    assert.equal(r.probe.bandCount, 0, eq);
    assert.equal(r.probe.slot.index, 0, eq);
    assert.deepEqual(r.probe.notes, ["BAND1 answered with an empty band"], eq);
    assert.deepEqual(r.probe.frames.map((f) => f.op), ["VERSION", "PRESET", "BAND1"], eq);
    assert.equal(r.probe.frames[1].rx, "00 0D 00 5A 81 00 23 2D B3 5A" + " 00".repeat(27) + " 01 00 00 00 01", eq);
    assert.equal(r.probe.frames[2].rx, "00 0D 00 DD 81 00 23 2D B3 01" + (eq === "emptyN" ? " 00 00 00 01" : ""), eq);
    assert.equal(r.canVerifyWrite, false, eq);
    assert.ok(dev.sent.every((s) => s.id === 1 && s.bytes[4] === 1), "reads only");
  }
});

test("the family stays valid in the report, the link and the schema when the switch is off (the reports of the Beta stay readable)", async () => {
  const code = fs.readFileSync(path.join(HERE, "webhid-probe.js"), "utf8");
  assert.equal(code.match(/var CAPE_READ_TESTER = (true|false);/g).length, 1, "the switch is one line the release finds with grep");
  const off = { module: { exports: {} } };
  new Function("module", "require", "__dirname", code.replace(/var CAPE_READ_TESTER = (true|false);/, "var CAPE_READ_TESTER = false;"))(off.module, require, HERE);
  const Q = off.module.exports;
  assert.equal(Q.CAPE_READ_TESTER, false);
  assert.equal(Q.matchFamilyGate(gen1({ cape: true })), null, "no frame for a pair of the list");
  const r = await P.probeDevice(gen1({ cape: true, vid: 0x3302, pid: 0x3395, eq: "empty" }), CAPE_ON);
  const back = await Q.decodeFragment(await Q.encodeFragmentV2(Q.buildReport(r, { env: { browser: "Chrome 142 · macOS 15.3" } })));
  assert.equal(back.ok, true);
  assert.equal(back.report.probe.family, "Synaptics CAPE");
  assert.deepEqual(back.report.probe.notes, ["BAND1 answered with an empty band"]);
});

test("an app-built v2 link with family \"Synaptics CAPE\" and two notes decodes (the report of Contour Beta 1.9.3-test1)", async () => {
  const notes = ["TestWatch 06CB:1595: first send saved=true, unplug seen=true, card=true", "PRESET answered with error -1056"];
  const report = {
    v: 2, src: "app",
    usb: { vid: "06CB", pid: "1595", name: "CX31993+MAX97220 HiFiAudio", eqControl: "HID · 61-byte reports", ifaces: [] },
    probe: { family: "Synaptics CAPE", firmware: "1.2.3.4", slot: 0, bandCount: 0, frames: [{ op: "VERSION", tx: "00 0D 00 03 01 00 23 2D B3 00", rx: "00 04 00 03 81 00 23 2D B3 01" }], notes },
    env: { phone: "Pixel 9 Pro", android: "16", sdk: 36, app: "1.9.3-test1", channel: "beta" },
  };
  const back = await P.decodeFragment(await P.encodeFragmentV2(report));
  assert.equal(back.ok, true, back.reason);
  assert.equal(back.report.probe.family, "Synaptics CAPE");
  assert.deepEqual(back.report.probe.notes, notes);
});

test("Step 1: already supported devices get no frame (FiiO KA15, Chu2 DSP by exact name)", async () => {
  const ka15 = new MockHid({ vendorId: 0x2972, productId: 0x0104, productName: "whatever", collections: [sameCol(0x0c, 1, 7, 63, 0xff00)] });
  const a = await P.probeDevice(ka15, FAST);
  assert.equal(a.outcome, "alreadySupported");
  assert.equal(a.known.id, "fiio-ka15");
  assert.equal(ka15.sent.length, 0);
  assert.equal(ka15.opened, false);
  const chu = (name) => ktMicro({ vid: 0x31b2, pid: 0x0113 }) && Object.assign(ktMicro({ vid: 0x31b2, pid: 0x0113 }), { productName: name });
  const exact = chu("Chu2 DSP");
  const b = await P.probeDevice(exact, FAST);
  assert.equal(b.outcome, "alreadySupported");
  assert.equal(b.known.id, "moondrop-chu-ii-dsp");
  assert.equal(exact.sent.length, 0);
  const other = chu("Chu2 DSP v2");
  const c = await P.probeDevice(other, FAST);
  assert.equal(c.outcome, "ok");
  assert.equal(c.family, "KT Micro");
});

test("Step 1: plain adapter, unknown chip, DFU and 0x0A12 get no frame and are not opened", async () => {
  const plain = new MockHid({ vendorId: 0x1111, productId: 2, collections: [col(0x0c, 1, [rep(1, 2)], [])] });
  assert.equal((await P.probeDevice(plain, FAST)).outcome, "plainAdapter");
  const unknown = new MockHid({ vendorId: 0x1111, productId: 3, collections: [sameCol(0xff00, 1, 5, 63, 0xff00)] });
  const u = await P.probeDevice(unknown, FAST);
  assert.equal(u.outcome, "unknownChip");
  assert.equal(u.canVerifyWrite, false);
  const wrongVid = Object.assign(walkPlay(), { vendorId: 0x1111 });
  assert.equal((await P.probeDevice(wrongVid, FAST)).outcome, "unknownChip");
  const noHid = new MockHid({ vendorId: 0x1111, productId: 4, collections: [] });
  assert.equal((await P.probeDevice(noHid, FAST)).outcome, "unknownChip");
  const dfu = walkPlay();
  const d = await P.probeDevice(dfu, { ...FAST, meta: { ifaces: [{ cls: 1 }, { cls: 0xfe }] } });
  assert.equal(d.outcome, "blocked"); assert.equal(d.reason, "dfu");
  const bt = Object.assign(walkPlay({ vid: 0x0a12 }), { productName: "Some BT dongle" });
  const b = await P.probeDevice(bt, FAST);
  assert.equal(b.outcome, "blocked"); assert.equal(b.reason, "shared-bluetooth-vid");
  for (const x of [plain, unknown, wrongVid, noHid, dfu, bt]) { assert.equal(x.sent.length, 0); assert.equal(x.opened, false); }
});

test("Step 1: silence is a result - 2 attempts, listeners removed", async () => {
  const dev = walkPlay({ answerVersion: false });
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "noAnswer");
  assert.equal(r.family, "WalkPlay");
  assert.equal(r.canVerifyWrite, false);
  assert.equal(r.backupSnapshot, null);
  assert.equal(dev.sent.length, P.MAX_ATTEMPTS);
  assert.equal(P.REPLY_TIMEOUT_MS, 500);
  assert.equal(dev.active.size, 0);
  assert.equal(r.probe.frames.length, 1);
  assert.equal(r.probe.frames[0].rx, "");
});

test("Step 1: a send error is a result and the listener is removed", async () => {
  const dev = walkPlay();
  dev.failNextRead = 1;
  dev.handler = ((orig) => (id, d, self) => { if (d[1] === 0x0c) throw new Error("usb error"); return orig(id, d, self); })(dev.handler);
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "error");
  assert.equal(r.canVerifyWrite, false);
  assert.equal(dev.active.size, 0);
  assert.equal(dev.opened, false);
});

test("A stalled send times out without leaking a listener or repeating a write", { timeout: 1000 }, async () => {
  const dev = fiio();
  const send = dev.sendReport.bind(dev);
  dev.sendReport = () => new Promise(() => {});
  assert.equal((await P.probeDevice(dev, FAST)).outcome, "error");
  assert.equal(dev.active.size, 0);
  assert.equal(dev.opened, false);

  dev.sendReport = send;
  const probe = await P.probeDevice(dev, FAST);
  dev.sendReport = (id, d) => {
    const sent = send(id, d);
    return d[0] === 0xaa ? new Promise(() => {}) : sent;
  };
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: () => true });
  assert.equal(out.error.code, "send-timeout");
  assert.equal(dev.active.size, 0);
  assert.equal(dev.st.writes.length, 1);
  assert.notEqual(out.verify.restoredMatch, true);
});

test("KT text layouts keep raw replies without inventing EQ bands", async () => {
  for (const [vid, pid, date, time] of [[0x31b2, 0x3016, "2026", "0935"], [0x3302, 0x232d, "3302", "2605"]]) {
    const dev = ktMicro({ vid, pid });
    dev.st.regs.set(0x24, [...Buffer.from(date)]);
    dev.st.regs.set(0x26, [...Buffer.from(time)]);
    for (let r = 0x27; r <= 0x2f; r++) dev.st.regs.set(r, [0, 0, 0, 0]);
    const probe = await P.probeDevice(dev, FAST);
    assert.equal(probe.canVerifyWrite, false);
    assert.equal(probe.probe.bands, undefined);
    assert.equal(probe.probe.bandCount, undefined);
    assert.ok(P.buildReport(probe, { env: { browser: "Chrome" } }).probe.frames.some(f => f.op === "REG_26" && f.rx));
  }
});

test("Probe preamp validation matches the API limits", () => {
  for (const db of [-129, -128, 32, 33]) {
    const r = bareReport();
    r.probe.preampDb = db;
    assert.equal(P.validateReport(r).ok, db >= -128 && db <= 32);
  }
});

test("FiiO counts only bands actually read on timeout", async () => {
  for (const missing of [0, 3]) {
    const dev = fiio(), orig = dev.handler;
    dev.handler = (id, d, self) => d[4] === 0x15 && d[6] === missing ? null : orig(id, d, self);
    const probe = await P.probeDevice(dev, FAST);
    assert.equal(probe.canVerifyWrite, false);
    assert.equal(probe.probe.bandCount, missing);
    assert.equal(probe.backupSnapshot.count, 10);
  }
});

test("Moondrop needs a live index matching the band bank", async () => {
  for (const index of [null, 9]) {
    const dev = walkPlay({ vid: 0x35d8, slot: 7 }), orig = dev.handler;
    dev.handler = (id, d, self) => d[1] === 0x0f ? (index && pad([0x80, 0x0f, 0, index], 63)) : orig(id, d, self);
    const probe = await P.probeDevice(dev, FAST);
    assert.equal(probe.canVerifyWrite, false);
    assert.equal(probe.probe.slot?.index, index ?? undefined);
    assert.equal(probe.backupSnapshot.complete, false);
    assert.equal(frameWritesOnly(dev).length, 0);
  }
  const dev = walkPlay({ vid: 0x35d8, slot: 7 }), orig = dev.handler;
  let slotReads = 0;
  dev.handler = (id, d, self) => d[1] === 0x0f && ++slotReads > 1 ? null : orig(id, d, self);
  const probe = await P.probeDevice(dev, FAST);
  assert.equal(probe.probe.slot.index, 7);
  assert.equal(probe.backupSnapshot.complete, false);
  refused(() => P.createVerifySession(dev, probe, { consent: true }), "verify-blocked");
  assert.equal(frameWritesOnly(dev).length, 0);
});

test("A changed slot or band count blocks the fresh backup", async () => {
  const dev = fiio({ slot: 161 });
  const probe = await P.probeDevice(dev, FAST);
  dev.st.slot = 162;
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: () => true });
  assert.equal(out.error.code, "slot-drift");
  assert.equal(dev.st.writes.length, 0);
  dev.st.slot = 161;
  dev.st.count = 1;
  const short = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: () => true });
  assert.equal(short.error.code, "incomplete-backup");
  assert.equal(frameWritesOnly(dev).length, 0);
});

test("Fresh backup supplies the tested EQ and only its read frames", async () => {
  const dev = fiio({ count: 8 });
  const probe = await P.probeDevice(dev, FAST);
  dev.st.preamp = -60;
  const s = P.createVerifySession(dev, probe, { ...FAST, consent: true });
  await s.backup();
  await s.writeTestBand();
  await s.readBack();
  assert.equal(await s.restore(), true);
  assert.equal(s.backupProbe.preampDb, -6);
  assert.equal(s.backupProbe.bands.length, 8);
  assert.match(s.backupProbe.frames.find(f => f.op === "PREAMP").rx, /17 02 FF C4 .. EE$/);
  assert.ok(s.backupProbe.frames.every(f => f.tx.startsWith("BB ")));
  assert.equal(probe.probe.preampDb, -3);
  await s.close();
});

test("Zero Q on FiiO band 0 is unrestorable", async () => {
  for (const freq of [0, 100]) {
    const dev = fiio(), probe = await P.probeDevice(dev, FAST);
    Object.assign(dev.st.bands[0], { q: 0, freq });
    assert.equal((await P.probeDevice(dev, FAST)).verifyBlockedReason, "unrestorable-backup");
    const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: () => true });
    assert.equal(out.verify.status, "skipped");
    assert.equal(dev.st.writes.length, 0);
  }
});

test("An indistinguishable test band is skipped without writing", async () => {
  for (const dev of [ktMicro(), fiio(), walkPlay()]) {
    const probe = await P.probeDevice(dev, FAST);
    if (dev.st.regs) {
      dev.st.regs.set(0x26, [246, 255, 232, 3]);
      dev.st.regs.set(0x27, [232, 3, 0, 0]);
    } else if (dev.st.records) {
      dev.st.records[0].set(P.computeIir(1000, -1, 1, 2, 96000), 7);
      dev.st.records[0].set([232, 3, 0, 1, 0, 255, 2], 27);
    } else Object.assign(dev.st.bands[0], { gain: -10, freq: 1000, q: 101 });
    assert.equal((await P.probeDevice(dev, FAST)).canVerifyWrite, false);
    const run = P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: () => true });
    if (dev.st.records) await assert.rejects(run, { code: "verify-blocked" });
    else assert.equal((await run).verify.status, "skipped");
    assert.equal(frameWritesOnly(dev).length, 0);
    if (dev.st.regs) assert.ok(dev.sent.every(({ bytes }) => bytes[4] !== 0x57));
  }
});

test("FiiO rechecks the slot before retry and Q correction", async () => {
  for (const qDrift of [false, true]) {
    const dev = fiio({ qDrift }), orig = dev.handler;
    dev.handler = (id, d, self) => {
      if (dev.st.writes.length === 2 && d[0] === 0xbb && d[4] === 0x15) {
        dev.st.slot = 3;
        if (!qDrift) return null;
      }
      return orig(id, d, self);
    };
    const out = await P.runSafeWriteTest(dev, await P.probeDevice(dev, FAST), { options: FAST, confirmWrite: () => true });
    assert.equal(out.error.code, "slot-drift");
    assert.equal(out.verify.restoredMatch, false);
    assert.equal(dev.st.writes.length, 2);
  }
});

test("Silent first read-back restores immediately and skips replug", async () => {
  const dev = fiio(), orig = dev.handler, before = bandOf(dev);
  dev.handler = (id, d, self) => dev.st.writes.length === 1 && d[0] === 0xbb && d[4] === 0x15 ? null : orig(id, d, self);
  const out = await P.runSafeWriteTest(dev, await P.probeDevice(dev, FAST), {
    options: FAST, confirmWrite: () => true, waitForReplug: () => assert.fail("unexpected replug")
  });
  assert.equal(out.error, null);
  assert.equal(out.verify.status, "readback-mismatch");
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(bandOf(dev), before);
});

test("Silence after replug leaves persistence unknown", async () => {
  const dev = fiio(), orig = dev.handler;
  const out = await P.runSafeWriteTest(dev, await P.probeDevice(dev, FAST), {
    options: FAST, confirmWrite: () => true, waitForReplug: () => {
      dev.handler = (id, d, self) => dev.st.writes.length === 1 && d[0] === 0xbb && d[4] === 0x15 ? null : orig(id, d, self);
      return dev;
    }
  });
  assert.equal(out.verify.replugTested, true);
  assert.equal(out.verify.persistedAfterReplug, null);
  assert.equal(out.verify.restoredMatch, true);
});

/* ------------------------------------------------------------------ Step 2 ------------------------------------------------------------------ */

const bandOf = (dev) => JSON.stringify(dev.st.bands[0]);

test("Step 2 FiiO: a DAC that raises the stored Q by 0.01 on every write (the Tiny) - the restore is written once more with it taken off and ends equal to the backup", async () => {
  const dev = fiio({ slot: 7, qDrift: true });
  const probe = await P.probeDevice(dev, FAST);
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true });
  assert.equal(out.error, null);
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(dev.st.bands[0].q, 100, "band 0 reads exactly as it did");
  assert.equal(dev.st.writes.length, 3, "the test band, the restore, one corrective restore write");
});

test("WalkPlay and Moondrop refuse Step 2 before any OUT report, even with consent", async () => {
  for (const [vid, slot, protocols] of [[0x3302, 0], [0x3302, 0, [0]], [0x3302, 0, [0, 0x20]], [0x3302, 0, [0x20]], [0x35d8, 7], [0x35d8, 9]]) {
    const dev = walkPlay({ vid, slot });
    const before = hex(dev.st.records[0]);
    const options = { ...FAST, meta: protocols && { ifaces: protocols.map(pro => ({ cls: 1, pro })) } };
    const probe = await P.probeDevice(dev, options);
    assert.equal(probe.outcome, "ok");
    assert.equal(probe.canVerifyWrite, false);
    assert.equal(probe.backupSnapshot.complete, true);
    const reads = dev.sent.length;
    assert.ok(reads > 0);
    const stale = { ...probe, canVerifyWrite: true, verifyBlockedReason: null };
    await assert.rejects(P.runSafeWriteTest(dev, stale, { options, confirmWrite: () => true }), { code: "verify-blocked" });
    refused(() => P.createVerifySession([dev], stale, { ...options, consent: true }), "verify-blocked");
    assert.equal(dev.sent.length, reads);
    assert.ok(dev.sent.every(({ id, bytes }) => id === 0x4b && bytes[0] === 0x80));
    assert.equal(frameWritesOnly(dev).length, 0);
    assert.equal(dev.st.applied, 0);
    assert.equal(hex(dev.st.records[0]), before);
    assert.deepEqual(dev.st.violations, []);
    assert.equal(dev.active.size, 0);
    assert.equal(dev.opened, false);
  }
});

test("A writable KT Micro probe cannot start a test on a WalkPlay DAC with the same IDs", async () => {
  const dev = walkPlay();
  const kt = ktMicro({ vid: dev.vendorId, pid: dev.productId });
  const probe = await P.probeDevice(kt, FAST);
  assert.equal(probe.canVerifyWrite, true);
  await assert.rejects(P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: () => true }), { code: "verify-blocked" });
  assert.equal(dev.sent.length, 0);
});

test("Step 2: no consent, no write", async () => {
  const dev = fiio();
  const probe = await P.probeDevice(dev, FAST);
  const a = await P.runSafeWriteTest(dev, probe, { options: FAST });
  assert.equal(a.verify.status, "skipped");
  const b = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => false });
  assert.equal(b.verify.status, "skipped");
  assert.equal(frameWritesOnly(dev).length, 0);
  const s = P.createVerifySession(dev, probe, FAST);
  await s.backup();
  await assert.rejects(s.writeTestBand(), (e) => e.code === "no-consent");
  assert.equal(frameWritesOnly(dev).length, 0);
  await s.close();
});

test("Step 2: no write before this session's backup, none for an incomplete backup", async () => {
  const dev = fiio();
  const probe = await P.probeDevice(dev, FAST);
  const sentBefore = dev.sent.length;
  const s = P.createVerifySession(dev, probe, { ...FAST, consent: true });
  await assert.rejects(s.writeTestBand(), (e) => e.code === "no-backup");
  await assert.rejects(s.restore(), (e) => e.code === "no-backup");
  await assert.rejects(s.restoreOriginalEq(), (e) => e.code === "no-backup");
  assert.equal(dev.sent.length, sentBefore);
  // a result that claims canVerifyWrite with an incomplete backup is refused too
  const forged = { ...probe, backupSnapshot: { ...probe.backupSnapshot, complete: false } };
  assert.throws(() => P.createVerifySession(dev, forged, { consent: true }), (e) => e.code === "verify-blocked");
  assert.throws(() => P.createVerifySession(dev, { ...probe, canVerifyWrite: false }, { consent: true }), (e) => e.code === "verify-blocked");
  assert.throws(() => P.createVerifySession(dev, { ...probe, backupSnapshot: null }, { consent: true }), (e) => e.code === "verify-blocked");
  // the device lost the preamp since Step 1: the fresh backup of the session is incomplete, so nothing is written
  const quiet = fiio({ answerPreamp: false });
  const s2 = P.createVerifySession(quiet, probe, { ...FAST, consent: true });
  await assert.rejects(s2.backup(), (e) => e.code === "incomplete-backup");
  assert.equal(frameWritesOnly(quiet).length, 0);
  await s2.close();
});

test("Step 2: an error after the write restores the original EQ in finally", async () => {
  const dev = fiio();
  const before = bandOf(dev);
  const probe = await P.probeDevice(dev, FAST);
  const out = await P.runSafeWriteTest(dev, probe, {
    options: FAST,
    confirmWrite: async () => true,
    onStep: (n) => { if (n === "readback") dev.failNextRead = 1; },
  });
  assert.equal(out.error.message, "usb error");
  assert.equal(out.verify.status, "error");
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(bandOf(dev), before);
  assert.deepEqual(dev.st.writes, [0, 0]);
  assert.equal(dev.active.size, 0);
});

test("Step 2: a failure in the middle of the write also restores", async () => {
  const dev = ktMicro();
  const before = JSON.stringify([...dev.st.regs]);
  const probe = await P.probeDevice(dev, FAST);
  const orig = dev.handler;
  let boom = true;
  dev.handler = (id, d, self) => { if (d[0] === 0x27 && d[4] === 0x57 && boom) { boom = false; throw new Error("second write failed"); } return orig(id, d, self); };
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true });
  assert.equal(out.error.message, "second write failed");
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(JSON.stringify([...dev.st.regs]), before);
});

test("Step 2: restoreOriginalEq is the emergency button; replug re-opens the device and checks persistence", async () => {
  const dev = fiio();
  const before = bandOf(dev);
  const probe = await P.probeDevice(dev, FAST);
  const s = P.createVerifySession(dev, probe, { ...FAST, consent: true });
  await s.backup();
  await s.writeTestBand();
  assert.notEqual(bandOf(dev), before);
  assert.equal(await s.readBack(), true);
  assert.equal(s.needsRestore(), true);
  // the person plugged the DAC again: a fresh object of the same device is handed over
  const again = fiio();
  again.st.bands = dev.st.bands; // the unit keeps its state
  assert.equal(await s.replug(async () => again), true); // RAM write survived in this mock: persisted
  assert.equal(dev.opened, false);
  assert.equal(await s.restoreOriginalEq(), true);
  assert.equal(bandOf(dev), before);
  const r = s.result();
  assert.equal(r.replugTested, true);
  assert.equal(r.persistedAfterReplug, true);
  assert.equal(r.restoredMatch, true);
  assert.equal(s.needsRestore(), false);
  await s.close();
  // a replug that hands back another kind of device is refused
  const s2 = P.createVerifySession(dev, await P.probeDevice(dev, FAST), { ...FAST, consent: true });
  await s2.backup(); await s2.writeTestBand();
  await assert.rejects(s2.replug(async () => ktMicro()), (e) => e.code === "replug-mismatch");
  assert.equal(await s2.restoreOriginalEq(), true);
  await s2.close();
  // skipReplug
  const s3 = P.createVerifySession(dev, await P.probeDevice(dev, FAST), { ...FAST, consent: true });
  await s3.backup(); await s3.writeTestBand();
  assert.equal(await s3.replug(async () => null), null);
  assert.equal(s3.result().replugTested, false);
  s3.skipReplug();
  assert.equal(s3.result().persistedAfterReplug, null);
  assert.equal(await s3.restoreOriginalEq(), true);
  assert.equal(bandOf(dev), before);
  await s3.close();
});

test("Step 2: runSafeWriteTest with waitForReplug", async () => {
  const dev = fiio();
  const before = bandOf(dev);
  const probe = await P.probeDevice(dev, FAST);
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true, waitForReplug: async () => dev });
  assert.equal(out.verify.replugTested, true);
  assert.equal(out.verify.persistedAfterReplug, true);
  assert.equal(out.verify.status, "passed");
  assert.equal(bandOf(dev), before);
});

test("Step 2 KT Micro: only 0x57 on 0x26/0x27, no save, no clear, original registers restored", async () => {
  const dev = ktMicro();
  const probe = await P.probeDevice(dev, FAST);
  const before = JSON.stringify([...dev.st.regs]);
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true });
  assert.equal(out.error, null);
  assert.equal(out.verify.status, "passed");
  assert.equal(out.verify.readbackMatch, true);
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(JSON.stringify([...dev.st.regs]), before);
  const writes = dev.sent.filter((s) => s.bytes[4] !== 0x52);
  assert.deepEqual(writes.map((w) => [w.bytes[0], w.bytes[4]]), [[0x26, 0x57], [0x27, 0x57], [0x26, 0x57], [0x27, 0x57]]);
  assert.deepEqual(Array.from(writes[0].bytes.subarray(6, 10)), [0xf6, 0xff, 0xe8, 0x03]);
  assert.deepEqual(dev.st.violations, []);
  assert.equal(dev.active.size, 0);
});

test("Step 2 FiiO: band 0 on a USER slot with CRC, no save, no 0x21, original band restored", async () => {
  const dev = fiio({ slot: 7 });
  const before = JSON.stringify(dev.st.bands);
  const probe = await P.probeDevice(dev, FAST);
  const steps = [];
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true, onStep: (n) => steps.push(n) });
  assert.equal(out.error, null);
  assert.deepEqual(out.verify, { status: "passed", testBand: { i: 0, type: "PEAK", f: 1000, g: -1, q: 1 }, readbackMatch: true, replugTested: false, persistedAfterReplug: null, restoredMatch: true });
  assert.deepEqual(steps, ["backup", "write", "readback", "restore"]);
  assert.equal(JSON.stringify(dev.st.bands), before);
  const writes = frameWritesOnly(dev);
  assert.equal(writes.length, 2);
  for (const w of writes) { assert.equal(w[4], 0x15); assert.equal(w[6], 0); assert.equal(w[14], crc8(w, 14)); assert.equal(w[15], 0xee); }
  assert.deepEqual(Array.from(writes[0].subarray(5, 14)), [8, 0, 0xff, 0xf6, 3, 0xe8, 0, 100, 0]);
  assert.ok(dev.sent.every((s) => s.bytes[4] !== 0x21 && s.bytes[4] !== 0x19));
  assert.deepEqual(dev.st.violations, []);
  assert.equal(dev.active.size, 0);
});

test("Step 2 FiiO: a factory preset or bypass never reaches a write", async () => {
  for (const slot of [0, 6, 8, 9, 10, 11, 240]) {
    const dev = fiio({ slot });
    const probe = await P.probeDevice(dev, FAST);
    assert.equal(probe.canVerifyWrite, false);
    assert.throws(() => P.createVerifySession(dev, probe, { consent: true }), (e) => e.code === "verify-blocked");
    assert.equal(frameWritesOnly(dev).length, 0, String(slot));
  }
  // the slot moves between Step 1 and the write: refused, nothing written
  const dev = fiio({ slot: 7 });
  const probe = await P.probeDevice(dev, FAST);
  const s = P.createVerifySession(dev, probe, { ...FAST, consent: true });
  await s.backup();
  dev.st.slot = 3;
  await assert.rejects(s.writeTestBand(), (e) => e.code === "slot-drift");
  assert.equal(frameWritesOnly(dev).length, 0);
  await s.close();
});

test("Step 2 error path of the FiiO restores too", async () => {
  const dev = fiio({ slot: 7 });
  const before = JSON.stringify(dev.st.bands);
  const probe = await P.probeDevice(dev, FAST);
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true, onStep: (n) => { if (n === "readback") dev.failNextRead = 1; } });
  assert.equal(out.error.message, "usb error");
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(JSON.stringify(dev.st.bands), before);
});

/* ------------------------------------------------------------------ the link format ------------------------------------------------------------------ */

const b64u = (buf) => Buffer.from(buf).toString("base64url");
const bareReport = () => ({
  v: 2, src: "web",
  usb: { vid: "3302", pid: "1234", name: "Test DAC", eqControl: "HID \u00B7 63-byte reports" },
  probe: { family: "WalkPlay", firmware: "0.2", slot: 0, preampDb: -3, bandCount: 1, bands: [{ i: 0, type: "PEAK", f: 100, g: 0, q: 0.75, enabled: true }], frames: [{ op: "VERSION", tx: "80 0C", rx: "80 0C 00 30 2E 32" }] },
  env: { browser: "Chrome 131 \u00B7 macOS 15.1" },
});
const rawJson = (frag) => JSON.parse(zlib.inflateRawSync(Buffer.from(frag.split("&d=")[1], "base64url")).toString("utf8"));

test("codec v2: deflate-raw roundtrip of a real probe report", async () => {
  const dev = walkPlay();
  const probe = await P.probeDevice(dev, FAST);
  const report = P.buildReport(probe, { src: "web", env: { browser: "Chrome 131 \u00B7 macOS" }, verify: { status: "ok", testBand: P.TEST_BAND, readbackMatch: true, replugTested: false, persistedAfterReplug: null, restoredMatch: true } });
  const frag = await P.encodeFragmentV2(report);
  assert.match(frag, /^#v=2&d=[A-Za-z0-9_-]+$/);
  assert.ok(!frag.includes("="[0]) || !frag.slice(7).includes("="));
  const back = await P.decodeFragment(frag);
  assert.equal(back.ok, true);
  assert.equal(back.fromVersion, 2);
  assert.deepEqual(back.report, report);
  assert.equal(back.report.verify.status, "ok");
  assert.equal(back.report.probe.frames.length, probe.probe.frames.length);
  // it is really deflate-raw JSON
  assert.equal(rawJson(frag).v, 2);
  assert.ok(frag.length < 24000);
});

test("codec v2: personal data never reaches the URL (credit, contact, email, serial, serialNumber, profiles)", async () => {
  const r = bareReport();
  Object.assign(r, { credit: "Jan K", contact: "a@b.c", email: "a@b.c", serial: "SN1", serialNumber: "SN2", profiles: [{ name: "x" }] });
  Object.assign(r.usb, { serial: "SN3", serialNumber: "SN4", contact: "x", credit: "y", email: "z" });
  r.probe.bands[0].serial = "SN5";
  r.env.contact = "p";
  const frag = await P.encodeFragmentV2(r);
  const json = JSON.stringify(rawJson(frag));
  for (const word of ["credit", "contact", "email", "serial", "profiles", "SN1", "SN3", "a@b.c", "Jan K"]) assert.ok(!json.includes(word), word);
  const back = await P.decodeFragment(frag);
  assert.deepEqual(back.report, bareReport());
  assert.equal("credit" in back, false);
});

test("codec v2: PII inside a crafted payload is removed on decoding", async () => {
  const r = { ...bareReport(), contact: "a@b.c", credit: "Jan", serial: "SN" };
  r.usb = { ...r.usb, serialNumber: "SN9" };
  const frag = "#v=2&d=" + b64u(zlib.deflateRawSync(Buffer.from(JSON.stringify(r))));
  const back = await P.decodeFragment(frag);
  assert.equal(back.ok, true);
  const text = JSON.stringify(back);
  for (const word of ["contact", "credit", "serial", "a@b.c", "Jan"]) assert.ok(!text.includes(word), word);
});

test("codec v2: schema, size and corruption limits", async () => {
  assert.equal(await P.decodeFragment(""), null);
  assert.equal(await P.decodeFragment("#"), null);
  assert.equal(await P.decodeFragment("#top"), null);
  assert.equal(await P.decodeFragment("#section=3"), null);
  assert.equal((await P.decodeFragment("#v=2")).ok, false);
  assert.deepEqual(await P.decodeFragment("#v=3&d=AAAA"), { ok: false, reason: "bad-version" });
  assert.equal((await P.decodeFragment("#v=2&d=***")).reason, "bad-payload");
  assert.equal((await P.decodeFragment("#v=2&d=AAAA")).reason, "bad-deflate");
  assert.equal((await P.decodeFragment("#v=2&d=" + "A".repeat(24000))).reason, "too-long");
  assert.equal((await P.decodeFragment("#v=1&d=" + "A".repeat(24000))).reason, "too-long");
  // a v2 payload that is not valid JSON / not utf-8 / wrong schema
  const pack = (buf) => "#v=2&d=" + b64u(zlib.deflateRawSync(buf));
  assert.equal((await P.decodeFragment(pack(Buffer.from("{nope")))).reason, "bad-json");
  assert.equal((await P.decodeFragment(pack(Buffer.from([0xff, 0xfe, 0xfd])))).reason, "bad-utf8");
  const wrong = (mut) => { const r = bareReport(); mut(r); return pack(Buffer.from(JSON.stringify(r))); };
  assert.match((await P.decodeFragment(wrong((r) => { r.v = 3; }))).reason, /^schema/);
  assert.match((await P.decodeFragment(wrong((r) => { r.usb.vid = "xyz"; }))).reason, /usb\.vid/);
  assert.match((await P.decodeFragment(wrong((r) => { r.probe.family = "Mystery"; }))).reason, /probe\.family/);
  assert.match((await P.decodeFragment(wrong((r) => { r.probe.frames[0].tx = "zz"; }))).reason, /frames/);
  assert.match((await P.decodeFragment(wrong((r) => { r.src = "cli"; }))).reason, /src/);
  assert.match((await P.decodeFragment(wrong((r) => { r.env = { browser: "" }; }))).reason, /env/);
  assert.match((await P.decodeFragment(wrong((r) => { r.usb.name = "bad\u0000name"; }))).reason, /name/);
  assert.match((await P.decodeFragment(wrong((r) => { r.probe.frames = new Array(65).fill({ op: "A", tx: "00", rx: "" }); }))).reason, /frames/);
  assert.match((await P.decodeFragment(wrong((r) => { r.verify = { status: "maybe", testBand: { i: 0, type: "PEAK", f: 1, g: 0, q: 1 }, replugTested: false }; }))).reason, /status/);
  // a decompression bomb is refused, not inflated
  const bomb = "#v=2&d=" + b64u(zlib.deflateRawSync(Buffer.alloc(4 * 1024 * 1024, 0x20)));
  assert.ok(bomb.length < 24000);
  assert.equal((await P.decodeFragment(bomb)).reason, "too-large");
  // encoding refuses what does not fit the schema
  await assert.rejects(P.encodeFragmentV2({ ...bareReport(), usb: { ...bareReport().usb, vid: "nope" } }), /schema/);
  await assert.rejects(P.encodeFragmentV2(null), /schema/);
});

test("codec v1: plain base64url JSON of the app's contract, normalised to v2, credit handed back beside the report", async () => {
  const v1 = { v: 1, name: "Some DAC", maker: "Maker", vid: "3302", pid: "4381", eq: "HID \u00B7 64-byte reports", ver: "1.8.4", ifaces: [{ n: 0, alt: 0, cls: 1, sub: 1, pro: 0, eps: [] }, { n: 3, alt: 0, cls: 3, sub: 0, pro: 0, eps: [{ a: "81", t: "int", d: "in", m: 64 }] }],
    phone: "Pixel 9 Pro", android: "16", sdk: 36, app: "1.8.4", channel: "release", credit: "  Jan K  " };
  const frag = "#v=1&d=" + b64u(Buffer.from(JSON.stringify(v1)));
  const back = await P.decodeFragment(frag);
  assert.equal(back.ok, true);
  assert.equal(back.fromVersion, 1);
  assert.equal(back.credit, "Jan K");
  assert.deepEqual(back.report, {
    v: 2, src: "app",
    usb: { vid: "3302", pid: "4381", name: "Some DAC", maker: "Maker", bcd: "1.8.4", eqControl: "HID \u00B7 64-byte reports", ifaces: v1.ifaces },
    probe: { family: "none", frames: [] },
    env: { phone: "Pixel 9 Pro", android: "16", sdk: 36, app: "1.8.4", channel: "release", ver: "1.8.4" },
  });
  assert.ok(!JSON.stringify(back.report).includes("Jan"));
  // without credit: no credit key at all
  delete v1.credit;
  const noCredit = await P.decodeFragment("#v=1&d=" + b64u(Buffer.from(JSON.stringify(v1))));
  assert.equal("credit" in noCredit, false);
  // the web variant
  const web = { v: 1, src: "web", name: "x", vid: "0A12", pid: "0001", eq: "HID", ifaces: [], browser: "Chrome 131" };
  const w = await P.decodeFragment("#v=1&d=" + b64u(Buffer.from(JSON.stringify(web))));
  assert.equal(w.report.src, "web");
  assert.deepEqual(w.report.env, { browser: "Chrome 131" });
  // v1 failures
  assert.equal((await P.decodeFragment("#v=1&d=" + b64u(Buffer.from(JSON.stringify({ ...v1, vid: "zz" }))))).ok, false);
  assert.equal((await P.decodeFragment("#v=1&d=" + b64u(Buffer.from("not json")))).reason, "bad-json");
  assert.equal((await P.decodeFragment("#v=1&d=" + b64u(Buffer.from(JSON.stringify({ ...v1, channel: "nightly" }))))).ok, false);
});

test("codec: a deflate-raw stream made by the browser's CompressionStream decodes", async () => {
  const cs = new CompressionStream("deflate-raw");
  const w = cs.writable.getWriter();
  w.write(new TextEncoder().encode(JSON.stringify(bareReport()))); w.close();
  const out = new Uint8Array(await new Response(cs.readable).arrayBuffer());
  const back = await P.decodeFragment("#v=2&d=" + b64u(out));
  assert.deepEqual(back.report, bareReport());
});

test("browser build: loaded as a classic script it sets window.WebHidProbe and uses CompressionStream", async () => {
  const code = fs.readFileSync(path.join(HERE, "webhid-probe.js"), "utf8");
  const sandbox = { CompressionStream, DecompressionStream, TextEncoder, TextDecoder, btoa, atob, Uint8Array, Promise, setTimeout, clearTimeout, Event, EventTarget };
  sandbox.window = sandbox;
  vm.runInNewContext(code, sandbox);
  assert.equal(typeof sandbox.WebHidProbe.encodeFragmentV2, "function");
  assert.equal(sandbox.WebHidProbe.KNOWN_DEVICES.length, 0);
  sandbox.WebHidProbe.setKnownDevices(JSON.parse(fs.readFileSync(path.join(HERE, "known-devices.json"), "utf8")));
  assert.deepEqual(sandbox.WebHidProbe.KNOWN_DEVICES, P.KNOWN_DEVICES);
  assert.ok(Object.isFrozen(sandbox.WebHidProbe.KNOWN_DEVICES[0].nameAliases));
  const frag = await sandbox.WebHidProbe.encodeFragmentV2(JSON.parse(JSON.stringify(bareReport())));
  assert.match(frag, /^#v=2&d=/);
  assert.deepEqual(rawJson(frag), bareReport());
  const back = await sandbox.WebHidProbe.decodeFragment(frag);
  assert.equal(back.ok, true);
  assert.deepEqual(JSON.parse(JSON.stringify(back.report)), bareReport());
  assert.deepEqual((await P.decodeFragment(frag)).report, bareReport());
});

test("validateFrame: WalkPlay reset/probe candidates are refused in read and write-test", () => {
  const candidates = [
    [0x05, 0x01, 0x02, 0x00, 0xff],
    [0x05, 0x01, 0x01, 0x00, 0xff],
    [0x02, 0x00, 0x00, 0x01, 0xff],
    [0x80, 0x00, 0x00, 0x00, 0xff],
  ];
  for (const c of candidates) {
    refused(() => P.validateFrame(F.walkplay, 0x4b, pad(c, 63), "read"), "forbidden-opcode");
    refused(() => P.validateFrame(F.walkplay, 0x4b, pad(c, 63), "write-test", WPCTX), "write-forbidden");
  }
});

test("validateFrame: Moondrop gen 1 - 0xDC with FLAG 0 or 1 is refused as write-opcode", () => {
  const g1 = (cmd, flag, arg = 1) => pad([0, 0x0d, 0, cmd, flag, 0, 0x23, 0x2d, 0xb3, arg, 0, 0, 0], 61);
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0xdc, 0), "read"), "write-opcode");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0xdc, 1), "read"), "write-opcode");
  refused(() => P.validateFrame(F.moondropGen1, 1, g1(0x5a, 0), "read"), "write-opcode");
});

test("Step 2 KT Micro: non-zero qReservedByte in register 0x27 is preserved on restore", async () => {
  const dev = ktMicro();
  dev.st.regs.set(0x27, [0xe8, 3, 0x00, 0x7f]);
  const probe = await P.probeDevice(dev, FAST);
  const out = await P.runSafeWriteTest(dev, probe, { options: FAST, confirmWrite: async () => true });
  assert.equal(out.verify.status, "passed");
  assert.equal(out.verify.restoredMatch, true);
  assert.equal(dev.st.regs.get(0x27)[3], 0x7f);
});

test("Step 1 safety: band 0 bad-type or disabled blocks Step 2 as unrestorable-backup", async () => {
  // WalkPlay with band 0 type = 0 (unsupported / off)
  const devWp = walkPlay({ slot: 0 });
  const raw0 = devWp.st.records[0].slice();
  raw0[33] = 0; // type 0
  devWp.st.records[0] = raw0;
  const probeWp = await P.probeDevice(devWp, FAST);
  assert.equal(probeWp.canVerifyWrite, false);
  assert.equal(probeWp.verifyBlockedReason, "not-restorable");
  assert.equal(probeWp.backupSnapshot.complete, false);
  assert.equal(probeWp.probe.bandCount, 0);
  assert.throws(() => P.createVerifySession(devWp, probeWp, { consent: true }), (e) => e.code === "verify-blocked");

  // FiiO with band 0 type = 7 (bad type > 6)
  const devFiio = fiio({ slot: 7 });
  devFiio.st.bands[0].type = 7; // type byte > 6
  const probeFiio = await P.probeDevice(devFiio, FAST);
  assert.equal(probeFiio.canVerifyWrite, false);
  assert.equal(probeFiio.verifyBlockedReason, "unrestorable-backup");
});

test("Step 2 replug: rejects mismatched VID, PID, productName, or live slot drift", async () => {
  const dev = ktMicro();
  const probe = await P.probeDevice(dev, FAST);
  const s = P.createVerifySession(dev, probe, { ...FAST, consent: true });
  await s.backup();
  await s.writeTestBand();

  // Mismatched PID
  const wrongPid = ktMicro({ pid: 0x9999 });
  await assert.rejects(s.replug(async () => wrongPid), (e) => e.code === "replug-mismatch");

  // Mismatched VID
  const wrongVid = ktMicro({ vid: 0x3302 });
  await assert.rejects(s.replug(async () => wrongVid), (e) => e.code === "replug-mismatch");

  // Mismatched productName
  const wrongName = ktMicro();
  wrongName.productName = "Completely Different DAC";
  await assert.rejects(s.replug(async () => wrongName), (e) => e.code === "replug-mismatch");

  // Live slot drift after replug on FiiO
  const fDev = fiio({ slot: 7 });
  const fProbe = await P.probeDevice(fDev, FAST);
  const fS = P.createVerifySession(fDev, fProbe, { ...FAST, consent: true });
  await fS.backup();
  await fS.writeTestBand();
  const fAgain = fiio({ slot: 0 }); // drifted to factory preset 0
  await assert.rejects(fS.replug(async () => fAgain), (e) => e.code === "slot-drift");

  await s.restoreOriginalEq();
  // While slot is drifted to 0, restoreOriginalEq throws slot-drift
  await assert.rejects(fS.restoreOriginalEq(), (e) => e.code === "slot-drift");
  fAgain.st.slot = 7;
  fDev.st.slot = 7;
  await fS.restoreOriginalEq();
  await s.close();
  await fS.close();
});

test("selectHidDevice: prioritizes vendor usage pages, filters blocked interfaces, matches family", async () => {
  const mediaOnly = new MockHid({ vendorId: 0x3302, productId: 0x1234, collections: [sameCol(0x0c, 1, 1, 2)] });
  const vendorEq = new MockHid({ vendorId: 0x3302, productId: 0x1234, collections: [sameCol(0x0c, 1, 0x4b, 63, 0xff01)] });
  const dfuIface = new MockHid({ vendorId: 0x3302, productId: 0x1234, collections: [sameCol(0x0c, 1, 1, 2)] });
  const selected = P.selectHidDevice([mediaOnly, vendorEq]);
  assert.equal(selected, vendorEq);

  // Single device passthrough
  assert.equal(P.selectHidDevice(vendorEq), vendorEq);
  assert.equal(P.selectHidDevice([]), null);
  assert.equal(P.selectHidDevice(null), null);

  // Filters DFU meta
  const selectedDfu = P.selectHidDevice([dfuIface, vendorEq], { meta: { hasDfu: false } });
  assert.equal(selectedDfu, vendorEq);

  // probeDevice accepts array and selects proper device
  const wpDev = walkPlay();
  const r = await P.probeDevice([mediaOnly, wpDev], FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.family, "WalkPlay");
});

test("Step 1 Moondrop 0x35D8: slot read 80 0F, length 0x18 read, Q8.8 preamp read, no write", async () => {
  const dev = walkPlay({ vid: 0x35d8, slot: 7, preamp: -2.5 });
  const r = await P.probeDevice(dev, FAST);
  assert.equal(r.outcome, "ok");
  assert.equal(r.canVerifyWrite, false);
  assert.deepEqual(r.probe.slot, { index: 7, label: "PEQ" });
  assert.equal(r.probe.preampDb, -2.5);
  const slotFrame = r.probe.frames.find((f) => f.tx === "80 0F");
  assert.ok(slotFrame, "expected 80 0F slot frame");
  const band0Frame = r.probe.frames.find((f) => f.tx === "80 09 18");
  assert.ok(band0Frame, "expected 80 09 18 band read frame");

  refused(() => P.createVerifySession(dev, r, { ...FAST, consent: true }), "verify-blocked");
  assert.equal(frameWritesOnly(dev).length, 0);
});

test("codec v1: Android DeviceReport shape with probe.hid, no frame op, ver bcd mapping, notes", async () => {
  const androidReport = {
    v: 1, name: "Truthear KEYX", maker: "Truthear Co.", vid: "3302", pid: "4362", ver: "0100",
    eq: "HID \u00B7 64-byte reports",
    ifaces: [{ n: 3, alt: 0, cls: 3, sub: 0, pro: 0, eps: [{ a: "86", t: "int", d: "in", m: 64 }] }],
    phone: "Pixel 9 Pro", android: "16", sdk: 36, app: "1.9.0", channel: "release",
    credit: "  Tester\u0000\u001F  ",
    probe: {
      family: "WalkPlay",
      frames: [{ tx: "80 0C 00", rx: "80 0C 00 30 2E 32" }],
      hid: [{ i: 3, desc: "06 01 FF 09 01 A1 01" }],
      notes: ["moondrop-gen1-control-pipe"]
    }
  };
  const frag = "#v=1&d=" + b64u(Buffer.from(JSON.stringify(androidReport)));
  const decoded = await P.decodeFragment(frag);
  assert.equal(decoded.ok, true);
  assert.equal(decoded.fromVersion, 1);
  assert.equal(decoded.credit, "Tester");
  assert.equal(decoded.report.usb.bcd, "0100");
  assert.deepEqual(decoded.report.usb.hid, [{ i: 3, desc: "06 01 FF 09 01 A1 01" }]);
  assert.equal(decoded.report.probe.frames[0].tx, "80 0C 00");
  assert.equal("op" in decoded.report.probe.frames[0], false);
  assert.deepEqual(decoded.report.probe.notes, ["moondrop-gen1-control-pipe"]);
});

test("fiioReply: bad terminator 0xEE or bad dataLen is treated as no reply", async () => {
  const dev = fiio({ slot: 7 });
  // Corrupt reply frame handler: tamper with byte 0xEE
  const origHandler = dev.handler;
  dev.handler = (id, d, self) => {
    const res = origHandler(id, d, self);
    if (res && res[4] === 0x16) {
      const corrupted = new Uint8Array(res);
      corrupted[8] = 0xAA; // not 0xEE
      return corrupted;
    }
    return res;
  };
  const r = await P.probeDevice(dev, FAST);
  // Slot read failed due to corrupt terminator -> incomplete read
  assert.equal(r.canVerifyWrite, false);
});

test("decodeFragment: strips control characters and whitespace from v1 credit", async () => {
  const v1 = { v: 1, name: "DAC", vid: "3302", pid: "1234", eq: "HID", ifaces: [], phone: "P", android: "16", sdk: 36, app: "1.0", channel: "release", credit: "  \u0001\u001F Bob \u007F  " };
  const res = await P.decodeFragment("#v=1&d=" + b64u(Buffer.from(JSON.stringify(v1))));
  assert.equal(res.ok, true);
  assert.equal(res.credit, "Bob");
});

test("exports: selectHidDevice is exported and usable as standalone helper", () => {
  assert.equal(typeof P.selectHidDevice, "function");
});

test("the package touches nothing but the probe: no 0x54 and no 0x21 frame can be built by any listed path", () => {
  // every read frame of every family passes; none of them is a 0x54 report or a FiiO 0x21 command
  const src = fs.readFileSync(path.join(HERE, "webhid-probe.js"), "utf8");
  assert.ok(!/sendReport\(\s*0x54/.test(src));
  assert.ok(!/fiioBuild\([^)]*0x21/.test(src));
  assert.ok(!/\/Users\/|@gmail|@icloud|@proton/i.test(src));
});

/* ---------- the unplug check (replug) of the app's report ---------- */

const replugBandsP = (g5 = -1.5) => [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000].map((f, i) => ({ i, type: "PEAK", f, g: i === 5 ? g5 : 0, q: 1.41, enabled: true }));
const replugFullP = () => ({ kept: true, sent: { preampDb: -6, bands: replugBandsP() }, after: { slot: 3, preampDb: -6, bands: replugBandsP() } });
const appReport = (replug) => ({
  v: 2, src: "app",
  usb: { vid: "3302", pid: "1234", name: "Test DAC", eqControl: "HID · 63-byte reports" },
  probe: bareReport().probe,
  verify: { status: "passed", testBand: { i: 0, type: "PEAK", f: 1000, g: -1, q: 1 }, readbackMatch: true, replugTested: true, persistedAfterReplug: true, restoredMatch: true },
  ...(replug === undefined ? {} : { replug }),
  env: { phone: "Pixel 9", android: "16", sdk: 36, app: "1.9.5", channel: "beta", ver: "1.9.6-test5" },
});
const packLink = (obj) => "#v=2&d=" + b64u(zlib.deflateRawSync(Buffer.from(JSON.stringify(obj))));

test("replug: a full unplug check survives the codec unchanged, in the position next to verify", async () => {
  const back = await P.decodeFragment(packLink(appReport(replugFullP())));
  assert.equal(back.ok, true);
  assert.deepEqual(back.report.replug, replugFullP());
  assert.deepEqual(Object.keys(back.report), ["v", "src", "usb", "probe", "verify", "replug", "env"]);
  // and through the encoder
  const again = await P.decodeFragment(await P.encodeFragmentV2(back.report));
  assert.deepEqual(again.report, back.report);
});

test("replug: sent null with a note, after null with a note, absent slot stays absent and null stays null", async () => {
  const sentNull = appReport({ kept: false, sent: null, after: { slot: null, preampDb: null, bands: replugBandsP() }, note: "sent: not an EQ Contour can open (band 4 type)" });
  const a = (await P.decodeFragment(packLink(sentNull))).report.replug;
  assert.deepEqual(a, sentNull.replug);
  const afterNull = appReport({ kept: false, sent: { preampDb: -6, bands: replugBandsP() }, after: null, note: "after: not an EQ Contour can open (band 4 type)" });
  assert.deepEqual((await P.decodeFragment(packLink(afterNull))).report.replug, afterNull.replug);
  const noSlot = appReport({ kept: true, sent: { preampDb: 0, bands: [] }, after: { preampDb: 0, bands: [] } });
  assert.deepEqual((await P.decodeFragment(packLink(noSlot))).report.replug, noSlot.replug);
  assert.equal("slot" in (await P.decodeFragment(packLink(noSlot))).report.replug.after, false);
  // a missing side is read as "not read / not kept"
  assert.deepEqual((await P.decodeFragment(packLink(appReport({ kept: true })))).report.replug, { kept: true, sent: null, after: null });
});

test("replug: a malformed unplug check is rejected (schema:replug...), anything else inside is dropped", async () => {
  const bad = async (replug) => (await P.decodeFragment(packLink(appReport(replug)))).reason;
  assert.match(await bad("yes"), /^schema:replug$/);
  assert.match(await bad({ sent: null, after: null }), /^schema:replug\.kept$/);
  assert.match(await bad({ kept: 1 }), /^schema:replug\.kept$/);
  assert.match(await bad({ kept: true, sent: { preampDb: 0 } }), /^schema:replug\.sent$/);
  assert.match(await bad({ kept: true, sent: { preampDb: 0, bands: new Array(33).fill({ i: 0, type: "PEAK", f: 1, g: 0, q: 1 }) } }), /^schema:replug\.sent$/);
  assert.match(await bad({ kept: true, after: { slot: 256, preampDb: 0, bands: [] } }), /^schema:replug\.after\.slot$/);
  assert.match(await bad({ kept: true, sent: { preampDb: 129, bands: [] } }), /^schema:replug\.sent\.preampDb$/);
  assert.match(await bad({ kept: true, sent: { preampDb: 0, bands: [{ i: 32, type: "PEAK", f: 1, g: 0, q: 1 }] } }), /^schema:replug\.sent\.bands\[0\]\.i$/);
  assert.match(await bad({ kept: true, after: { slot: 1, preampDb: 0, bands: [{ i: 0, type: "pe ak", f: 1, g: 0, q: 1 }] } }), /^schema:replug\.after\.bands\[0\]$/);
  assert.match(await bad({ kept: true, note: "see https://example.com" }), /^schema:replug\.note$/);
  assert.match(await bad({ kept: true, note: "" }), /^schema:replug\.note$/);
  assert.match(await bad({ kept: true, note: "x".repeat(121) }), /^schema:replug\.note$/);

  const dirty = replugFullP();
  dirty.extra = 1; dirty.sent.slot = 9; dirty.sent.bands[0].extra = "x"; dirty.after.note = "x"; dirty.after.credit = "Alex"; dirty.after.bands[1].serial = "123";
  assert.deepEqual((await P.decodeFragment(packLink(appReport(dirty)))).report.replug, replugFullP());
});

test("replug: only an app report carries it; a web report drops it, and an old report is unchanged", async () => {
  const web = { ...bareReport(), replug: replugFullP() };
  assert.equal("replug" in P.validateReport(web).report, false);
  const old = appReport(undefined);
  const checked = P.validateReport(old);
  assert.equal(checked.ok, true);
  assert.equal("replug" in checked.report, false);
  assert.deepEqual(Object.keys(checked.report), ["v", "src", "usb", "probe", "verify", "env"]);
  assert.deepEqual(checked.report.env, { phone: "Pixel 9", android: "16", sdk: 36, app: "1.9.5", channel: "beta", ver: "1.9.6-test5" });
});

/* ---------- the tester's answers (model, maker app, tone check) ---------- */

const withAnswers = (answers) => ({ ...appReport(undefined), answers });
const answersOf = (report) => P.validateReport(report).report.answers;

test("answers: good values are kept and cleaned, in the position before env, and survive the codec", async () => {
  const good = withAnswers({ model: "  JCally   JM6\tPro ", makerApp: "FiiO Control", tone: "1000" });
  const checked = P.validateReport(good);
  assert.equal(checked.ok, true);
  assert.deepEqual(checked.report.answers, { model: "JCally JM6 Pro", makerApp: "FiiO Control", tone: "1000" });
  assert.deepEqual(Object.keys(checked.report), ["v", "src", "usb", "probe", "verify", "answers", "env"]);
  const back = await P.decodeFragment(await P.encodeFragmentV2(good));
  assert.equal(back.ok, true);
  assert.deepEqual(back.report, checked.report);
  // a link of the app made with answers decodes the same
  assert.deepEqual((await P.decodeFragment(packLink(good))).report.answers, checked.report.answers);
});

test("answers: too long is cut to 80, a link inside is removed, control and markup characters are lost, a bad answer never rejects the report", () => {
  assert.equal(answersOf(withAnswers({ model: "x".repeat(200) })).model, "x".repeat(80));
  assert.deepEqual(answersOf(withAnswers({ model: "Moondrop https://evil.example/x Dawn", makerApp: "www.example.com" })), { model: "Moondrop Dawn" });
  assert.deepEqual(answersOf(withAnswers({ model: "a ww​w.example.com b" })), { model: "a b" });
  assert.deepEqual(answersOf(withAnswers({ model: "A`B<script>C\u0007D‮E@F" })), { model: "ABscriptCDEF" });
  // bad tone dropped, other answers stay; unknown keys, credit and contact inside never survive; wrong types are dropped
  assert.deepEqual(answersOf(withAnswers({ model: "Box", tone: "750", note: "x", contact: "me@example.com", credit: "Nick" })), { model: "Box" });
  assert.deepEqual(answersOf(withAnswers({ model: 5, makerApp: ["x"], tone: 1000 })), undefined);
  assert.deepEqual(answersOf(withAnswers({ tone: "none" })), { tone: "none" });
  for (const t of ["500", "1000", "2000"]) assert.deepEqual(answersOf(withAnswers({ tone: t })), { tone: t });
  // empty = absent, not an object = absent, the report still validates
  for (const empty of [{}, { model: "  ", makerApp: "`" }, "text", [], null, 7]) {
    const c = P.validateReport(withAnswers(empty));
    assert.equal(c.ok, true, JSON.stringify(empty));
    assert.equal("answers" in c.report, false, JSON.stringify(empty));
  }
  // answers of a computer report too, and the old report without answers is byte for byte what it was
  const web = P.validateReport({ ...bareReport(), answers: { model: "Box" } });
  assert.deepEqual(web.report.answers, { model: "Box" });
  assert.equal("answers" in P.validateReport(appReport(undefined)).report, false);
  assert.deepEqual(P.cleanAnswers({ model: "a", unknown: 1 }), { model: "a" });
  assert.equal(P.cleanAnswers("x"), undefined);
});
