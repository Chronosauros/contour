/*
  webhid-probe.js - the WebHID side of the "report this DAC" flow (Etap 1, Pakiet 1A).

  One isomorphic module: a classic <script> in the browser (window.WebHidProbe) and CommonJS in Node (module.exports). No dependencies.
  It is the web twin of android/core/.../native/UnknownProbe.kt: the same allow-list of five chip families, the same hard stops, the same
  timeouts. Everything here is data-in / data-out; the page decides what to show.

  What it does
    1. KNOWN_DEVICES / findKnownDevice: every device of devices/*.json that has a device page (a device Contour already supports needs no probe); the records of TESTER_ONLY in android/tools/site/devices/gen_device_pages.py are left out in the release.
    2. isDeviceBlocked, matchFamilyGate, isPlainAdapter: which device gets NO frame at all, and which one passes the gate of a family
       (VID AND the shape of the WebHID report descriptor: report id, Output/Input size in one collection, usage page).
    3. validateFrame: the runtime check that runs on EVERY frame right before device.sendReport() - never a report id other than the family's,
       never 0x54, in "read" mode only the listed read opcodes, in "write-test" mode only band 0 on KT Micro and FiiO.
    4. probeDevice (Step 1, read only): firmware / slot / preamp / bands / frames and a full immutable backupSnapshot.
    5. createVerifySession / runSafeWriteTest (Step 2, optional, only when canVerifyWrite): backup -> write ONE band (PEAK -1.0 dB, 1000 Hz,
       Q 1.0 on band 0) -> read back -> optional replug -> restore the exact backup (also in finally, also by restoreOriginalEq()).
    6. encodeFragmentV2 / decodeFragment: the link format #v=2&d=<base64url(deflate-raw(JSON))> and the old #v=1&d=<base64url(JSON)>.
       The URL never carries personal data (credit, contact, email, serial, serialNumber, profiles are removed before encoding and on decoding).

  Never, whatever a caller asks: report id 0x54, FiiO command 0x21, a device with an interface of class 0xFE (DFU), VID 0x0A12 (a Bluetooth chip
  vendor shared by many brands; descriptor only), a write without the complete backup of Step 1, a write to a factory preset or a bypass slot,
  any write to a WalkPlay DAC (including Moondrop VID 0x35D8), a Moondrop gen-1 cable (its biquads cannot be read back) or a
  Synaptics CAPE device (the seven (VID, PID) pairs of CAPE_PAIRS only, report only).
  Every value from a device or from a link goes to the page with textContent only.
*/
(function (root, factory) {
  "use strict";
  var api = factory();
  if (typeof module === "object" && module && module.exports) module.exports = api;
  else if (root) root.WebHidProbe = api;
})(typeof window !== "undefined" ? window : typeof self !== "undefined" ? self : typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  var REPLY_TIMEOUT_MS = 500;
  var MAX_ATTEMPTS = 2;
  var MAX_FRAGMENT = 24000;
  var MAX_INFLATED_BYTES = 262144;
  var MAX_REPLY_BYTES = 64;
  var NEVER_REPORT = 0x54;
  var VID_SHARED_BLUETOOTH = 0x0A12;
  var CLASS_DFU = 0xFE;
  var FIIO_NEVER_COMMAND = 0x21;

  var nodeZlib = null;
  try {
    if (typeof module === "object" && module && module.exports && typeof require === "function") nodeZlib = require("zlib");
  } catch (e) { nodeZlib = null; }

  /* ================================================================================================================================ */
  /* small helpers                                                                                                                    */
  /* ================================================================================================================================ */

  class ProbeSafetyError extends Error {
    constructor(code, message) {
      super(message || code);
      this.name = "ProbeSafetyError";
      this.code = code;
    }
  }

  function toBytes(x) {
    if (x instanceof Uint8Array) return new Uint8Array(x);
    if (typeof ArrayBuffer !== "undefined" && x instanceof ArrayBuffer) return new Uint8Array(x.slice(0));
    if (x && typeof x === "object" && x.buffer && typeof x.byteLength === "number" && !Array.isArray(x)) return new Uint8Array(new Uint8Array(x.buffer, x.byteOffset || 0, x.byteLength));
    if (Array.isArray(x)) {
      var out = new Uint8Array(x.length);
      for (var i = 0; i < x.length; i++) {
        if (typeof x[i] !== "number" || x[i] < 0 || x[i] > 255 || Math.floor(x[i]) !== x[i]) throw new TypeError("not a byte: " + x[i]);
        out[i] = x[i];
      }
      return out;
    }
    throw new TypeError("not bytes");
  }

  function hex2(n) { return (n < 16 ? "0" : "") + n.toString(16).toUpperCase(); }
  function hex4(n) { return ("0000" + (n >>> 0).toString(16)).slice(-4).toUpperCase(); }

  function trimZeros(b) {
    var n = b.length;
    while (n > 0 && b[n - 1] === 0) n--;
    return b.subarray(0, n);
  }

  /** Uppercase hex with a space between the bytes, trailing zero padding left out, at most [max] bytes. */
  function hexFrame(bytes, max) {
    var b = bytes.length > max ? bytes.subarray(0, max) : bytes;
    b = trimZeros(b);
    var parts = new Array(b.length);
    for (var i = 0; i < b.length; i++) parts[i] = hex2(b[i]);
    return parts.join(" ");
  }

  function zerosFrom(d, from) {
    for (var i = from; i < d.length; i++) if (d[i] !== 0) return false;
    return true;
  }

  function bytesEqual(a, b, from, to) {
    for (var i = from; i < to; i++) if ((a[i] | 0) !== (b[i] | 0)) return false;
    return true;
  }

  function u16le(d, i) { return d[i] | (d[i + 1] << 8); }
  function i16le(d, i) { var v = u16le(d, i); return v > 32767 ? v - 65536 : v; }
  function u16be(d, i) { return (d[i] << 8) | d[i + 1]; }
  function i16be(d, i) { var v = u16be(d, i); return v > 32767 ? v - 65536 : v; }
  function u32le(d, i) { return (d[i] | (d[i + 1] << 8) | (d[i + 2] << 16) | (d[i + 3] << 24)) >>> 0; }

  function parseId(x) {
    if (typeof x === "number") return x;
    if (typeof x === "string") {
      var s = x.trim();
      if (/^0x[0-9a-f]+$/i.test(s)) return parseInt(s.slice(2), 16);
      if (/^[0-9a-f]{4}$/i.test(s)) return parseInt(s, 16);
    }
    return NaN;
  }

  function ascii(d, from, to) {
    var s = "";
    for (var i = from; i < to && i < d.length; i++) {
      if (d[i] === 0) break;
      if (d[i] < 0x20 || d[i] > 0x7E) return "";
      s += String.fromCharCode(d[i]);
    }
    return s.trim();
  }

  function round(x, decimals) {
    var f = Math.pow(10, decimals);
    return Math.round(x * f) / f;
  }

  function deepFreeze(o) {
    if (o && typeof o === "object" && !Object.isFrozen(o)) {
      Object.freeze(o);
      Object.keys(o).forEach(function (k) { deepFreeze(o[k]); });
    }
    return o;
  }

  function clone(o) { return o === undefined ? undefined : JSON.parse(JSON.stringify(o)); }

  /* ================================================================================================================================ */
  /* WalkPlay biquad maths (96 kHz, Q30) - the formula of android/core/.../WalkPlay.kt, scaledCoefficients + computeIir               */
  /* ================================================================================================================================ */

  var WP = { READ: 0x80, WRITE: 0x01, CMD_GLOBAL_GAIN: 0x03, CMD_PEQ: 0x09, CMD_VERSION: 0x0C, CMD_EQ_ACTIVE: 0x0F, CMD_PRE_GAIN: 0x23,
             BAND_LEN: 0x18, MOONDROP_BAND_LEN: 0x21, DESIGN_FS: 96000,
             TYPE_LSQ: 1, TYPE_PK: 2, TYPE_HSQ: 3, TYPE_LP: 4, TYPE_HP: 5 };

  /** JS Math.round (the vendor tool's): floor(x + 0.5). */
  function jsRound(x) { return Math.floor(x + 0.5); }

  var COEFFICIENT_NAMES = ["b0", "b1", "b2", "-a1", "-a2"];

  /** 2^30 x [b0, b1, b2, -a1, -a2] / a0, RBJ at rateHz, before rounding. */
  function scaledCoefficients(freq, gainDb, q, typeCode, rateHz) {
    var a = Math.sqrt(Math.pow(10, gainDb / 20));
    var w0 = freq * 6.283185307179586 / rateHz;
    var s = Math.sin(w0);
    var c = Math.cos(w0);
    var alpha = s / (2 * q);
    var b0, b1, b2, a0, a1, a2;
    if (typeCode === WP.TYPE_LSQ || typeCode === WP.TYPE_HSQ) {
      var sa = (s / 2) * Math.sqrt((a + 1 / a) * (1 / q - 1) + 2);
      var k = 2 * Math.sqrt(a) * sa;
      if (typeCode === WP.TYPE_LSQ) {
        b0 = a * ((a + 1) - (a - 1) * c + k); b1 = 2 * a * ((a - 1) - (a + 1) * c);
        b2 = a * ((a + 1) - (a - 1) * c - k); a0 = (a + 1) + (a - 1) * c + k;
        a1 = -2 * ((a - 1) + (a + 1) * c); a2 = (a + 1) + (a - 1) * c - k;
      } else {
        b0 = a * ((a + 1) + (a - 1) * c + k); b1 = -2 * a * ((a - 1) + (a + 1) * c);
        b2 = a * ((a + 1) + (a - 1) * c - k); a0 = (a + 1) - (a - 1) * c + k;
        a1 = 2 * ((a - 1) - (a + 1) * c); a2 = (a + 1) - (a - 1) * c - k;
      }
    } else if (typeCode === WP.TYPE_LP || typeCode === WP.TYPE_HP) {
      if (typeCode === WP.TYPE_LP) { b0 = (1 - c) / 2; b1 = 1 - c; b2 = (1 - c) / 2; }
      else { b0 = (1 + c) / 2; b1 = -(1 + c); b2 = (1 + c) / 2; }
      a0 = 1 + alpha; a1 = -2 * c; a2 = 1 - alpha;
    } else { // PK
      b0 = 1 + alpha * a; b1 = -2 * c; b2 = 1 - alpha * a;
      a0 = 1 + alpha / a; a1 = -2 * c; a2 = 1 - alpha / a;
    }
    var scale = 1073741824.0;
    return [b0 / a0 * scale, b1 / a0 * scale, b2 / a0 * scale, -a1 / a0 * scale, -a2 / a0 * scale];
  }

  /** Null when the biquad fits signed Q30 exactly as computeIir writes it; else why not (compared as doubles, false for NaN and infinity too). */
  function q30Violation(freq, gainDb, q, typeCode, rateHz) {
    var scaled = scaledCoefficients(freq, gainDb, q, typeCode, rateHz === undefined ? WP.DESIGN_FS : rateHz);
    for (var i = 0; i < scaled.length; i++) {
      var k = i < 3 ? jsRound(scaled[i]) : -jsRound(-scaled[i]);
      if (!(k >= -2147483648 && k <= 2147483647)) return "Coefficient " + COEFFICIENT_NAMES[i] + "=" + k + " not representable as signed Q30";
    }
    return null;
  }

  /** computeIIRFilter: 5 x int32 little-endian, Q30 - b0, b1, b2, -a1, -a2 over a0. Throws when a coefficient does not fit Q30 (never wrapped). */
  function computeIir(freq, gainDb, q, typeCode, rateHz) {
    var values = scaledCoefficients(freq, gainDb, q, typeCode, rateHz === undefined ? WP.DESIGN_FS : rateHz);
    for (var j = 0; j < values.length; j++) if (!isFinite(values[j])) throw new Error("non-finite biquad coefficients");
    var violation = q30Violation(freq, gainDb, q, typeCode, rateHz);
    if (violation) throw new Error(violation);
    var out = new Uint8Array(20);
    for (var i = 0; i < 5; i++) {
      var n = (i < 3 ? jsRound(values[i]) : -jsRound(-values[i])) | 0;
      out[i * 4] = n & 0xFF;
      out[i * 4 + 1] = (n >> 8) & 0xFF;
      out[i * 4 + 2] = (n >> 16) & 0xFF;
      out[i * 4 + 3] = (n >> 24) & 0xFF;
    }
    return out;
  }

  /* ================================================================================================================================ */
  /* the catalog of supported DACs (every record of devices/*.json)                                                                   */
  /* ================================================================================================================================ */

  var KNOWN_DEVICES = deepFreeze([
    { id: "aful-ember-01", name: "AFUL EMBER-01", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x44D9, productName: "AFUL EMBER-01", matchByName: true, nameAliases: [] },
    { id: "crinear-protocol-max", name: "CrinEar Protocol Max", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x43CC, productName: "Protocol Max", matchByName: false, nameAliases: [] },
    { id: "crinear-protocol-micro", name: "CrinEar Protocol Micro", family: "walkplay", status: "stable", bands: 8, vid: 0x3302, pid: 0xC20F, productName: "unknown", matchByName: false, nameAliases: [] },
    { id: "epz-tp65", name: "EPZ TP65", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x4325, productName: "TP65", matchByName: true, nameAliases: [] },
    { id: "fosi-audio-ds3", name: "Fosi Audio DS3", family: "fosi", status: "stable", bands: 32, vid: 0x152A, pid: 0x889B, productName: "Fosi Audio DS3", matchByName: true, nameAliases: [], altIds: [{ vid: 0x20B1, pid: 0x80D5, productName: "Fosi Audio DS3" }] },
    { id: "fiio-air-link", name: "FiiO Air Link", family: "fiio", status: "stable", bands: 10, vid: 0x2972, pid: 0x0158, productName: "FIIO Air Link", matchByName: true, nameAliases: [], altIds: [{ pid: 0x4033, productName: "FIIO Air Link" }] },
    { id: "fiio-ja11", name: "FiiO JadeAudio JA11", family: "fiio", status: "stable", bands: 5, vid: 0x2972, pid: 0x0102, productName: "JadeAudio JA11", matchByName: true, nameAliases: [], altIds: [{ pid: 0x0101, productName: "JadeAudio JA11" }] },
    { id: "fiio-jiezi", name: "FiiO JadeAudio JIEZI", family: "fiio", status: "stable", bands: 10, vid: 0x2972, pid: 0x0151, productName: "JadeAudio JIEZI", matchByName: true, nameAliases: [], altIds: [{ pid: 0x0150, productName: "JadeAudio JIEZI" }] },
    { id: "fiio-k13-r2r", name: "FiiO K13 R2R", family: "fiio", status: "stable", bands: 10, vid: 0x2972, pid: 0x0120, productName: "FIIO K13 R2R", matchByName: false, nameAliases: [] },
    { id: "fiio-ka15", name: "FiiO KA15", family: "fiio", status: "stable", bands: 10, vid: 0x2972, pid: 0x0104, productName: "FIIO KA15", matchByName: false, nameAliases: [], altIds: [{ pid: 0x0103, productName: "FIIO KA15" }] },
    { id: "hi-max", name: "TTGK Technology Hi-MAX", family: "walkplay", status: "stable", bands: 8, vid: 0x3302, pid: 0x12CA, productName: "Hi-MAX", matchByName: true, nameAliases: [] },
    { id: "jcally-jm12", name: "JCally JM12", family: "ktmicro", status: "stable", bands: 5, vid: 0x31B2, pid: 0x0111, productName: "KT02H20 HIFI Audio", matchByName: true, nameAliases: [] },
    { id: "kiwi-ears-ad1", name: "Kiwi Ears AD1", family: "ktmicro", status: "stable", bands: 5, vid: 0x3302, pid: 0x20E3, productName: "AD1", matchByName: true, nameAliases: [] },
    { id: "kiwi-ears-ad1-pro", name: "Kiwi Ears AD1 Pro", family: "ktmicro", status: "stable", bands: 5, vid: 0x31B2, pid: 0x0113, productName: "Kiwi Ears AD1 Pro", matchByName: true, nameAliases: [] },
    { id: "kiwi-ears-allegro-mini", name: "Kiwi Ears Allegro Mini", family: "ktmicro", status: "stable", bands: 5, vid: 0x31B2, pid: 0x0111, productName: "Kiwi Ears-Allegro Mini", matchByName: true, nameAliases: ["Kiwi Ears Allegro Mini"] },
    { id: "letshuoer-lc01", name: "LETSHUOER LC01", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x43EF, productName: "LC01", matchByName: true, nameAliases: [] },
    { id: "moondrop-chu-ii-dsp", name: "Moondrop CHU II DSP", family: "ktmicro", status: "stable", bands: 5, vid: 0x31B2, pid: 0x0113, productName: "Chu2 DSP", matchByName: true, nameAliases: [] },
    { id: "moondrop-dawn-pro-2", name: "Moondrop Dawn Pro 2", family: "moondrop", status: "stable", bands: 8, vid: 0x35D8, pid: 0x011D, productName: "DAWN PRO2", matchByName: true, nameAliases: [] },
    { id: "moondrop-dusk", name: "Moondrop DUSK-SP", family: "moondrop-gen1", status: "stable", bands: 9, vid: 0x35D8, pid: 0x1499, productName: "DUSK-SP", matchByName: true, nameAliases: [] },
    { id: "moondrop-echo-a", name: "Moondrop Echo-A", family: "walkplay", status: "records-only", bands: 8, vid: 0x3302, pid: 0x12C5, productName: "ECHO-A", matchByName: false, nameAliases: [] },
    { id: "moondrop-freedsp-mini", name: "Moondrop FreeDSP Mini", family: "moondrop", status: "stable", bands: 8, vid: 0x35D8, pid: 0x98D4, productName: "FreeDSP Mini", matchByName: false, nameAliases: [] },
    { id: "moondrop-may", name: "Moondrop MAY", family: "moondrop-gen1", status: "stable", bands: 9, vid: 0x35D8, pid: 0x1497, productName: "MAY", matchByName: true, nameAliases: [] },
    { id: "nicehck-octave", name: "NiceHCK Octave", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x39C3, productName: "Octave", matchByName: true, nameAliases: [] },
    { id: "snowsky-melody", name: "SnowSky Melody", family: "fiio", status: "stable", bands: 10, vid: 0x2972, pid: 0x0126, productName: "SNOWSKY Melody", matchByName: false, nameAliases: [], altIds: [{ pid: 0x0127, productName: "SNOWSKY Melody" }] },
    { id: "snowsky-retro-nano", name: "SnowSky RETRO NANO", family: "fiio", status: "stable", bands: 10, vid: 0x0A12, pid: 0x4007, productName: "RETRO NANO", matchByName: true, nameAliases: [] },
    { id: "snowsky-tiny-a", name: "SnowSky Tiny A", family: "fiio", status: "stable", bands: 10, vid: 0x2972, pid: 0x0147, productName: "SNOWSKY TINY A", matchByName: false, nameAliases: [], altIds: [{ pid: 0x0146, productName: "SNOWSKY TINY A" }] },
    { id: "tanchjim-space-ii", name: "TANCHJIM SPACE II", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x4381, productName: "TANCHJIM-SPACE II", matchByName: true, nameAliases: [] },
    { id: "trn-black-pearl", name: "TRN Black Pearl", family: "walkplay", status: "stable", bands: 10, vid: 0x3302, pid: 0x43E8, productName: "TE-C", matchByName: false, nameAliases: [] },
    { id: "truthear-keyx", name: "Truthear KEYX", family: "walkplay", status: "stable", bands: 8, vid: 0x3302, pid: 0x4362, productName: "Truthear KEYX", matchByName: true, nameAliases: [] }
  ]);

  /**
   * The record of a device Contour already supports, or null. matchByName: VID and PID and the exact USB product name (the record's productName or one
   * of its nameAliases, compared with ===); otherwise VID and PID alone. altIds (the record's usb.altIds: the same unit under another PID, a FiiO set to
   * UAC 1.0, or under another VID and PID when the entry has its own vid, the Fosi Audio DS3 in UAC 1.0) always need the exact USB product name. [vid] and [pid] are numbers (or "0x3302" / "3302").
   */
  function findKnownDevice(vid, pid, productName) {
    var v = parseId(vid);
    var p = parseId(pid);
    if (!(v >= 0) || !(p >= 0)) return null;
    for (var i = 0; i < KNOWN_DEVICES.length; i++) {
      var k = KNOWN_DEVICES[i];
      if (k.altIds && k.altIds.some(function (a) { return (a.vid === undefined ? k.vid : a.vid) === v && a.pid === p && a.productName === productName; })) return k;
      if (k.vid !== v) continue;
      if (k.pid !== p) continue;
      if (!k.matchByName) return k;
      if (typeof productName === "string" && (productName === k.productName || k.nameAliases.indexOf(productName) >= 0)) return k;
    }
    return null;
  }

  /* ================================================================================================================================ */
  /* the allow-list: five chip families (the table of UnknownProbe.kt), hard stops, the shape gate                                    */
  /* ================================================================================================================================ */

  /**
   * Whether the Synaptics CAPE family is open: the version, the active preset and the bands 1-9 are READ from the CX31993 dongles of CAPE_PAIRS and the answer goes into the report, nothing else. Decision of the owner (06.12.2026):
   * Contour Beta 1.9.3-test1 is built with true, the release 1.9.3 sets false (then these devices get no frame, family none, only the report, as in 1.9.2). It gates only the choice of the family in matchFamilyGate: the label, the
   * report schema, the link decoder and the API accept "Synaptics CAPE" whatever it is, so the reports of the Beta stay readable. Twin: UnknownProbe.CAPE_READ_TESTER in the app.
   */
  var CAPE_READ_TESTER = false;
  /**
   * The (VID, PID) pairs of the CAPE family, exactly these and no others (a set of VIDs times a set of PIDs would also open 06CB:33xx and 3302:159x): 06CB:1594 (issues 34, 43, 45), 06CB:1595 (the JCally JM6 Pro, 10, 27, 29),
   * 3302:33B4 (Audiocular BEAM, 31), 3302:3395 (Audiocular D07, 33), 3302:3366 (KM-HIFI, 40), 3302:3365 (CX31993 384Khz, 44) and 3302:33A7 (Audiocular Spark, 47).
   */
  var CAPE_PAIRS = [[0x06CB, 0x1594], [0x06CB, 0x1595], [0x3302, 0x33B4], [0x3302, 0x3395], [0x3302, 0x3366], [0x3302, 0x3365], [0x3302, 0x33A7]];

  var FAMILIES = deepFreeze({
    // WebHID cannot confirm UAC 2.0 or exclude DFU for any WalkPlay scheme, including Moondrop.
    walkplay: { key: "walkplay", label: "WalkPlay", vids: [0x3302, 0x35D8], reportId: 0x4B, outputBytes: [63], inputBytes: [63], pageRule: "vendor-ff01", canWriteTest: false },
    ktmicro: { key: "ktmicro", label: "KT Micro", vids: [0x31B2, 0x3302], reportId: 0x4B, outputBytes: [10], inputBytes: [10], pageRule: "vendor-ff01", canWriteTest: true },
    fiio: { key: "fiio", label: "FiiO", vids: [0x2972], reportId: 0x07, outputBytes: [63, 65], inputBytes: [63, 65], pageRule: "fiio", canWriteTest: true },
    moondropGen1: { key: "moondrop-gen1", label: "Moondrop gen 1", vids: [0x35D8], reportId: 0x01, outputBytes: [61], inputBytes: [61], pageRule: "consumer", canWriteTest: false },
    // the command channel of the Conexant / Synaptics chips (fwupd: CAPE), whose EQ commands the gen-1 cables use: the pairs of CAPE_PAIRS only, never a whole vendor id (laptop touchpads and fingerprint readers have 06CB, WalkPlay and KT Micro 3302)
    synapticsCape: { key: "synaptics-cape", label: "Synaptics CAPE", vids: [0x06CB, 0x3302], pairs: CAPE_PAIRS, reportId: 0x01, outputBytes: [61], inputBytes: [61], pageRule: "consumer", canWriteTest: false }
  });
  var FAMILY_ORDER = [FAMILIES.walkplay, FAMILIES.ktmicro, FAMILIES.fiio, FAMILIES.moondropGen1, FAMILIES.synapticsCape];
  var FAMILY_LABELS = FAMILY_ORDER.map(function (f) { return f.label; });

  function resolveFamily(x) {
    if (x && typeof x === "object" && x.key) x = x.key;
    for (var i = 0; i < FAMILY_ORDER.length; i++) {
      var f = FAMILY_ORDER[i];
      if (x === f.key || x === f.label || (x === "moondropGen1" && f.key === "moondrop-gen1")) return f;
    }
    return null;
  }

  /** Why a device gets no frame at all: "dfu" (an interface of class 0xFE), "shared-bluetooth-vid" (VID 0x0A12, unless a record of devices/ names it), or null. */
  function isDeviceBlocked(device, meta) {
    if (meta && (meta.hasDfu === true || (Array.isArray(meta.ifaces) && meta.ifaces.some(function (i) { return i && i.cls === CLASS_DFU; })))) return "dfu";
    if (device && device.vendorId === VID_SHARED_BLUETOOTH && !findKnownDevice(device.vendorId, device.productId, device.productName)) return "shared-bluetooth-vid";
    return null;
  }

  function flattenCollections(cols, top, out) {
    (cols || []).forEach(function (c) {
      var t = top || c;
      out.push({ node: c, top: t });
      flattenCollections(c.children, t, out);
    });
    return out;
  }

  function reportBits(rep) {
    var bits = 0;
    var items = (rep && rep.items) || [];
    for (var i = 0; i < items.length; i++) {
      var sz = items[i].reportSize || 0;
      var cnt = items[i].reportCount || 0;
      if (sz > 0 && cnt > 0) bits += sz * cnt;
    }
    return bits;
  }

  /** Exact byte length when the report is byte-aligned (bits > 0 and divisible by 8), else -1 so fractional reports never round up into a family match. */
  function reportExactBytes(rep) {
    var bits = reportBits(rep);
    return bits > 0 && bits % 8 === 0 ? bits / 8 : -1;
  }

  function reportBytes(rep) {
    var bits = reportBits(rep);
    return bits <= 0 ? 0 : Math.floor((bits + 7) / 8);
  }

  /** The pages the items of a report name themselves: HIDReportItem.usages (and usageMinimum/Maximum) carry the page in the high 16 bits. */
  function explicitPages(rep) {
    var pages = [];
    function add(p) { if (pages.indexOf(p) < 0) pages.push(p); }
    (rep.items || []).forEach(function (it) {
      (it.usages || []).forEach(function (u) { if (typeof u === "number" && u > 0xFFFF) add((u >>> 16) & 0xFFFF); });
      [it.usageMinimum, it.usageMaximum].forEach(function (u) { if (typeof u === "number" && u > 0xFFFF) add((u >>> 16) & 0xFFFF); });
    });
    return pages;
  }

  function pageOf(entry) { return typeof entry.node.usagePage === "number" ? entry.node.usagePage : entry.top.usagePage; }
  function usageOf(entry) { return typeof entry.node.usagePage === "number" ? entry.node.usage : entry.top.usage; }

  /** The second half of the gate: the usage page of a report in one collection. A different explicit vendor page (0xFF00, 0x01 ...) always refuses. */
  function pagesOk(fam, entry, rep) {
    var pages = explicitPages(rep);
    var page = pageOf(entry);
    var undefinedDesktop = page === 0x01 && usageOf(entry) === 0x00;
    var i;
    if (fam.pageRule === "vendor-ff01") {
      if (pages.length) { for (i = 0; i < pages.length; i++) if (pages[i] !== 0xFF01) return false; return true; }
      return page === 0xFF01 || page === 0x0C; // 0x0C: the Consumer wrapper Chrome shows for a descriptor whose items carry no usages
    }
    if (fam.pageRule === "fiio") {
      if (pages.length) {
        var allVendor = true, allDesktop = true;
        for (i = 0; i < pages.length; i++) {
          if (!(pages[i] >= 0xFF00 && pages[i] <= 0xFFFF)) allVendor = false;
          if (pages[i] !== 0x01) allDesktop = false;
        }
        return allVendor || (allDesktop && undefinedDesktop);
      }
      return (page >= 0xFF00 && page <= 0xFFFF) || undefinedDesktop;
    }
    if (fam.pageRule === "consumer") {
      for (i = 0; i < pages.length; i++) if (pages[i] !== 0x0C) return false;
      return page === 0x0C;
    }
    return false;
  }

  /**
   * The gate of the allow-list: VID in the family's set (and PID, where the family lists them) AND a collection that holds the family's report id as Output and as Input, of the family's
   * exact byte-aligned sizes (without the report id), on the family's usage page (both Input and Output). Null when blocked or no family matches.
   * A family with [pairs] is open for those (VID, PID) pairs only; the CAPE family only while [capeRead] (default CAPE_READ_TESTER; probeDevice and selectHidDevice pass opts.capeRead, a seam for the tests) is true.
   * Result: { family, key, label, reportId, outputBytes, inputBytes, usagePage }.
   */
  function matchFamilyGate(device, meta, capeRead) {
    if (!device || isDeviceBlocked(device, meta)) return null;
    if (capeRead === undefined) capeRead = CAPE_READ_TESTER;
    var entries = flattenCollections(device.collections, null, []);
    for (var f = 0; f < FAMILY_ORDER.length; f++) {
      var fam = FAMILY_ORDER[f];
      if (fam.key === "synaptics-cape" && !capeRead) continue;
      if (fam.vids.indexOf(device.vendorId) < 0 || (fam.pairs && !fam.pairs.some(function (pr) { return pr[0] === device.vendorId && pr[1] === device.productId; }))) continue;
      for (var e = 0; e < entries.length; e++) {
        var entry = entries[e];
        var out = null, inp = null;
        (entry.node.outputReports || []).forEach(function (r) { if (r.reportId === fam.reportId && !out) out = r; });
        (entry.node.inputReports || []).forEach(function (r) { if (r.reportId === fam.reportId && !inp) inp = r; });
        if (!out || !inp) continue;
        var outBytes = reportExactBytes(out);
        var inBytes = reportExactBytes(inp);
        if (fam.outputBytes.indexOf(outBytes) < 0 || fam.inputBytes.indexOf(inBytes) < 0) continue;
        if (!pagesOk(fam, entry, out) || !pagesOk(fam, entry, inp)) continue;
        return { family: fam, key: fam.key, label: fam.label, reportId: fam.reportId, outputBytes: outBytes, inputBytes: inBytes, usagePage: pageOf(entry) };
      }
    }
    return null;
  }

  /** True for a plain adapter: only short reports (below 16 bytes / 128 bits) of Consumer-page (0x0C) media keys, no vendor page of 0xFF00 and above. */
  function isPlainAdapter(device) {
    if (!device) return false;
    var entries = flattenCollections(device.collections, null, []);
    if (!entries.length) return false;
    for (var i = 0; i < entries.length; i++) {
      var entry = entries[i];
      if (pageOf(entry) !== 0x0C) return false;
      var reps = (entry.node.inputReports || []).concat(entry.node.outputReports || [], entry.node.featureReports || []);
      for (var j = 0; j < reps.length; j++) {
        if (reportBits(reps[j]) >= 128) return false;
        var pages = explicitPages(reps[j]);
        for (var k = 0; k < pages.length; k++) if (pages[k] >= 0xFF00 || pages[k] !== 0x0C) return false;
      }
    }
    return true;
  }

  function hasVendorPage(device) {
    var entries = flattenCollections(device && device.collections, null, []);
    for (var i = 0; i < entries.length; i++) {
      var entry = entries[i];
      if ((pageOf(entry) | 0) >= 0xFF00) return true;
      var reps = (entry.node.inputReports || []).concat(entry.node.outputReports || [], entry.node.featureReports || []);
      for (var j = 0; j < reps.length; j++) {
        var pages = explicitPages(reps[j]);
        for (var k = 0; k < pages.length; k++) if (pages[k] >= 0xFF00) return true;
      }
    }
    return false;
  }

  /**
   * Picks the best HIDDevice from a list returned by Chrome WebHID (where one USB DAC with media keys + PEQ exposes multiple sibling HIDDevice objects).
   * Prefers an unblocked sibling that matches a family gate / known device and carries vendor usage pages (>= 0xFF00) over a bare Consumer (0x0C) media-key
   * collection, falling back to a non-plain sibling and then devices[0] so plainAdapter vs unknownChip is classified accurately.
   */
  function selectHidDevice(devices, opts) {
    opts = opts || {};
    if (!devices) return null;
    if (!Array.isArray(devices)) return devices;
    var pool = devices.filter(Boolean);
    if (!pool.length) return null;
    if (opts.vid !== undefined || opts.pid !== undefined || opts.productName !== undefined) {
      var matching = pool.filter(function (d) {
        if (opts.vid !== undefined && d.vendorId !== opts.vid) return false;
        if (opts.pid !== undefined && d.productId !== opts.pid) return false;
        if (opts.productName !== undefined && String(d.productName || "") !== String(opts.productName || "")) return false;
        return true;
      });
      if (matching.length) pool = matching;
      else return pool[0];
    }
    var meta = opts.meta || null;
    var prefFam = opts.family ? resolveFamily(opts.family) : null;
    var best = pool[0], bestScore = -100;
    for (var i = 0; i < pool.length; i++) {
      var d = pool[i];
      var score;
      if (isDeviceBlocked(d, meta)) {
        score = -10;
      } else {
        var gate = matchFamilyGate(d, meta, opts.capeRead);
        var known = findKnownDevice(d.vendorId, d.productId, d.productName);
        var vendor = hasVendorPage(d);
        var plain = isPlainAdapter(d);
        score = 0;
        if (prefFam && gate && gate.key === prefFam.key) score += 1000;
        if (gate && vendor) score += 500;
        if (gate) score += 400;
        if (known) score += 200;
        if (vendor) score += 100;
        score += plain ? 10 : 50;
      }
      if (score > bestScore) { bestScore = score; best = d; }
    }
    return best;
  }

  /* ---------- runtime validation of every frame, right before device.sendReport() ---------- */

  function g(d, i) { return i < d.length ? d[i] : 0; }

  function refuse(code, message) { throw new ProbeSafetyError(code, message); }

  /** CRC-8/MAXIM (poly 0x31 reflected, init 0) over d[from, to). */
  function crc8Maxim(d, from, to) {
    var crc = 0;
    for (var i = from; i < to; i++) {
      crc ^= d[i];
      for (var b = 0; b < 8; b++) crc = (crc & 1) ? ((crc >>> 1) ^ 0x8C) : (crc >>> 1);
    }
    return crc;
  }

  var WALKPLAY_CANDIDATES = [
    [0x05, 0x01, 0x02, 0x00, 0xFF],
    [0x05, 0x01, 0x01, 0x00, 0xFF],
    [0x02, 0x00, 0x00, 0x01, 0xFF],
    [0x80, 0x00, 0x00, 0x00, 0xFF]
  ];
  var WALKPLAY_NEVER_WRITE = { 0x05: "01 05 (factory reset step)", 0x17: "01 17", 0x01: "01 01 (EQ enable / flash save)", 0x04: "01 04 (offset flash save)", 0x03: "01 03 (preamp)",
    0xFF: "01 FF (firmware update)", 0x1B: "01 1B (noise reduction)", 0x60: "CB1300D frame", 0x22: "CB1300D frame", 0xD3: "CB1300D frame", 0x24: "CB1300D frame" };
  var KT_READ_REGISTERS = [0x24, 0x04, 0x66, 0x01, 0x26, 0x27, 0x28, 0x29, 0x2A, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F];
  var KT_NEVER_WRITE = { 0x43: "0x43 (clear flash)", 0x53: "0x53 (save)", 0x66: "register 0x66 (digital gain)", 0x3B: "register 0x3B (global gain)", 0x24: "register 0x24 (EQ switch)" };

  function isWalkPlayCandidate(d) {
    for (var i = 0; i < WALKPLAY_CANDIDATES.length; i++) {
      var c = WALKPLAY_CANDIDATES[i], match = true;
      for (var j = 0; j < c.length; j++) if (g(d, j) !== c[j]) { match = false; break; }
      if (match) return true;
    }
    return false;
  }

  function checkWalkPlayRead(d) {
    if (isWalkPlayCandidate(d)) refuse("forbidden-opcode", "WalkPlay: reset/probe candidate of another class is never sent");
    var op = g(d, 0), cmd = g(d, 1);
    if (op === WP.WRITE) refuse("write-opcode", "WalkPlay: 01 xx is a write opcode, never sent in read mode");
    if (op !== WP.READ) refuse("unknown-opcode", "WalkPlay: opcode " + hex2(op) + " is not a listed read");
    var ok = false;
    if (cmd === 0x0C || cmd === 0x0F || cmd === 0x23) ok = g(d, 2) === 0 && zerosFrom(d, 3);
    else if (cmd === 0x03) ok = (g(d, 2) === 0 || g(d, 2) === 1) && zerosFrom(d, 3);
    else if (cmd === 0x09) ok = (g(d, 2) === 0 || g(d, 2) === 0x18) && g(d, 3) === 0 && g(d, 4) < 16 && g(d, 5) === 0 && zerosFrom(d, 6);
    if (!ok) refuse("unknown-opcode", "WalkPlay: 80 " + hex2(cmd) + " is not a listed read");
  }

  function checkWalkPlayWrite(d, ctx) {
    if (isWalkPlayCandidate(d)) refuse("forbidden-opcode", "WalkPlay: reset/probe candidate of another class is never sent");
    var op = g(d, 0), cmd = g(d, 1);
    if (!ctx || typeof ctx.vid !== "number" || !Number.isInteger(ctx.slot)) refuse("no-context", "WalkPlay write test needs the VID and active slot");
    if (op !== WP.WRITE) refuse("not-a-write-test-frame", "WalkPlay: only the band-0 test write and the RAM apply are write-test frames");
    if (cmd === 0x09) {
      if (d.length < 37) refuse("bad-size", "WalkPlay band write is 37 bytes");
      if (g(d, 3) !== 0 || g(d, 4) !== 0 || g(d, 5) !== 0 || g(d, 6) !== 0) refuse("not-band-0", "WalkPlay: the test writes band 0 only");
      var expectedLen = ctx.vid === 0x35D8 ? WP.MOONDROP_BAND_LEN : WP.BAND_LEN;
      if (g(d, 2) !== expectedLen) refuse("bad-size", "WalkPlay: band length byte is " + hex2(expectedLen) + ", got " + hex2(g(d, 2)));
      var type = g(d, 33);
      if (type < 1 || type > 5) refuse("bad-type", "WalkPlay: filter type code " + type);
      if (g(d, 34) !== 0 || g(d, 36) !== 0 || !zerosFrom(d, 37)) refuse("bad-padding", "WalkPlay: band write bytes 34, 36 and the padding are 0");
      var slot = g(d, 35);
      if (ctx.vid === 0x35D8 && (slot < 7 || ctx.slot < 7)) refuse("factory-slot", "Moondrop (VID 35D8): slot " + slot + " is a factory preset, never written (only slot 7 and above)");
      if (slot !== ctx.slot || ctx.slot < 0 || ctx.slot > 255) refuse("slot-drift", "WalkPlay: the write names slot " + slot + ", the backup is of slot " + ctx.slot);
      return;
    }
    if (cmd === 0x0A) {
      if (ctx.vid === 0x35D8 && ctx.slot < 7) refuse("factory-slot", "Moondrop (VID 35D8): slot " + ctx.slot + " is a factory preset, never written");
      var apply = [0x01, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF, 0x00];
      for (var i = 0; i < apply.length; i++) if (g(d, i) !== apply[i]) refuse("bad-apply", "WalkPlay: the only apply is 01 0A 04 00 00 FF FF 00");
      if (!zerosFrom(d, 8)) refuse("bad-padding", "WalkPlay apply padding");
      return;
    }
    if (WALKPLAY_NEVER_WRITE[cmd]) refuse("forbidden-opcode", "WalkPlay: " + WALKPLAY_NEVER_WRITE[cmd] + " is never sent");
    refuse("unknown-opcode", "WalkPlay: 01 " + hex2(cmd) + " is not a write-test frame");
  }

  function checkKtHeader(d) {
    if (d.length < 10) refuse("bad-size", "KT Micro frames are 10 bytes");
    if (g(d, 1) !== 0 || g(d, 2) !== 0 || g(d, 3) !== 0 || g(d, 5) !== 0) refuse("bad-header", "KT Micro: bytes 1-3 and 5 are 0");
  }

  function checkKtRead(d) {
    checkKtHeader(d);
    var reg = g(d, 0);
    if (g(d, 4) !== 0x52) refuse(g(d, 4) === 0x57 || g(d, 4) === 0x53 || g(d, 4) === 0x43 ? "write-opcode" : "unknown-opcode", "KT Micro: only command 0x52 (read) in read mode, got " + hex2(g(d, 4)));
    if (KT_READ_REGISTERS.indexOf(reg) < 0) refuse("unknown-register", "KT Micro: register " + hex2(reg) + " is not a listed read");
    var tail = reg === 0x24 ? (g(d, 6) === 3 && g(d, 7) === 0 && g(d, 8) === 0 && g(d, 9) === 0) : (g(d, 6) === 0 && g(d, 7) === 0 && g(d, 8) === 0 && g(d, 9) === 0);
    if (!tail || !zerosFrom(d, 10)) refuse("bad-padding", "KT Micro read: value bytes and padding");
  }

  function checkKtWrite(d) {
    checkKtHeader(d);
    var cmd = g(d, 4), reg = g(d, 0);
    if (cmd === 0x43 || cmd === 0x53) refuse("forbidden-opcode", "KT Micro: " + KT_NEVER_WRITE[cmd] + " is never sent");
    if (cmd !== 0x57) refuse("not-a-write-test-frame", "KT Micro: only the 0x57 band write is a write-test frame");
    if (KT_NEVER_WRITE[reg]) refuse("forbidden-opcode", "KT Micro: " + KT_NEVER_WRITE[reg] + " is never written");
    if (reg !== 0x26 && reg !== 0x27) refuse("not-band-0", "KT Micro: the test writes registers 0x26 and 0x27 (band 0) only");
    if (!zerosFrom(d, 10)) refuse("bad-padding", "KT Micro write padding");
  }

  /** The FiiO envelope: [BB 0B | AA 0A] 00 SEQ CMD LEN data CRC EE, CRC-8/MAXIM over everything before it. */
  function parseFiioFrame(d) {
    if (d.length < 8) refuse("bad-size", "FiiO frame shorter than 8 bytes");
    var get = g(d, 0) === 0xBB && g(d, 1) === 0x0B;
    var set = g(d, 0) === 0xAA && g(d, 1) === 0x0A;
    if (!get && !set) refuse("bad-header", "FiiO: header is BB 0B or AA 0A");
    if (g(d, 2) !== 0) refuse("bad-header", "FiiO: byte 2 is 0");
    var len = g(d, 5);
    var end = 6 + len + 1;
    if (end >= d.length) refuse("bad-size", "FiiO: frame shorter than its length byte says");
    if (g(d, end) !== 0xEE) refuse("bad-terminator", "FiiO: the frame ends in EE");
    if (g(d, 6 + len) !== crc8Maxim(d, 0, 6 + len)) refuse("bad-crc", "FiiO: CRC-8/MAXIM mismatch");
    if (!zerosFrom(d, end + 1)) refuse("bad-padding", "FiiO frame padding");
    return { get: get, cmd: g(d, 4), len: len };
  }

  function checkFiioRead(d) {
    var f = parseFiioFrame(d);
    if (f.cmd === FIIO_NEVER_COMMAND) refuse("forbidden-opcode", "FiiO: command 0x21 (factory reset) is never sent");
    if (!f.get) refuse("write-opcode", "FiiO: AA 0A is a write header, never sent in read mode");
    if ([0x16, 0x18, 0x17, 0x15].indexOf(f.cmd) < 0) refuse("unknown-opcode", "FiiO: command " + hex2(f.cmd) + " is not a listed read");
    if (f.cmd === 0x15) { if (f.len !== 1 || g(d, 6) >= 20) refuse("bad-size", "FiiO band read: LEN 1 and an index below 20"); }
    else if (f.len !== 0) refuse("bad-size", "FiiO read: no data bytes");
  }

  function fiioSlotWritable(slot) {
    return Number.isInteger(slot) && (slot === 7 || (slot >= 160 && slot <= 169));
  }

  function checkFiioWrite(d, ctx) {
    var f = parseFiioFrame(d);
    if (f.cmd === FIIO_NEVER_COMMAND) refuse("forbidden-opcode", "FiiO: command 0x21 (factory reset) is never sent");
    if (f.get) refuse("not-a-write-test-frame", "FiiO: only the AA 0A band write is a write-test frame");
    if (f.cmd !== 0x15) refuse("forbidden-opcode", "FiiO: command " + hex2(f.cmd) + " is not the band write (0x15)");
    if (f.len !== 8) refuse("bad-size", "FiiO band write: LEN 8");
    if (g(d, 6) !== 0) refuse("not-band-0", "FiiO: the test writes band 0 only");
    if (u16be(d, 11) === 0) refuse("unrestorable-backup");
    if (g(d, 13) > 6) refuse("bad-type", "FiiO: filter type byte " + g(d, 13));
    if (!ctx || !Number.isInteger(ctx.slot)) refuse("no-context", "FiiO write test needs the active slot");
    if (!fiioSlotWritable(ctx.slot)) refuse("factory-slot", "FiiO: slot " + ctx.slot + " is a factory preset or the bypass, never written");
  }

  var GEN1_HEADER = [0x00, 0x0D, 0x00];
  var CAPE_VERSION = 0x03;
  /** The gen-1 reads; a Synaptics CAPE device is also asked for the version (CMD 0x03, no argument). 0xC8, 0xC9, 0xCA (firmware update), 0xAF (reset) and 0xDC (write) are on the same channel and are never a listed read. */
  function checkGen1Read(d, fam) {
    var name = fam.label;
    if (d.length < 13) refuse("bad-size", name + " read is at least 13 bytes");
    var i;
    for (i = 0; i < 3; i++) if (g(d, i) !== GEN1_HEADER[i]) refuse("bad-header", name + ": 00 0D 00");
    if (g(d, 6) !== 0x23 || g(d, 7) !== 0x2D || g(d, 8) !== 0xB3 || g(d, 5) !== 0) refuse("bad-header", name + ": 00 23 2D B3");
    if (g(d, 4) !== 1) refuse("write-opcode", name + ": FLAG 0 is a write, never sent");
    var cmd = g(d, 3);
    var arg = u32le(d, 9);
    if (cmd === CAPE_VERSION && fam.key === "synaptics-cape") { if (arg !== 0) refuse("bad-argument", name + " version read: no argument"); }
    else if (cmd === 0x5A) { if (arg !== 0x5A) refuse("bad-argument", name + " preset read: argument 5A"); }
    else if (cmd === 0xDD) { if (arg < 1 || arg > 9) refuse("bad-argument", name + " band read: band 1-9"); }
    else refuse(cmd === 0xDC ? "write-opcode" : "unknown-opcode", name + ": command " + hex2(cmd) + " is not a listed read");
    if (!zerosFrom(d, 13)) refuse("bad-padding", name + " read padding");
  }

  /**
   * Called ALWAYS right before device.sendReport(reportId, payload). [family]: a row of FAMILIES (or its key / label); [payload]: the bytes after the report id
   * (zero padding allowed); [mode]: "read" or "write-test"; [ctx]: { vid, slot } of the device and its backed-up active slot (required for a write test).
   * Returns the payload as a Uint8Array; throws ProbeSafetyError (code in .code) for anything not on the allow-list.
   */
  function validateFrame(family, reportId, payload, mode, ctx) {
    var fam = resolveFamily(family);
    if (!fam) refuse("unknown-family", "validateFrame: unknown family");
    if (reportId === NEVER_REPORT) refuse("report-0x54", "report 0x54 (bootloader unlock) is never sent");
    if (reportId !== fam.reportId) refuse("wrong-report-id", fam.label + ": report id is " + fam.reportId + ", not " + reportId);
    if (mode !== "read" && mode !== "write-test") refuse("bad-mode", "mode is read or write-test");
    var d;
    try { d = toBytes(payload); } catch (e) { refuse("bad-payload", "payload is not bytes"); }
    if (d.length === 0 || d.length > Math.max.apply(null, fam.outputBytes)) refuse("bad-size", fam.label + ": payload size " + d.length);
    if (mode === "write-test" && !fam.canWriteTest) {
      refuse("write-forbidden", fam.label + (fam.key === "walkplay" ? ": no write test" : ": no write is ever sent (its coefficients cannot be read back)"));
    }
    if (fam.key === "walkplay") (mode === "read" ? checkWalkPlayRead(d) : checkWalkPlayWrite(d, ctx));
    else if (fam.key === "ktmicro") (mode === "read" ? checkKtRead(d) : checkKtWrite(d));
    else if (fam.key === "fiio") (mode === "read" ? checkFiioRead(d) : checkFiioWrite(d, ctx));
    else (mode === "read" ? checkGen1Read(d, fam) : refuse("write-forbidden", fam.label + ": no write"));
    return d;
  }

  /* ================================================================================================================================ */
  /* the link to a device: one validated frame, 500 ms, 2 attempts, the listener always removed                                       */
  /* ================================================================================================================================ */

  function sleep(ms) { return ms > 0 ? new Promise(function (r) { setTimeout(r, ms); }) : Promise.resolve(); }

  function inputBytes(ev) {
    var data = ev && ev.data;
    if (!data) return new Uint8Array(0);
    return new Uint8Array(new Uint8Array(data.buffer, data.byteOffset || 0, data.byteLength));
  }

  /** Waits for one input report that [match] accepts; the listener is removed in finally, the timer cleared in finally. */
  async function sendAndWait(link, reportId, padded, match, timeoutMs) {
    var device = link.device;
    // WebHID cannot cancel a pending send. Do not start a retry or restore on top of it.
    if (link.sending) throw new ProbeSafetyError("send-timeout");
    var listener = null, timer = null, resolveReply;
    var reply = new Promise(function (resolve) { resolveReply = resolve; });
    if (match) {
      listener = function (ev) {
        if (ev.reportId !== reportId) return;
        var d = inputBytes(ev);
        var ok = false;
        try { ok = match(d); } catch (e) { ok = false; }
        if (ok) resolveReply(d);
      };
      device.addEventListener("inputreport", listener);
    }
    try {
      var deadline = new Promise(function (resolve, reject) {
        timer = setTimeout(function () {
          if (link.sending) reject(new ProbeSafetyError("send-timeout"));
          else resolve(null);
        }, timeoutMs);
      });
      link.sending = true;
      var exchange = (async function () {
        try { await device.sendReport(reportId, padded); }
        finally { link.sending = false; }
        return match ? reply : null;
      })();
      return await Promise.race([exchange, deadline]);
    } finally {
      if (listener) device.removeEventListener("inputreport", listener);
      if (timer) clearTimeout(timer);
    }
  }

  function createLink(device, gate, opts) {
    opts = opts || {};
    var fam = gate.family;
    var timeoutMs = typeof opts.timeoutMs === "number" ? Math.min(Math.max(opts.timeoutMs, 1), REPLY_TIMEOUT_MS) : REPLY_TIMEOUT_MS;
    var attempts = typeof opts.maxAttempts === "number" ? Math.min(Math.max(opts.maxAttempts, 1), MAX_ATTEMPTS) : MAX_ATTEMPTS;
    var settleScale = typeof opts.settleMs === "number" ? opts.settleMs : null;
    var link = { device: device, fam: fam, gate: gate, frames: [], seq: 0, ctx: { vid: device.vendorId }, sentCount: 0 };

    function pad(bytes) {
      var p = new Uint8Array(gate.outputBytes);
      p.set(bytes.length > p.length ? bytes.subarray(0, p.length) : bytes);
      return p;
    }
    function record(op, bytes, rx) {
      if (link.frames.length >= 64) return;
      link.frames.push({ op: op, tx: hexFrame(bytes, MAX_REPLY_BYTES), rx: rx ? hexFrame(rx, MAX_REPLY_BYTES) : "" });
    }

    /**
     * A read: validated in "read" mode, answered by the first input report [match] accepts, null on silence (after MAX_ATTEMPTS). [keepOther]: when no report is the answer, the frame keeps the last one that came
     * instead (the CAPE read: what a DAC says that does not know the command is the finding); the read itself is still null.
     */
    link.ask = async function (op, bytes, match, keepOther) {
      var other = null;
      var accept = !keepOther ? match : function (d) { if (match(d)) return true; other = d; return false; };
      var data = toBytes(bytes);
      var padded = pad(data);
      for (var attempt = 0; attempt < attempts; attempt++) {
        validateFrame(fam, fam.reportId, padded, "read", link.ctx);
        link.sentCount++;
        var rx = await sendAndWait(link, fam.reportId, padded, accept, timeoutMs);
        if (rx) { record(op, data, rx); return rx; }
      }
      record(op, data, other);
      return null;
    };

    /** A write-test frame: validated in "write-test" mode with the slot context, sent ONCE; an optional acknowledgement is awaited but never required. */
    link.write = async function (op, bytes, ctx, ackMatch, settleMs) {
      var data = toBytes(bytes);
      var padded = pad(data);
      validateFrame(fam, fam.reportId, padded, "write-test", Object.assign({}, link.ctx, ctx || {}));
      link.sentCount++;
      var rx = await sendAndWait(link, fam.reportId, padded, ackMatch || null, timeoutMs);
      record(op, data, rx);
      await sleep(settleScale !== null ? settleScale : settleMs || 0);
      return rx;
    };
    return link;
  }

  /* ================================================================================================================================ */
  /* family drivers: read the whole EQ (Step 1), read / write / restore band 0 (Step 2)                                               */
  /* ================================================================================================================================ */

  var TEST_BAND = deepFreeze({ i: 0, type: "PEAK", f: 1000, g: -1, q: 1 });

  function typeName(table, code) { return table[code] || "TYPE_" + code; }

  /* ---------- WalkPlay ---------- */

  var WP_TYPES = { 1: "LOW_SHELF", 2: "PEAK", 3: "HIGH_SHELF", 4: "LOW_PASS", 5: "HIGH_PASS" };

  function wpBandReply(index) { return function (d) { return d.length >= 36 && d[0] === WP.READ && d[1] === WP.CMD_PEQ && d[4] === index; }; }
  function wpBandRequest(index, isMoondrop) { return [WP.READ, WP.CMD_PEQ, isMoondrop ? WP.BAND_LEN : 0x00, 0x00, index, 0x00]; }
  function wpSlotReply(d) { return d.length >= 4 && d[0] === WP.READ && d[1] === WP.CMD_EQ_ACTIVE && d[2] === 0; }

  function wpParseBand(d) {
    var freq = u16le(d, 27), qRaw = u16le(d, 29), gainRaw = i16le(d, 31);
    var q = jsRound(qRaw / 256 * 100) / 100;
    var gain = jsRound(gainRaw / 256 * 100) / 100;
    var uninit = freq === 0xFFFF && qRaw === 0xFFFF && gainRaw === -1;
    // A reply is a band of the table only with a type code 1-5, a Q above 0 and a frequency of 1-24000 Hz (every band reply of every proven WalkPlay log passes). A unit asked for a band past its table answers all the same
    // (the Echo-A, 8 bands, answered 8 and 9 with 192 Hz, Q 0, type 0), so the read stops at the first reply that is not a band.
    var real = !uninit && d[33] >= 1 && d[33] <= 5 && qRaw > 0 && freq >= 1 && freq <= 24000;
    return { uninit: uninit, real: real, band: { i: d[4], type: typeName(WP_TYPES, d[33]), f: freq, g: gain, q: q, enabled: !(uninit || d[33] === 0 || freq === 0 || freq === 0xFFFF || q === 0) } };
  }

  function wpWriteFrame(biquad, freq, qReg, gainReg, type, slot, vid) {
    var f = new Uint8Array(37);
    var lenByte = vid === 0x35D8 ? WP.MOONDROP_BAND_LEN : WP.BAND_LEN;
    f.set([WP.WRITE, WP.CMD_PEQ, lenByte, 0x00, 0x00, 0x00, 0x00]);
    f.set(biquad, 7);
    f[27] = freq & 0xFF; f[28] = (freq >> 8) & 0xFF;
    f[29] = qReg & 0xFF; f[30] = (qReg >> 8) & 0xFF;
    f[31] = gainReg & 0xFF; f[32] = (gainReg >> 8) & 0xFF;
    f[33] = type; f[34] = 0; f[35] = slot; f[36] = 0;
    return f;
  }

  var WP_APPLY = [0x01, 0x0A, 0x04, 0x00, 0x00, 0xFF, 0xFF, 0x00];

  var walkplay = {
    async readEq(link) {
      var res = { answered: false, bands: [], complete: false };
      var isMoondrop = link.device.vendorId === 0x35D8;
      var v = await link.ask("VERSION", [WP.READ, WP.CMD_VERSION, 0x00], function (d) { return d.length >= 3 && d[0] === WP.READ && d[1] === WP.CMD_VERSION; });
      if (v) {
        res.answered = true;
        var fw = ascii(v, 3, isMoondrop ? 16 : 6);
        if (fw) res.firmware = fw;
      }
      var raws = [], preRaw = null, slotConsistent = true;
      if (isMoondrop) {
        var idx = await link.ask("SLOT", [WP.READ, WP.CMD_EQ_ACTIVE, 0x00], wpSlotReply);
        if (idx) { res.answered = true; res.slot = idx[3]; }
        if (!res.answered) return res;
        for (var m = 0; m < 10; m++) {
          var md = await link.ask("BAND" + m, wpBandRequest(m, true), wpBandReply(m));
          if (!md) break;
          var mp = wpParseBand(md);
          if (!mp.real) break;
          if (md[35] !== res.slot) slotConsistent = false;
          res.bands.push(mp.band);
          raws.push({ i: m, raw: Array.from(md.subarray(0, 37)) });
        }
        var preGain = await link.ask("PRE_GAIN", [WP.READ, WP.CMD_PRE_GAIN, 0x00], function (d) { return d.length >= 5 && d[0] === WP.READ && d[1] === WP.CMD_PRE_GAIN; });
        if (!preGain) preGain = await link.ask("PREAMP", [WP.READ, WP.CMD_GLOBAL_GAIN, 0x00], function (d) { return d.length >= 5 && d[0] === WP.READ && d[1] === WP.CMD_GLOBAL_GAIN; });
        if (preGain) { preRaw = jsRound(i16le(preGain, 3) / 256 * 100) / 100; res.preampDb = preRaw; }
        if (idx) {
          var closingIdx = await link.ask("SLOT", [WP.READ, WP.CMD_EQ_ACTIVE, 0x00], wpSlotReply);
          slotConsistent = slotConsistent && !!closingIdx && closingIdx[3] === res.slot;
        }
      } else {
        if (!v) return res;
        var first = await link.ask("SLOT", [WP.READ, WP.CMD_PEQ, 0x00], wpBandReply(0));
        if (first) {
          var p0 = wpParseBand(first);
          res.slot = first[35];
          if (p0.real) {
            res.bands.push(p0.band);
            raws.push({ i: 0, raw: Array.from(first.subarray(0, 37)) });
            for (var i = 1; i < 10; i++) {
              var d = await link.ask("BAND" + i, wpBandRequest(i, false), wpBandReply(i));
              if (!d) break;
              var p = wpParseBand(d);
              if (!p.real) break;
              res.bands.push(p.band);
              raws.push({ i: i, raw: Array.from(d.subarray(0, 37)) });
            }
          }
        }
        var pre = await link.ask("PREAMP", [WP.READ, WP.CMD_GLOBAL_GAIN, 0x00], function (d) { return d.length >= 5 && d[0] === WP.READ && d[1] === WP.CMD_GLOBAL_GAIN; });
        if (pre) { preRaw = pre[4] > 127 ? pre[4] - 256 : pre[4]; res.preampDb = preRaw; }
      }
      res.bandCount = res.bands.length;
      res.complete = Number.isInteger(res.slot) && res.bands.length >= 1 && preRaw !== null && slotConsistent;
      res.backup = { family: FAMILIES.walkplay.label, vid: link.device.vendorId, slot: res.slot, firmware: res.firmware || null, preampDb: preRaw, bands: raws };
      return res;
    },
    async readBand0(link) {
      var d = await link.ask("BAND0", wpBandRequest(0, link.device.vendorId === 0x35D8), wpBandReply(0));
      return d ? { raw: Array.from(d.subarray(0, 37)) } : null;
    },
    async currentSlot(link) {
      if (link.device.vendorId === 0x35D8) {
        var idx = await link.ask("SLOT", [WP.READ, WP.CMD_EQ_ACTIVE, 0x00], wpSlotReply);
        return idx ? idx[3] : null;
      }
      var b0 = await walkplay.readBand0(link);
      return b0 ? b0.raw[35] : null;
    },
    testPlan(backup) {
      var biquad = computeIir(TEST_BAND.f, TEST_BAND.g, TEST_BAND.q, WP.TYPE_PK, WP.DESIGN_FS);
      var gainReg = jsRound(TEST_BAND.g * 256) & 0xFFFF;
      var qReg = jsRound(TEST_BAND.q * 256) & 0xFFFF;
      var raw = wpWriteFrame(biquad, TEST_BAND.f, qReg, gainReg, WP.TYPE_PK, backup.slot, backup.vid);
      return { writes: [{ op: "WRITE_BAND0", bytes: raw, settleMs: 20 }, { op: "APPLY", bytes: WP_APPLY, settleMs: 250 }], expected: Array.from(raw) };
    },
    restorePlan(backup) {
      var b0 = backup.bands[0].raw;
      var raw = new Uint8Array(37);
      var lenByte = backup.vid === 0x35D8 ? WP.MOONDROP_BAND_LEN : WP.BAND_LEN;
      raw.set([WP.WRITE, WP.CMD_PEQ, lenByte, 0x00, 0x00, 0x00, 0x00]);
      for (var i = 7; i <= 33; i++) raw[i] = b0[i];
      raw[35] = backup.slot;
      return { writes: [{ op: "RESTORE_BAND0", bytes: raw, settleMs: 20 }, { op: "APPLY", bytes: WP_APPLY, settleMs: 250 }], expected: Array.from(raw) };
    },
    /** [read] is a band-0 reply; [expected] the 37-byte write frame (biquad, freq, q, gain, type and the slot byte must read back as written). */
    matches(read, expected) {
      if (!read) return false;
      return bytesEqual(read.raw, expected, 7, 34) && read.raw[35] === expected[35];
    }
  };

  /* ---------- KT Micro ---------- */

  var KT_TYPES = { 0: "PEAK", 3: "LOW_SHELF", 4: "HIGH_SHELF" };

  function ktRead(reg) { return [reg, 0, 0, 0, 0x52, 0, reg === 0x24 ? 3 : 0, 0, 0, 0]; }
  function ktWrite(reg, v) { return [reg, 0, 0, 0, 0x57, 0, v[0], v[1], v[2], v[3]]; }
  function ktReply(reg, cmd) { return function (d) { return d.length >= 10 && d[0] === reg && d[4] === (cmd || 0x52); }; }

  // Same test as UnknownRead.ktRegistersAreText: the switch and band registers hold a name/date.
  function ktRegistersAreText(regs) {
    var chars = 0;
    for (var r = 0x24; r <= 0x2F; r++) {
      if (!regs[r]) continue;
      for (var i = 0; i < regs[r].length; i++) {
        var b = regs[r][i];
        if (!b) continue;
        if (b < 0x20 || b > 0x7E) return false;
        chars++;
      }
    }
    return chars >= 4;
  }

  var kt = {
    async readEq(link) {
      var res = { answered: false, bands: [], complete: false };
      var regs = {};
      var sw = await link.ask("REG_24", ktRead(0x24), ktReply(0x24));
      if (!sw) return res;
      res.answered = true;
      regs[0x24] = Array.from(sw.subarray(6, 10));
      var all = true;
      for (var r = 0x26; r <= 0x2F; r++) {
        var d = all ? await link.ask("REG_" + hex2(r), ktRead(r), ktReply(r)) : null;
        if (!d) { all = false; continue; }
        regs[r] = Array.from(d.subarray(6, 10));
      }
      var fw = await link.ask("REG_04", ktRead(0x04), ktReply(0x04));
      if (fw) { var s = ascii(fw, 6, 10); if (s.length >= 2) res.firmware = s; regs[0x04] = Array.from(fw.subarray(6, 10)); }
      var dg = await link.ask("REG_66", ktRead(0x66), ktReply(0x66));
      if (dg) regs[0x66] = Array.from(dg.subarray(6, 10));
      // the channel flags: with them the digital DAC gain is known; a unit that does not answer and holds a nonzero 0x66 cannot be written to by Contour (sends are refused), which the report says
      var fl = await link.ask("REG_01", ktRead(0x01), ktReply(0x01));
      if (fl) regs[0x01] = Array.from(fl.subarray(6, 10));
      else if (dg && (regs[0x66][0] !== 0 || regs[0x66][1] !== 0)) { res.notes = (res.notes || []).concat(["channel flags (0x01) not answered and 0x66 is not zero: the digital DAC gain is not known"]); }
      res.otherLayout = KT_OTHER_LAYOUT_PIDS.indexOf(link.device.productId) >= 0 || ktRegistersAreText(regs);
      for (var i = 0; !res.otherLayout && i < 5; i++) {
        var gf = regs[0x26 + 2 * i], qt = regs[0x27 + 2 * i];
        if (!gf || !qt) break;
        var freq = u16le(gf, 2), q = u16le(qt, 0) / 1000;
        res.bands.push({ i: i, type: typeName(KT_TYPES, qt[2]), f: freq, g: i16le(gf, 0) / 10, q: q, enabled: freq > 0 && q > 0 });
      }
      if (!res.otherLayout) res.bandCount = res.bands.length;
      res.complete = all && res.bands.length === 5;
      res.backup = { family: FAMILIES.ktmicro.label, vid: link.device.vendorId, firmware: res.firmware || null,
        registers: Object.keys(regs).map(function (k) { return { reg: Number(k), value: regs[k] }; }).sort(function (a, b) { return a.reg - b.reg; }) };
      return res;
    },
    async readBand0(link) {
      var a = await link.ask("REG_26", ktRead(0x26), ktReply(0x26));
      var b = await link.ask("REG_27", ktRead(0x27), ktReply(0x27));
      return a && b ? { r26: Array.from(a.subarray(6, 10)), r27: Array.from(b.subarray(6, 10)) } : null;
    },
    testPlan() {
      // register units: gain in tenths of a dB (-10), the stored frequency 1000 and Q x 1000 (1000), native type 0 = PEAK; the unit's own design rate is not assumed
      var r26 = [0xF6, 0xFF, 0xE8, 0x03], r27 = [0xE8, 0x03, 0x00, 0x00];
      return { writes: [{ op: "WRITE_26", bytes: ktWrite(0x26, r26), ack: 0x26, settleMs: 20 }, { op: "WRITE_27", bytes: ktWrite(0x27, r27), ack: 0x27, settleMs: 20 }], expected: { r26: r26, r27: r27 } };
    },
    restorePlan(backup) {
      var by = {};
      backup.registers.forEach(function (x) { by[x.reg] = x.value; });
      return { writes: [{ op: "RESTORE_26", bytes: ktWrite(0x26, by[0x26]), ack: 0x26, settleMs: 20 }, { op: "RESTORE_27", bytes: ktWrite(0x27, by[0x27]), ack: 0x27, settleMs: 20 }], expected: { r26: by[0x26], r27: by[0x27] } };
    },
    matches(read, expected) {
      return !!read && bytesEqual(read.r26, expected.r26, 0, 4) && bytesEqual(read.r27, expected.r27, 0, 4);
    }
  };

  /* ---------- FiiO ---------- */

  var FIIO_TYPES = { 0: "PEAK", 1: "LOW_SHELF", 2: "HIGH_SHELF", 3: "BAND_PASS", 4: "LOW_PASS", 5: "HIGH_PASS", 6: "ALL_PASS" };

  function fiioBuild(link, set, cmd, data) {
    var n = 6 + data.length;
    var d = new Uint8Array(n + 2);
    d[0] = set ? 0xAA : 0xBB; d[1] = set ? 0x0A : 0x0B; d[2] = 0; d[3] = link.seq++ & 0xFF; d[4] = cmd; d[5] = data.length;
    d.set(data, 6);
    d[n] = crc8Maxim(d, 0, n);
    d[n + 1] = 0xEE;
    return d;
  }
  function fiioReply(cmd, dataLen, extra) {
    return function (d) {
      if (d.length < dataLen + 8) return false;
      if (d[0] !== 0xBB || d[1] !== 0x0B || d[4] !== cmd || d[5] !== dataLen) return false;
      if (d[dataLen + 7] !== 0xEE) return false;
      return extra ? extra(d) : true;
    };
  }
  function fiioParseBand(d) { return { i: d[6], g: i16be(d, 7) / 10, f: u16be(d, 9), qHundredths: u16be(d, 11), type: d[13], gainTenths: i16be(d, 7) }; }

  var fiio = {
    async readEq(link) {
      var res = { answered: false, bands: [], complete: false };
      var s = await link.ask("SLOT", fiioBuild(link, false, 0x16, []), fiioReply(0x16, 1));
      if (!s) return res;
      res.answered = true;
      res.slot = s[6];
      var isBypass = res.slot === 10 || res.slot === 11 || res.slot === 240;
      var c = await link.ask("COUNT", fiioBuild(link, false, 0x18, []), fiioReply(0x18, 1));
      var count = c ? c[6] : -1;
      var preMatch = isBypass
        ? function (d) { return fiioReply(0x17, 2)(d) || (fiioReply(0x18, 1)(d) && d[6] === 0); }
        : fiioReply(0x17, 2);
      var pre = await link.ask("PREAMP", fiioBuild(link, false, 0x17, []), preMatch);
      var preTenths = null, bypassNoEq = false;
      if (pre) {
        if (pre[4] === 0x18) { preTenths = 0; res.preampDb = 0; bypassNoEq = true; }
        else { preTenths = i16be(pre, 6); res.preampDb = preTenths / 10; }
      }
      var raws = [], ok = bypassNoEq ? count >= 0 && count <= 20 : count >= 1 && count <= 20;
      for (var i = 0; ok && !bypassNoEq && i < count; i++) {
        var b = await link.ask("BAND" + i, fiioBuild(link, false, 0x15, [i]), fiioReply(0x15, 8, function (d) { return d[6] === i; }));
        if (!b) { ok = false; break; }
        var p = fiioParseBand(b);
        res.bands.push({ i: i, type: typeName(FIIO_TYPES, p.type), f: p.f, g: p.g, q: p.qHundredths / 100, enabled: p.f > 0 });
        raws.push({ i: i, gainTenths: p.gainTenths, freq: p.f, qHundredths: p.qHundredths, type: p.type });
      }
      var closing = await link.ask("SLOT", fiioBuild(link, false, 0x16, []), fiioReply(0x16, 1));
      // COUNT remains in the raw frames and backup even if a band timed out.
      res.bandCount = count < 0 ? undefined : ok ? count : res.bands.length;
      res.complete = ok && preTenths !== null && !!closing && closing[6] === res.slot;
      res.backup = { family: FAMILIES.fiio.label, vid: link.device.vendorId, slot: res.slot, count: count, preampTenths: preTenths, bands: raws };
      return res;
    },
    async readBand0(link) {
      var b = await link.ask("BAND0", fiioBuild(link, false, 0x15, [0]), fiioReply(0x15, 8, function (d) { return d[6] === 0; }));
      if (!b) return null;
      var p = fiioParseBand(b);
      return { gainTenths: p.gainTenths, freq: p.f, qHundredths: p.qHundredths, type: p.type };
    },
    async currentSlot(link) {
      var s = await link.ask("SLOT", fiioBuild(link, false, 0x16, []), fiioReply(0x16, 1));
      return s ? s[6] : null;
    },
    bandFrame(link, r) {
      return fiioBuild(link || { seq: 0 }, true, 0x15, [0, (r.gainTenths >> 8) & 0xFF, r.gainTenths & 0xFF, (r.freq >> 8) & 0xFF, r.freq & 0xFF, (r.qHundredths >> 8) & 0xFF, r.qHundredths & 0xFF, r.type]);
    },
    testPlan(backup, link) {
      var r = { gainTenths: -10, freq: 1000, qHundredths: 100, type: 0 };
      return { writes: [{ op: "WRITE_BAND0", bytes: fiio.bandFrame(link, r), ack: true, settleMs: 100 }], expected: r };
    },
    restorePlan(backup, link, qAdjust) {
      var b0 = backup.bands[0];
      var r = { gainTenths: b0.gainTenths, freq: b0.freq, qHundredths: b0.qHundredths, type: b0.type };
      // qAdjust: the Tiny raises the stored Q by 0.01 on every write, so a restore that read back 0.01 high is written once more with that taken off; the compare stays on the backup
      var w = Object.assign({}, r, { qHundredths: Math.max(1, r.qHundredths + (qAdjust || 0)) });
      return { writes: [{ op: "RESTORE_BAND0", bytes: fiio.bandFrame(link, w), ack: true, settleMs: 100 }], expected: r };
    },
    /** The DAC stores a Q a hair off (KA15: 0.10 as 0.09); [slack] allows that drift, on the test band and on a restore (the Tiny A reads a 3.67 that is written back as 3.68). */
    matches(read, expected, slack) {
      if (!read) return false;
      var qOk = slack ? Math.abs(read.qHundredths - expected.qHundredths) <= 1 + Math.floor(expected.qHundredths / 250) : read.qHundredths === expected.qHundredths;
      return qOk && read.gainTenths === expected.gainTenths && read.freq === expected.freq && read.type === expected.type;
    }
  };

  /* ---------- Moondrop gen 1: read only ---------- */

  var GEN1_TYPES = { 0: "PEAK", 1: "LOW_SHELF", 2: "HIGH_SHELF" };

  function gen1Frame(cmd, arg) {
    var f = new Uint8Array(13);
    f.set([0x00, 0x0D, 0x00, cmd, 0x01, 0x00, 0x23, 0x2D, 0xB3, arg & 0xFF, 0, 0, 0]);
    return f;
  }
  function gen1Reply(cmd, arg) {
    return function (d) { return d.length === 61 && d[3] === cmd && (d[4] & 0x80) !== 0 && (arg === undefined || u32le(d, 13) === arg); };
  }

  var gen1 = {
    async readEq(link) {
      var res = { answered: false, bands: [], complete: false };
      var p = await link.ask("PRESET", gen1Frame(0x5A, 0x5A), gen1Reply(0x5A));
      if (!p) {
        res.notes = ["moondrop-gen1-control-pipe"];
        return res;
      }
      res.answered = true;
      res.complete = await gen1Eq(link, res, p, function (n) { return link.ask("BAND" + n, gen1Frame(0xDD, n), gen1Reply(0xDD, n)); });
      return res;
    }
  };

  /** The preset of its reply [p] (null = not read) and the bands 1-9 as [band] brings them, up to the first it does not; true when all nine were read. */
  async function gen1Eq(link, res, p, band) {
    var preset = p ? u32le(p, 13) : -1;
    if (preset >= 0 && preset <= 255) res.slot = preset;
    var raws = [];
    for (var n = 1; n <= 9; n++) {
      var d = await band(n);
      if (!d) break;
      var gain = d[29] | (d[30] << 8) | (d[31] << 16);
      if (gain & 0x800000) gain -= 0x1000000;
      var f = u32le(d, 17), qRaw = u32le(d, 21), type = u32le(d, 25);
      res.bands.push({ i: n - 1, type: typeName(GEN1_TYPES, type), f: f, g: gain, q: round(qRaw / 256, 3), enabled: f > 0 });
      raws.push({ i: n - 1, freq: f, qRaw: qRaw, type: type, gainDb: gain });
    }
    res.bandCount = res.bands.length;
    res.backup = { family: link.fam.label, vid: link.device.vendorId, slot: res.slot === undefined ? null : res.slot, bands: raws };
    return raws.length === 9;
  }

  /* ---------- Synaptics CAPE: read only ---------- */

  /** The error code of a CAPE reply, or 0: its bytes 1-2 are the length in dwords as a signed number, and below zero they are the error (fwupd FuSynapticsCapeError, -1056 = the command is not supported). */
  function capeError(d) { return Math.min(0, i16le(d, 1)); }
  /**
   * True when the band fields of a band reply are all zero: frequency (u32 at 17), Q (u32 at 21), type (u32 at 25) and gain (the three bytes at 29-31). A firmware that has the command handler but no band table answers every band so
   * (the Audiocular D07, issue 45: bytes 14-37 with the report ID, offsets 13-36 without it, all zero).
   */
  function capeBandEmpty(d) { return u32le(d, 17) === 0 && u32le(d, 21) === 0 && u32le(d, 25) === 0 && d[29] === 0 && d[30] === 0 && d[31] === 0; }
  /** The answer to [cmd]: a whole report that repeats the command with the reply bit, and either an error or - for a band - the number asked for, or an empty band (the number asked for or 0, every band field zero: no band table). */
  function capeReply(cmd, arg) {
    return function (d) { return gen1Reply(cmd)(d) && (capeError(d) < 0 || gen1Reply(cmd, arg)(d) || (cmd === 0xDD && u32le(d, 13) === 0 && capeBandEmpty(d))); };
  }

  var cape = {
    /**
     * The version (it proves the channel), the active preset and the bands; the preset and band 1 are asked whatever came before them, and an error is an answer: its frame carries the reply, a note its code. So is an empty band (every
     * band field zero): the frame keeps the bytes, a note says "BANDn answered with an empty band", the band is not added and the bands end there. The band reply of the Audiocular D07 is built from the description of the reporter of
     * issue 45 (all fields zero), not from copied bytes: that issue quotes only the PRESET frame word for word.
     */
    async readEq(link) {
      var res = { answered: false, bands: [], complete: false, notes: [] };
      async function ask(op, cmd, frameArg, arg) {
        var d = await link.ask(op, gen1Frame(cmd, frameArg), capeReply(cmd, arg), true);
        if (!d) return null;
        res.answered = true;
        if (capeError(d) === 0) return d;
        res.notes.push(op + " answered with error " + capeError(d));
        return null;
      }
      var v = await ask("VERSION", CAPE_VERSION, 0);
      if (v) res.firmware = [v[9], v[13], v[17], v[21]].join("."); // the lowest byte of each of the four dwords (fwupd fu_synaptics_cape_device_setup_version)
      var p = await ask("PRESET", 0x5A, 0x5A);
      var all = await gen1Eq(link, res, p, async function (n) {
        var d = await ask("BAND" + n, 0xDD, n, n);
        if (d && capeBandEmpty(d)) { res.notes.push("BAND" + n + " answered with an empty band"); return null; }
        return d;
      });
      res.complete = p !== null && all;
      if (!res.answered) { delete res.bandCount; delete res.backup; }
      return res;
    }
  };

  var DRIVERS = { walkplay: walkplay, ktmicro: kt, fiio: fiio, "moondrop-gen1": gen1, "synaptics-cape": cape };

  /** Step 2 may start only when Step 1 recognised the family, read the whole EQ, the active slot is editable, AND the band-0 restore frames pass validateFrame. */
  /**
   * KT chips whose bands are not at 0x26: the write test would write registers that are not a band. Sources, which agree: devicePEQ deviceGroups "Kiwi Ears KT_1132L" 0x1132 and 0x3006, "Kiwi Ears KT_3016L" 0x3016
   * (bands from 0x35, EQ switch 0x34), and the maker's own table of register maps by product id (equalizer.kiwiears.com): switch 0x34 and bands from 0x35 for 31B2:1132, 3006, 3001, 3030 (KT_1132L) and 3016 (KT_3016L);
   * base 0x26 with the switch at 0x24 for 31B2:0111, 0113, 0117, 011B and 3302:2017, 12C3, 20E3.
   */
  var KT_OTHER_LAYOUT_PIDS = [0x1132, 0x3006, 0x3016, 0x3001, 0x3030];

  /** The five bands a KT read returned must look like bands at 0x26 before a write is offered: type PEAK, LOW_SHELF or HIGH_SHELF (codes 0, 3, 4), frequency 10-24000 Hz, Q above 0 and up to 20, gain within +-30 dB. */
  function ktBandsPlausible(read) {
    var bands = read && read.bands;
    if (!Array.isArray(bands) || bands.length !== 5) return false;
    return bands.every(function (b) {
      return (b.type === "PEAK" || b.type === "LOW_SHELF" || b.type === "HIGH_SHELF") && b.f >= 10 && b.f <= 24000 && b.q > 0 && b.q <= 20 && Math.abs(b.g) <= 30;
    });
  }

  function verifyDecision(fam, vid, read, outputBytes) {
    if (!read || !read.answered) return { ok: false, reason: "no-answer" };
    if (fam.key === "ktmicro" && read.otherLayout) return { ok: false, reason: "kt-other-register-layout" };
    if (!fam.canWriteTest) return { ok: false, reason: "not-restorable" };
    if (!read.complete || !read.backup) return { ok: false, reason: "incomplete-backup" };
    if (fam.key === "ktmicro" && !ktBandsPlausible(read)) return { ok: false, reason: "kt-bands-not-plausible" };
    if (fam.key === "walkplay" && vid === 0x35D8 && !(Number.isInteger(read.slot) && read.slot >= 7)) return { ok: false, reason: "factory-slot" };
    if (fam.key === "fiio") {
      if (read.slot === 10 || read.slot === 11 || read.slot === 240) return { ok: false, reason: "bypass-slot" };
      if (!fiioSlotWritable(read.slot)) return { ok: false, reason: "factory-slot" };
      if (read.backup.bands[0].qHundredths === 0) return { ok: false, reason: "unrestorable-backup" };
    }
    var driver = DRIVERS[fam.key];
    if (!driver || !driver.restorePlan) return { ok: false, reason: "not-restorable" };
    try {
      var outLen = outputBytes || fam.outputBytes[0];
      var plan = driver.restorePlan(read.backup, { seq: 0 });
      if (!plan || !Array.isArray(plan.writes) || !plan.writes.length) return { ok: false, reason: "unrestorable-backup" };
      var original = fam.key === "ktmicro" ? plan.expected : read.backup.bands[0];
      var test = driver.testPlan(read.backup, { seq: 0 });
      if (driver.matches(original, test.expected, fam.key === "fiio")) return { ok: false, reason: "test-band-unchanged" };
      for (var i = 0; i < plan.writes.length; i++) {
        var raw = toBytes(plan.writes[i].bytes);
        if (raw.length > outLen) return { ok: false, reason: "unrestorable-backup" };
        var padded = new Uint8Array(outLen);
        padded.set(raw);
        validateFrame(fam, fam.reportId, padded, "write-test", { vid: vid, slot: read.slot });
      }
    } catch (e) {
      return { ok: false, reason: "unrestorable-backup" };
    }
    return { ok: true, reason: null };
  }

  /* ================================================================================================================================ */
  /* Step 1: probeDevice (read only)                                                                                                  */
  /* ================================================================================================================================ */

  function hidSummary(device) {
    var out = [];
    flattenCollections(device.collections, null, []).forEach(function (entry) {
      if (out.length >= 8) return;
      var reports = [];
      [["in", entry.node.inputReports], ["out", entry.node.outputReports], ["feat", entry.node.featureReports]].forEach(function (kind) {
        (kind[1] || []).forEach(function (rep) {
          if (reports.length >= 16) return;
          var item = { kind: kind[0], id: rep.reportId | 0, bytes: reportBytes(rep) };
          var pages = explicitPages(rep).slice(0, 4);
          if (pages.length) item.pages = pages.map(hex4);
          reports.push(item);
        });
      });
      out.push({ page: hex4(pageOf(entry) | 0), usage: hex4(usageOf(entry) | 0), reports: reports });
    });
    return out;
  }

  function largestReport(device) {
    var max = 0;
    flattenCollections(device.collections, null, []).forEach(function (entry) {
      (entry.node.inputReports || []).concat(entry.node.outputReports || []).forEach(function (rep) { max = Math.max(max, reportBytes(rep)); });
    });
    return max;
  }

  function describeUsb(device) {
    var n = largestReport(device);
    var usb = { vid: hex4(device.vendorId | 0), pid: hex4(device.productId | 0), name: String(device.productName || "").slice(0, 64), eqControl: n > 0 ? "HID \u00B7 " + n + "-byte reports" : "HID" };
    var hid = hidSummary(device);
    if (hid.length) usb.hid = hid;
    return usb;
  }

  function slotLabelFor(familyKey, vid, slot) {
    if (!Number.isInteger(slot)) return null;
    if (familyKey === "fiio") {
      if (slot === 7) return "USER1";
      if (slot >= 160 && slot <= 169) return "USER" + (slot - 159);
      return null;
    }
    if (familyKey === "walkplay") {
      if (vid === 0x35D8) return (slot === 7 || slot === 9) ? "PEQ" : null;
      return slot === 0 ? "Custom" : null;
    }
    if (familyKey === "moondrop-gen1") return slot === 0 ? "Custom" : null;
    return null;
  }

  function compactProbe(fam, read, frames, vid) {
    var probe = { family: fam ? fam.label : "none" };
    if (read) {
      if (read.firmware) probe.firmware = String(read.firmware).slice(0, 32);
      if (typeof read.slot === "number") {
        probe.slot = { index: read.slot, label: read.slotLabel !== undefined ? read.slotLabel : slotLabelFor(fam && fam.key, vid, read.slot) };
      }
      if (typeof read.preampDb === "number" && read.preampDb >= -128 && read.preampDb <= 32) probe.preampDb = read.preampDb;
      if (typeof read.bandCount === "number") probe.bandCount = read.bandCount;
      if (read.bands && read.bands.length) probe.bands = read.bands;
      if (Array.isArray(read.notes) && read.notes.length) probe.notes = read.notes.slice(0, 8);
    }
    probe.frames = frames;
    return probe;
  }

  async function openIfNeeded(device) {
    if (device.opened) return false;
    await device.open();
    return true;
  }

  /**
   * Step 1, 100 % read only. Accepts a single HIDDevice or an array of sibling HIDDevice objects (via selectHidDevice).
   * Never sends a frame to a blocked, already supported, plain-adapter or unknown-shape device. For one that passes a family gate it
   * sends only the listed reads of that family (validateFrame, mode "read" before each sendReport), 500 ms and 2 attempts each.
   * Result: { outcome, family, reason, known, usb, probe, canVerifyWrite, verifyBlockedReason, backupSnapshot, gate, device, vid, pid }
   *   outcome: "blocked" | "alreadySupported" | "plainAdapter" | "unknownChip" | "noAnswer" | "ok" | "error".
   * The device is opened here when it is not (and closed again unless opts.keepOpen). opts: { meta: { hasDfu, ifaces }, timeoutMs, maxAttempts, keepOpen }.
   */
  async function probeDevice(input, opts) {
    opts = opts || {};
    var meta = opts.meta || null;
    var device = Array.isArray(input) ? selectHidDevice(input, opts) : input;
    if (!device) {
      return { outcome: "error", family: null, reason: "no-device", known: null, usb: { vid: "0000", pid: "0000", name: "", eqControl: "HID" },
               probe: { family: "none", frames: [] }, canVerifyWrite: false, verifyBlockedReason: "no-device", backupSnapshot: null, gate: null, device: null, vid: 0, pid: 0 };
    }
    var out = { outcome: null, family: null, reason: null, known: null, usb: describeUsb(device), probe: { family: "none", frames: [] },
                canVerifyWrite: false, verifyBlockedReason: null, backupSnapshot: null, gate: null, device: device, vid: device.vendorId, pid: device.productId };
    var blocked = isDeviceBlocked(device, meta);
    if (blocked) { out.outcome = "blocked"; out.reason = blocked; out.verifyBlockedReason = "blocked-device"; return out; }
    var known = findKnownDevice(device.vendorId, device.productId, device.productName);
    if (known) { out.outcome = "alreadySupported"; out.known = known; out.verifyBlockedReason = "already-supported"; return out; }
    var gate = matchFamilyGate(device, meta, opts.capeRead);
    if (!gate) {
      out.outcome = isPlainAdapter(device) ? "plainAdapter" : "unknownChip";
      out.verifyBlockedReason = "no-family";
      return out;
    }
    out.gate = gate;
    out.family = gate.label;
    out.probe = compactProbe(gate.family, null, [], device.vendorId);
    var openedHere = false, link = null;
    try {
      openedHere = await openIfNeeded(device);
      link = createLink(device, gate, opts);
      var read = await DRIVERS[gate.key].readEq(link);
      out.probe = compactProbe(gate.family, read, link.frames, device.vendorId);
      if (!read.answered) {
        out.outcome = "noAnswer";
        out.verifyBlockedReason = "no-answer";
        return out;
      }
      out.outcome = "ok";
      var snapshot = clone(read.backup);
      snapshot.complete = read.complete === true;
      out.backupSnapshot = deepFreeze(snapshot);
      var decision = verifyDecision(gate.family, device.vendorId, read, gate.outputBytes);
      out.canVerifyWrite = decision.ok;
      out.verifyBlockedReason = decision.reason;
      return out;
    } catch (e) {
      out.outcome = "error";
      out.reason = (e && e.message) ? String(e.message).slice(0, 120) : "error";
      out.canVerifyWrite = false;
      out.verifyBlockedReason = "error";
      if (link) out.probe = compactProbe(gate.family, null, link.frames, device.vendorId);
      return out;
    } finally {
      if (openedHere && !opts.keepOpen) { try { await device.close(); } catch (e2) { /* the result is what counts */ } }
    }
  }

  /* ================================================================================================================================ */
  /* Step 2: the safe write test (optional; only when Step 1 said canVerifyWrite)                                                     */
  /* ================================================================================================================================ */

  /**
   * One band, one change, always put back: 1) backup (a fresh read, immutable), 2) write PEAK -1.0 dB @ 1000 Hz, Q 1.0 on band 0,
   * 3) read it back, 4) optional replug, 5) restore the exact backup of band 0. restore() is also what runSafeWriteTest calls in finally; restoreOriginalEq()
   * is the public emergency button. Throws ProbeSafetyError when Step 1 did not unlock the test.
   * opts: { consent (must be true before writeTestBand), timeoutMs, maxAttempts, settleMs }.
   */
  function createVerifySession(deviceOrList, probeResult, opts) {
    opts = opts || {};
    if (!probeResult || probeResult.canVerifyWrite !== true || !probeResult.gate || !probeResult.backupSnapshot || probeResult.backupSnapshot.complete !== true) {
      throw new ProbeSafetyError("verify-blocked", "the write test needs a Step 1 that unlocked it (" + (probeResult && probeResult.verifyBlockedReason || "no probe result") + ")");
    }
    var fam = resolveFamily(probeResult.gate.key);
    if (!fam) throw new ProbeSafetyError("verify-blocked", "unknown family");
    var driver = DRIVERS[fam.key];
    if (!fam.canWriteTest || !driver.testPlan) throw new ProbeSafetyError("verify-blocked", fam.label + ": no write test");
    var initialDevice = Array.isArray(deviceOrList)
      ? selectHidDevice(deviceOrList, { vid: probeResult.vid, pid: probeResult.pid, family: fam.key, meta: opts.meta })
      : (deviceOrList || probeResult.device);
    // A caller can supply a different device from Step 1. WalkPlay and KT Micro even share a VID and report ID.
    var gate = matchFamilyGate(initialDevice, opts.meta);
    if (!gate || gate.key !== fam.key) throw new ProbeSafetyError("verify-blocked", "no HIDDevice for the write test");

    var s = { device: initialDevice, link: null, openedHere: false, consent: opts.consent === true, backup: null, liveSlot: undefined,
              wroteStarted: false, restoreDone: false, plan: null, error: null, phase: "idle",
              r: { status: "skipped", testBand: clone(TEST_BAND), readbackMatch: null, replugTested: false, persistedAfterReplug: null, restoredMatch: null } };

    async function ensure() {
      if (!s.device.opened) { await s.device.open(); s.openedHere = true; }
      if (!s.link) s.link = createLink(s.device, gate, opts);
      return s.link;
    }
    function ctx() { return { vid: s.device.vendorId, slot: s.liveSlot !== undefined ? s.liveSlot : (s.backup ? s.backup.slot : undefined) }; }

    /** Re-queries the live active slot on families with bank switching so neither replug nor restore can touch a factory/bypass slot. */
    async function verifyLiveSlot(link) {
      if (fam.key === "fiio") {
        var fSlot = await fiio.currentSlot(link);
        s.liveSlot = fSlot;
        if (fSlot !== s.backup.slot || !fiioSlotWritable(fSlot)) {
          throw new ProbeSafetyError("slot-drift", "FiiO active slot is " + fSlot + ", expected writable backup slot " + s.backup.slot);
        }
        return fSlot;
      }
      if (fam.key === "walkplay" && s.device.vendorId === 0x35D8) {
        var mSlot = await walkplay.currentSlot(link);
        s.liveSlot = mSlot;
        if (mSlot !== s.backup.slot || !(Number.isInteger(mSlot) && mSlot >= 7)) {
          throw new ProbeSafetyError("slot-drift", "Moondrop active EQ index is " + mSlot + ", expected writable backup index " + s.backup.slot);
        }
        return mSlot;
      }
      return s.backup ? s.backup.slot : undefined;
    }

    async function sendPlan(plan) {
      var link = await ensure();
      for (var i = 0; i < plan.writes.length; i++) {
        var w = plan.writes[i];
        var ack = null;
        if (w.ack === true) ack = function (d) { return d.length >= 16 && d[4] === 0x15 && d[5] === 8 && d[15] === 0xEE; };
        else if (typeof w.ack === "number") ack = ktReply(w.ack, 0x57);
        await link.write(w.op, w.bytes, ctx(), ack, w.settleMs);
      }
    }
    async function readBand0() { var link = await ensure(); return driver.readBand0(link); }

    var session = {
      family: fam.label,
      get phase() { return s.phase; },
      get backupSnapshot() { return s.backup; },
      get backupProbe() { return s.backupProbe; },
      get testBand() { return clone(TEST_BAND); },
      grantConsent: function () { s.consent = true; },

      /** 1) Backup: a fresh full read right before the write; refused unless it is complete, editable and restorable. */
      async backup() {
        var link = await ensure();
        var read = await driver.readEq(link);
        if (read.slot !== undefined && read.slot !== probeResult.backupSnapshot.slot) throw new ProbeSafetyError("slot-drift");
        var decision = verifyDecision(fam, s.device.vendorId, read, gate.outputBytes);
        if (!decision.ok) throw new ProbeSafetyError(decision.reason, "no write: " + decision.reason);
        if (read.bandCount !== probeResult.probe.bandCount) throw new ProbeSafetyError("incomplete-backup");
        var snapshot = clone(read.backup);
        snapshot.complete = true;
        s.backup = deepFreeze(snapshot);
        s.backupProbe = deepFreeze(compactProbe(fam, read, link.frames.slice(), s.device.vendorId));
        s.liveSlot = s.backup.slot;
        s.phase = "backedUp";
        return s.backup;
      },

      /** 2) Write the test band on band 0. Needs consent and the backup of this session. */
      async writeTestBand() {
        if (!s.consent) throw new ProbeSafetyError("no-consent", "the write test needs the person's confirmation");
        if (!s.backup || s.phase !== "backedUp") throw new ProbeSafetyError("no-backup", "no write without the complete backup of this session");
        var link = await ensure();
        await verifyLiveSlot(link);
        s.plan = driver.testPlan(s.backup, link);
        s.wroteStarted = true;
        s.restoreDone = false;
        s.phase = "writing";
        await sendPlan(s.plan);
        s.phase = "written";
      },

      /** 3) Read band 0 back and compare it with what was written. */
      async readBack() {
        if (!s.plan) throw new ProbeSafetyError("no-write", "nothing was written");
        var read = await readBand0();
        s.r.readbackMatch = fam.key === "fiio" ? driver.matches(read, s.plan.expected, true) : driver.matches(read, s.plan.expected);
        s.phase = "readBack";
        return s.r.readbackMatch;
      },

      /** 4a) The person skips the replug. */
      skipReplug: function () { s.r.replugTested = false; s.r.persistedAfterReplug = null; },

      /** 4b) Replug: [getDevice] resolves a HIDDevice or HIDDevice[] after replug; null/empty = skipped. Verified BEFORE closing s.device. */
      async replug(getDevice) {
        if (!s.plan) throw new ProbeSafetyError("no-write", "nothing was written");
        var rawAgain = typeof getDevice === "function" ? await getDevice() : null;
        if (!rawAgain || (Array.isArray(rawAgain) && !rawAgain.length)) { session.skipReplug(); return null; }
        var again = Array.isArray(rawAgain)
          ? selectHidDevice(rawAgain, { vid: s.device.vendorId, pid: s.device.productId, productName: s.device.productName, family: fam.key, meta: opts.meta })
          : rawAgain;
        var shape = matchFamilyGate(again, opts.meta);
        if (!shape || shape.key !== fam.key ||
            again.vendorId !== s.device.vendorId ||
            again.productId !== s.device.productId ||
            String(again.productName || "") !== String(s.device.productName || "")) {
          throw new ProbeSafetyError("replug-mismatch", "the device after the replug is not the one that was tested");
        }
        try { if (s.device.opened) await s.device.close(); } catch (e) { /* unplugged */ }
        s.device = again;
        s.openedHere = false;
        s.link = null;
        var link = await ensure();
        await verifyLiveSlot(link);
        var read = await driver.readBand0(link);
        s.r.replugTested = true;
        s.r.persistedAfterReplug = read ? driver.matches(read, s.plan.expected, fam.key === "fiio") : null;
        s.phase = "replugged";
        return s.r.persistedAfterReplug;
      },

      /** True while a write started and the exact backup is not yet confirmed back on the DAC. */
      needsRestore: function () { return s.wroteStarted && !s.restoreDone; },

      /** 5) Restore the exact backup of band 0 (up to 2 tries) and compare: restoredMatch. A session that never wrote only checks. */
      async restore() {
        if (!s.backup) throw new ProbeSafetyError("no-backup", "nothing to restore");
        return restoreNow(s.wroteStarted);
      },

      /** The emergency button: write the backup of band 0 back whatever state the session is in. */
      async restoreOriginalEq() {
        if (!s.backup) throw new ProbeSafetyError("no-backup", "there is no backup to restore");
        return restoreNow(true);
      },

      setError: function (e) { s.error = e; },
      markSkipped: function () { s.r.status = "skipped"; },

      result: function () {
        var r = clone(s.r);
        if (!s.wroteStarted) r.status = "skipped";
        else if (s.error) r.status = "error";
        else if (r.restoredMatch === false) r.status = "restore-mismatch";
        else if (r.readbackMatch === false) r.status = "readback-mismatch";
        else if (r.readbackMatch === true && r.restoredMatch === true) r.status = "passed";
        else r.status = "failed";
        return r;
      },

      async close() {
        if (s.openedHere && s.device.opened) { try { await s.device.close(); } catch (e) { /* done */ } }
      }
    };

    async function restoreNow(write) {
      s.r.restoredMatch = false;
      var link = await ensure();
      if (write) await verifyLiveSlot(link);
      var plan = driver.restorePlan ? driver.restorePlan(s.backup, link) : null;
      var match = false;
      for (var attempt = 0; attempt < (write ? 2 : 1) && !match; attempt++) {
        if (attempt > 0) await verifyLiveSlot(link);
        if (write) await sendPlan(driver.restorePlan(s.backup, link));
        var read = await driver.readBand0(link);
        match = driver.matches(read, plan.expected, fam.key === "fiio");
        if (write && match && fam.key === "fiio" && read.qHundredths !== plan.expected.qHundredths) {
          await verifyLiveSlot(link);
          await sendPlan(driver.restorePlan(s.backup, link, plan.expected.qHundredths - read.qHundredths));
          match = driver.matches(await driver.readBand0(link), plan.expected, true);
        }
      }
      s.r.restoredMatch = match;
      s.restoreDone = match;
      s.phase = "restored";
      return match;
    }

    return session;
  }

  /**
   * The whole Step 2 in one call. hooks: { confirmWrite(backup) -> true to go on (required: no consent, no write), waitForReplug() -> device | null,
   * onStep(name, info), options }. The restore runs in finally, whatever went wrong. Returns { verify, error, backupSnapshot }; never throws for a device error.
   */
  async function runSafeWriteTest(device, probeResult, hooks) {
    hooks = hooks || {};
    function step(name, info) { if (typeof hooks.onStep === "function") { try { hooks.onStep(name, info); } catch (e) { /* the UI's problem */ } } }
    var session = createVerifySession(device, probeResult, Object.assign({}, hooks.options || {}, { consent: false }));
    var error = null;
    try {
      step("backup");
      await session.backup();
      var go = typeof hooks.confirmWrite === "function" ? await hooks.confirmWrite(session.backupSnapshot) : false;
      if (go === true) {
        session.grantConsent();
        step("write");
        await session.writeTestBand();
        step("readback");
        var matched = await session.readBack();
        if (matched && typeof hooks.waitForReplug === "function") { step("replug"); await session.replug(hooks.waitForReplug); }
        else session.skipReplug();
      } else {
        session.markSkipped();
      }
    } catch (e) {
      error = e;
      session.setError(e);
    } finally {
      try {
        if (session.needsRestore()) { step("restore"); await session.restore(); }
      } catch (e2) {
        if (!error) error = e2;
        session.setError(e2);
      }
      await session.close();
    }
    return { verify: session.result(), error: error ? { code: error.code || "error", message: String(error.message || error).slice(0, 160) } : null, backupSnapshot: session.backupSnapshot };
  }

  /* ================================================================================================================================ */
  /* the link format: v2 (deflate-raw JSON) and v1 (plain base64url JSON, docs/shared/device-report.js)                               */
  /* ================================================================================================================================ */

  var HEX4 = /^[0-9A-F]{4}$/;
  var HEX2 = /^[0-9A-Fa-f]{2}$/;
  var HEX_FRAME = /^([0-9A-F]{2}( [0-9A-F]{2}){0,63})?$/;
  var HEX_DESC = /^([0-9A-Fa-f]{2}( [0-9A-Fa-f]{2}){0,511})?$/;
  var OP_NAME = /^[A-Za-z0-9_.-]{1,24}$/;
  var TYPE_NAME = /^[A-Z0-9_]{1,16}$/;
  var VERIFY_STATUS = ["passed", "ok", "failed", "readback-mismatch", "restore-mismatch", "error", "skipped"];
  var PII_KEYS = ["credit", "contact", "email", "serial", "serialnumber", "profiles"];

  function SchemaError(path) { this.path = path; }
  function bad(path) { throw new SchemaError(path); }

  function isObj(x) { return !!x && typeof x === "object" && !Array.isArray(x); }
  function absent(x) { return x === undefined || x === null; }
  function str(x, min, max, path) {
    if (typeof x !== "string" || x.length < min || x.length > max || /[\u0000-\u001F\u007F]/.test(x)) bad(path);
    return x;
  }
  function int(x, min, max, path) {
    if (typeof x !== "number" || !isFinite(x) || Math.floor(x) !== x || x < min || x > max) bad(path);
    return x;
  }
  function num(x, min, max, path) {
    if (typeof x !== "number" || !isFinite(x) || x < min || x > max) bad(path);
    return round(x, 3);
  }
  function bool(x, path) { if (typeof x !== "boolean") bad(path); return x; }
  function boolOrNull(x, path) { if (x === null) return null; return bool(x, path); }

  /** A deep copy without the personal-data keys, at any depth: credit, contact, email, serial, serialNumber, profiles. */
  function stripPii(x) {
    if (Array.isArray(x)) return x.map(stripPii);
    if (!isObj(x)) return x;
    var out = {};
    Object.keys(x).forEach(function (k) {
      if (PII_KEYS.indexOf(k.toLowerCase().replace(/[^a-z0-9]/g, "")) >= 0) return;
      out[k] = stripPii(x[k]);
    });
    return out;
  }

  function checkIfaces(list, path) {
    if (!Array.isArray(list) || list.length > 16) bad(path);
    return list.map(function (f, i) {
      var p = path + "[" + i + "]";
      if (!isObj(f) || !Array.isArray(f.eps) || f.eps.length > 8) bad(p);
      var eps = f.eps.map(function (e, j) {
        var q = p + ".eps[" + j + "]";
        if (!isObj(e) || typeof e.a !== "string" || !HEX2.test(e.a) || ["ctl", "iso", "bulk", "int"].indexOf(e.t) < 0 || (e.d !== "in" && e.d !== "out")) bad(q);
        return { a: e.a, t: e.t, d: e.d, m: int(e.m, 0, 65535, q + ".m") };
      });
      return { n: int(f.n, 0, 255, p + ".n"), alt: int(f.alt, 0, 255, p + ".alt"), cls: int(f.cls, 0, 255, p + ".cls"), sub: int(f.sub, 0, 255, p + ".sub"), pro: int(f.pro, 0, 255, p + ".pro"), eps: eps };
    });
  }

  function checkHid(list, path) {
    if (!Array.isArray(list) || list.length > 8) bad(path);
    return list.map(function (c, i) {
      var p = path + "[" + i + "]";
      if (!isObj(c)) bad(p);
      if (typeof c.desc === "string") {
        if (!HEX_DESC.test(c.desc)) bad(p + ".desc");
        return { i: int(c.i, 0, 255, p + ".i"), desc: c.desc.toUpperCase() };
      }
      if (typeof c.page !== "string" || !HEX4.test(c.page) || typeof c.usage !== "string" || !HEX4.test(c.usage) || !Array.isArray(c.reports) || c.reports.length > 16) bad(p);
      return {
        page: c.page, usage: c.usage,
        reports: c.reports.map(function (r, j) {
          var q = p + ".reports[" + j + "]";
          if (!isObj(r) || ["in", "out", "feat"].indexOf(r.kind) < 0) bad(q);
          var o = { kind: r.kind, id: int(r.id, 0, 255, q + ".id"), bytes: int(r.bytes, 0, 65535, q + ".bytes") };
          if (!absent(r.pages)) {
            if (!Array.isArray(r.pages) || r.pages.length > 4 || !r.pages.every(function (x) { return typeof x === "string" && HEX4.test(x); })) bad(q + ".pages");
            o.pages = r.pages.slice();
          }
          return o;
        })
      };
    });
  }

  function checkBand(b, q) {
    if (!isObj(b) || typeof b.type !== "string" || !TYPE_NAME.test(b.type)) bad(q);
    var bo = { i: int(b.i, 0, 31, q + ".i"), type: b.type, f: int(b.f, 0, 4294967295, q + ".f"), g: num(b.g, -1000, 1000, q + ".g"), q: num(b.q, 0, 100000, q + ".q") };
    if (!absent(b.enabled)) bo.enabled = bool(b.enabled, q + ".enabled");
    return bo;
  }

  function checkProbe(p, path) {
    if (!isObj(p)) bad(path);
    if (FAMILY_LABELS.concat(["none"]).indexOf(p.family) < 0) bad(path + ".family");
    var out = { family: p.family };
    if (!absent(p.firmware)) out.firmware = str(p.firmware, 1, 32, path + ".firmware");
    if (!absent(p.slot)) {
      if (typeof p.slot === "number") {
        out.slot = int(p.slot, 0, 255, path + ".slot");
      } else if (isObj(p.slot)) {
        var sl = { index: int(p.slot.index, 0, 255, path + ".slot.index") };
        if (!absent(p.slot.label) && p.slot.label !== null) {
          sl.label = str(p.slot.label, 1, 32, path + ".slot.label");
        } else {
          sl.label = null;
        }
        out.slot = sl;
      } else {
        bad(path + ".slot");
      }
    }
    if (!absent(p.preampDb)) out.preampDb = num(p.preampDb, -128, 32, path + ".preampDb");
    if (!absent(p.bandCount)) out.bandCount = int(p.bandCount, 0, 32, path + ".bandCount");
    if (!absent(p.bands)) {
      if (!Array.isArray(p.bands) || p.bands.length > 32) bad(path + ".bands");
      out.bands = p.bands.map(function (b, i) { return checkBand(b, path + ".bands[" + i + "]"); });
    }
    if (!Array.isArray(p.frames) || p.frames.length > 64) bad(path + ".frames");
    out.frames = p.frames.map(function (f, i) {
      var q = path + ".frames[" + i + "]";
      if (!isObj(f) || typeof f.tx !== "string" || !HEX_FRAME.test(f.tx) || typeof f.rx !== "string" || !HEX_FRAME.test(f.rx)) bad(q);
      var fo = { tx: f.tx, rx: f.rx };
      if (!absent(f.op)) {
        if (typeof f.op !== "string" || !OP_NAME.test(f.op)) bad(q + ".op");
        fo.op = f.op;
      }
      return fo;
    });
    if (!absent(p.notes)) {
      if (!Array.isArray(p.notes) || p.notes.length > 8) bad(path + ".notes");
      out.notes = p.notes.map(function (n, i) {
        return str(n, 1, 120, path + ".notes[" + i + "]");
      });
    }
    return out;
  }

  function checkVerify(v, path) {
    if (!isObj(v) || VERIFY_STATUS.indexOf(v.status) < 0) bad(path + ".status");
    var tb = v.testBand;
    if (!isObj(tb) || typeof tb.type !== "string" || !TYPE_NAME.test(tb.type)) bad(path + ".testBand");
    return {
      status: v.status,
      testBand: { i: int(tb.i, 0, 31, path + ".testBand.i"), type: tb.type, f: int(tb.f, 0, 4294967295, path + ".testBand.f"), g: num(tb.g, -1000, 1000, path + ".testBand.g"), q: num(tb.q, 0, 100000, path + ".testBand.q") },
      readbackMatch: boolOrNull(v.readbackMatch === undefined ? null : v.readbackMatch, path + ".readbackMatch"),
      replugTested: bool(v.replugTested, path + ".replugTested"),
      persistedAfterReplug: boolOrNull(v.persistedAfterReplug === undefined ? null : v.persistedAfterReplug, path + ".persistedAfterReplug"),
      restoredMatch: boolOrNull(v.restoredMatch === undefined ? null : v.restoredMatch, path + ".restoredMatch")
    };
  }

  /* One side of the unplug check: { [slot], preampDb, bands } as read from the DAC. null (or absent) = it could not be read. Whitelist: only these keys; slot only on "after". */
  function checkReplugSide(s, path, withSlot) {
    if (absent(s)) return null;
    if (!isObj(s) || !Array.isArray(s.bands) || s.bands.length > 32) bad(path);
    var out = {};
    if (withSlot) {
      if (s.slot === null) out.slot = null;
      else if (s.slot !== undefined) out.slot = int(s.slot, 0, 255, path + ".slot");
    }
    if (s.preampDb === null) out.preampDb = null;
    else if (s.preampDb !== undefined) out.preampDb = num(s.preampDb, -128, 128, path + ".preampDb");
    out.bands = s.bands.map(function (b, i) { return checkBand(b, path + ".bands[" + i + "]"); });
    return out;
  }

  /** The unplug check of the app: { kept, sent, after, note? } (see the report shape in the spec of 2026-12-09); anything else inside is dropped. */
  function checkReplug(v, path) {
    if (!isObj(v)) bad(path);
    var out = { kept: bool(v.kept, path + ".kept"), sent: checkReplugSide(v.sent, path + ".sent", false), after: checkReplugSide(v.after, path + ".after", true) };
    if (!absent(v.note)) {
      var note = str(v.note, 1, 120, path + ".note");
      if (/:\/\/|www\./i.test(note)) bad(path + ".note");
      out.note = note;
    }
    return out;
  }

  /* The tester's answers (public): { model?, makerApp?, tone? }. A string loses control, zero-width and bidi characters, @, backticks and < >, its whitespace is
   * collapsed, link-like tokens (:// and www.) are removed, at most 80 characters. A bad answer is dropped, it never rejects the report; unknown keys are dropped;
   * tone is one of "500", "1000", "2000", "none". Twin of validateAnswers in docs/api/device-report.js. Returns undefined when nothing is left. */
  var ANSWER_STRIP = /[@`<>\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]/g;
  function cleanAnswer(x) {
    if (typeof x !== "string") return undefined;
    var text = String(x.length > 1000 ? x.slice(0, 1000) : x).replace(/[\t\n\r]/g, " ").replace(ANSWER_STRIP, "").replace(/\s+/g, " ").trim();
    var kept = text.split(" ").filter(function (tok) { return tok && !/:\/\/|www\./i.test(tok); }).join(" ");
    var out = kept.slice(0, 80).trim();
    return out || undefined;
  }
  function cleanAnswers(raw) {
    if (!isObj(raw)) return undefined;
    var out = {};
    var model = cleanAnswer(raw.model);
    if (model) out.model = model;
    var makerApp = cleanAnswer(raw.makerApp);
    if (makerApp) out.makerApp = makerApp;
    if (typeof raw.tone === "string" && ["500", "1000", "2000", "none"].indexOf(raw.tone) >= 0) out.tone = raw.tone;
    return Object.keys(out).length ? out : undefined;
  }

  function checkEnv(env, src, path) {
    if (!isObj(env)) bad(path);
    if (src === "web") return { browser: str(env.browser, 1, 64, path + ".browser") };
    if (typeof env.app !== "string" || !/^[0-9A-Za-z][0-9A-Za-z.+_-]{0,23}$/.test(env.app)) bad(path + ".app");
    if (["release", "beta", "cn", "perf"].indexOf(env.channel) < 0) bad(path + ".channel");
    var out = { phone: str(env.phone, 1, 80, path + ".phone"), android: str(env.android, 1, 16, path + ".android"), sdk: int(env.sdk, 1, 99, path + ".sdk"), app: env.app, channel: env.channel };
    if (!absent(env.ver)) out.ver = str(env.ver, 1, 32, path + ".ver");
    return out;
  }

  /** Validates a v2 report and returns a clean copy (whitelist: whatever else the input holds, personal data included, is dropped): { ok, report } or { ok: false, reason }. */
  function validateReport(raw) {
    try {
      var r = stripPii(raw);
      if (!isObj(r) || r.v !== 2) bad("v");
      if (r.src !== "web" && r.src !== "app") bad("src");
      var u = r.usb;
      if (!isObj(u)) bad("usb");
      if (typeof u.vid !== "string" || !HEX4.test(u.vid)) bad("usb.vid");
      if (typeof u.pid !== "string" || !HEX4.test(u.pid)) bad("usb.pid");
      var usb = { vid: u.vid, pid: u.pid, name: str(u.name, 0, 64, "usb.name") };
      if (!absent(u.maker) && u.maker !== "") usb.maker = str(u.maker, 1, 64, "usb.maker");
      if (!absent(u.bcd)) { if (typeof u.bcd !== "string" || !/^[0-9A-Za-z.]{1,8}$/.test(u.bcd)) bad("usb.bcd"); usb.bcd = u.bcd; }
      usb.eqControl = str(u.eqControl, 1, 64, "usb.eqControl");
      if (!absent(u.ifaces)) usb.ifaces = checkIfaces(u.ifaces, "usb.ifaces");
      if (!absent(u.hid)) usb.hid = checkHid(u.hid, "usb.hid");
      var out = { v: 2, src: r.src, usb: usb, probe: checkProbe(r.probe, "probe") };
      if (!absent(r.verify)) out.verify = checkVerify(r.verify, "verify");
      if (r.src === "app" && !absent(r.replug)) out.replug = checkReplug(r.replug, "replug");
      var answers = cleanAnswers(r.answers);
      if (answers) out.answers = answers;
      out.env = checkEnv(r.env, r.src, "env");
      return { ok: true, report: out };
    } catch (e) {
      if (e instanceof SchemaError) return { ok: false, reason: "schema:" + e.path };
      return { ok: false, reason: "schema" };
    }
  }

  /** The v1 contract of docs/shared/device-report.js (the app's link), checked and normalised to v2: eq -> usb.eqControl, the rest -> env. */
  function normaliseV1(r) {
    try {
      r = stripPii(r);
      if (!isObj(r) || r.v !== 1) bad("v");
      var src = absent(r.src) ? "app" : r.src;
      if (src !== "app" && src !== "web") bad("src");
      var v2 = { v: 2, src: src, usb: { vid: r.vid, pid: r.pid, name: r.name, eqControl: r.eq }, probe: { family: "none", frames: [] } };
      if (!absent(r.maker) && r.maker !== "") v2.usb.maker = r.maker;
      if (!absent(r.ver) && typeof r.ver === "string" && /^[0-9A-Za-z.]{1,8}$/.test(r.ver)) v2.usb.bcd = r.ver;
      if (src === "web") {
        if (!Array.isArray(r.ifaces) || r.ifaces.length !== 0) bad("ifaces");
        v2.env = { browser: r.browser };
      } else {
        v2.usb.ifaces = r.ifaces;
        v2.env = { phone: r.phone, android: r.android, sdk: r.sdk, app: r.app, channel: r.channel };
        if (!absent(r.ver)) v2.env.ver = r.ver;
      }
      if (isObj(r.probe)) {
        if (Array.isArray(r.probe.hid)) v2.usb.hid = r.probe.hid;
        try { v2.probe = checkProbe(r.probe, "probe"); } catch (e) { /* an app probe in a shape this page does not know: dropped */ }
      }
      var res = validateReport(v2);
      return res.ok ? res.report : null;
    } catch (e) {
      return null;
    }
  }

  function b64urlEncode(bytes) {
    var s = "";
    for (var i = 0; i < bytes.length; i += 8192) s += String.fromCharCode.apply(null, bytes.subarray(i, i + 8192));
    return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  }

  function b64urlDecode(text) {
    var b64 = text.replace(/-/g, "+").replace(/_/g, "/");
    while (b64.length % 4) b64 += "=";
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  async function streamThrough(stream, bytes, maxOut) {
    var writer = stream.writable.getWriter();
    var reader = stream.readable.getReader();
    var chunks = [], total = 0;
    var writing = writer.write(bytes).then(function () { return writer.close(); });
    writing.catch(function () { /* surfaces on the reader */ });
    for (;;) {
      var step = await reader.read();
      if (step.done) break;
      total += step.value.length;
      if (maxOut && total > maxOut) { try { await reader.cancel(); } catch (e) { /* done */ } throw new RangeError("too large"); }
      chunks.push(step.value);
    }
    var out = new Uint8Array(total), at = 0;
    chunks.forEach(function (c) { out.set(c, at); at += c.length; });
    return out;
  }

  async function deflateRaw(bytes) {
    if (nodeZlib) return new Uint8Array(nodeZlib.deflateRawSync(bytes, { level: 9 }));
    return streamThrough(new CompressionStream("deflate-raw"), bytes, 0);
  }

  async function inflateRaw(bytes, maxOut) {
    if (nodeZlib) return new Uint8Array(nodeZlib.inflateRawSync(bytes, { maxOutputLength: maxOut }));
    return streamThrough(new DecompressionStream("deflate-raw"), bytes, maxOut);
  }

  async function packFragment(report) {
    var json = JSON.stringify(report);
    var packed = await deflateRaw(new TextEncoder().encode(json));
    return "#v=2&d=" + b64urlEncode(packed);
  }

  /**
   * The link of a v2 report: "#v=2&d=" + base64url (no "=") of the deflate-raw compressed JSON. Personal data (credit, contact, email, serial, serialNumber,
   * profiles) is removed first, at any depth, and the report is rebuilt from the schema whitelist. Too long for the limit: drops usb.hid, then keeps 8 frames.
   * Returns a Promise of the string; rejects when the report does not fit the v2 schema or still exceeds 24000 characters.
   */
  async function encodeFragmentV2(report) {
    var checked = validateReport(stripPii(report));
    if (!checked.ok) throw new Error("report does not fit the v2 schema: " + checked.reason);
    var r = checked.report;
    var frag = await packFragment(r);
    if (frag.length > MAX_FRAGMENT && r.usb.hid) { delete r.usb.hid; frag = await packFragment(r); }
    if (frag.length > MAX_FRAGMENT && r.probe.frames.length > 8) { r.probe.frames = r.probe.frames.slice(0, 8); frag = await packFragment(r); }
    if (frag.length > MAX_FRAGMENT) throw new Error("fragment-too-long");
    return frag;
  }

  /**
   * Reads the location hash. Promise of: null (no #v= / #d=, an ordinary anchor), { ok: true, report, fromVersion: 2 },
   * { ok: true, report, fromVersion: 1, credit? } (v1 normalised to v2, the credit of the link handed back beside the report) or { ok: false, reason }.
   */
  async function decodeFragment(hash) {
    var h = typeof hash === "string" ? hash : "";
    if (h.length < 2 || h.charAt(0) !== "#") return null;
    var frag = h.slice(1);
    if (!/(^|&)(v|d)=/.test(frag)) return null;
    if (h.length > MAX_FRAGMENT) return { ok: false, reason: "too-long" };
    var params = {};
    frag.split("&").forEach(function (pair) {
      var k = pair.split("=")[0];
      if (!(k in params)) params[k] = pair.slice(k.length + 1);
    });
    if (params.v !== "1" && params.v !== "2") return { ok: false, reason: "bad-version" };
    if (!params.d || !/^[A-Za-z0-9_-]+$/.test(params.d)) return { ok: false, reason: "bad-payload" };
    var raw, json;
    try { raw = b64urlDecode(params.d); } catch (e) { return { ok: false, reason: "bad-base64" }; }
    if (params.v === "2") {
      try { raw = await inflateRaw(raw, MAX_INFLATED_BYTES); }
      catch (e) { return { ok: false, reason: e instanceof RangeError || /maxOutputLength|too large/i.test(String(e && e.message)) ? "too-large" : "bad-deflate" }; }
    }
    try { json = new TextDecoder("utf-8", { fatal: true }).decode(raw); } catch (e) { return { ok: false, reason: "bad-utf8" }; }
    var parsed;
    try { parsed = JSON.parse(json); } catch (e) { return { ok: false, reason: "bad-json" }; }
    if (params.v === "2") {
      var checked = validateReport(parsed);
      return checked.ok ? { ok: true, report: checked.report, fromVersion: 2 } : { ok: false, reason: checked.reason };
    }
    var credit = null;
    if (isObj(parsed) && typeof parsed.credit === "string") {
      var sanitized = parsed.credit.replace(/[\u0000-\u001F\u007F]/g, "").trim().slice(0, 40);
      if (sanitized.length > 0) credit = sanitized;
    }
    var report = normaliseV1(isObj(parsed) ? Object.assign({}, parsed) : parsed);
    if (!report) return { ok: false, reason: "schema" };
    var res = { ok: true, report: report, fromVersion: 1 };
    if (credit) res.credit = credit;
    return res;
  }

  /** The v2 report of a probe result: { src, env, verify?, maker? } from the page; returns the validated clean report (throws when it does not fit the schema). */
  function buildReport(result, options) {
    options = options || {};
    var report = { v: 2, src: options.src || "web", usb: clone(result.usb), probe: clone(result.probe), env: clone(options.env) };
    if (options.maker) report.usb.maker = String(options.maker).slice(0, 64);
    if (options.verify) report.verify = clone(options.verify);
    var checked = validateReport(report);
    if (!checked.ok) throw new Error("report does not fit the v2 schema: " + checked.reason);
    return checked.report;
  }

  return {
    REPLY_TIMEOUT_MS: REPLY_TIMEOUT_MS,
    MAX_ATTEMPTS: MAX_ATTEMPTS,
    MAX_FRAGMENT: MAX_FRAGMENT,
    FAMILIES: FAMILIES,
    KNOWN_DEVICES: KNOWN_DEVICES,
    TEST_BAND: TEST_BAND,
    ProbeSafetyError: ProbeSafetyError,
    computeIir: computeIir,
    q30Violation: q30Violation,
    findKnownDevice: findKnownDevice,
    isDeviceBlocked: isDeviceBlocked,
    matchFamilyGate: matchFamilyGate,
    CAPE_READ_TESTER: CAPE_READ_TESTER,
    CAPE_PAIRS: CAPE_PAIRS,
    isPlainAdapter: isPlainAdapter,
    validateFrame: validateFrame,
    selectHidDevice: selectHidDevice,
    probeDevice: probeDevice,
    createVerifySession: createVerifySession,
    runSafeWriteTest: runSafeWriteTest,
    buildReport: buildReport,
    validateReport: validateReport,
    stripPii: stripPii,
    cleanAnswers: cleanAnswers,
    encodeFragmentV2: encodeFragmentV2,
    decodeFragment: decodeFragment
  };
});
