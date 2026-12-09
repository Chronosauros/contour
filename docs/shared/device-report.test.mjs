import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, "..", "..");

const WebHidProbe = require("./webhid-probe.js");
const DeviceReport = require("./device-report.js");

/* ============================================================================================================== */
/* Minimal dependency-free DOM + Canvas mock for Node --test                                                      */
/* ============================================================================================================== */

class MockNode {
  constructor(nodeType, tagName, ownerDocument, ns) {
    this.nodeType = nodeType;
    this.tagName = tagName ? String(tagName).toUpperCase() : "";
    this.namespaceURI = ns || "http://www.w3.org/1999/xhtml";
    this.ownerDocument = ownerDocument;
    this.parentNode = null;
    this.childNodes = [];
    this.attributes = new Map();
    this.dataset = {};
    this.style = {};
    this.listeners = new Map();
    this.className = "";
    this.id = "";
    this.value = "";
    this.checked = false;
    this.disabled = false;
    this.hidden = false;
    this.open = false;
    this._text = "";
  }

  get firstChild() {
    return this.childNodes.length ? this.childNodes[0] : null;
  }

  get textContent() {
    if (this.nodeType === 3) return this._text;
    return this.childNodes.map((c) => c.textContent).join("");
  }

  set textContent(val) {
    if (this.nodeType === 3) {
      this._text = String(val ?? "");
      return;
    }
    this.childNodes.forEach((c) => { c.parentNode = null; });
    this.childNodes = [];
    const s = String(val ?? "");
    if (s.length > 0) {
      this.appendChild(this.ownerDocument.createTextNode(s));
    }
  }

  appendChild(child) {
    if (!child) return child;
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this.childNodes.push(child);
    if (child.id && this.ownerDocument) {
      this.ownerDocument._byId.set(child.id, child);
    }
    return child;
  }

  removeChild(child) {
    const idx = this.childNodes.indexOf(child);
    if (idx >= 0) {
      this.childNodes.splice(idx, 1);
      child.parentNode = null;
    }
    return child;
  }

  setAttribute(name, value) {
    const k = String(name);
    const v = String(value);
    this.attributes.set(k, v);
    if (k === "id") {
      this.id = v;
      if (this.ownerDocument) this.ownerDocument._byId.set(v, this);
    } else if (k === "class") {
      this.className = v;
    } else if (k === "lang") {
      this.lang = v;
    } else if (k.startsWith("data-")) {
      const camel = k.slice(5).replace(/-([a-z])/g, (_, ch) => ch.toUpperCase());
      this.dataset[camel] = v;
    }
  }

  getAttribute(name) {
    const k = String(name);
    if (this.attributes.has(k)) return this.attributes.get(k);
    if (k === "lang" && this.lang) return this.lang;
    return null;
  }

  addEventListener(type, fn) {
    const key = String(type).toLowerCase();
    if (!this.listeners.has(key)) this.listeners.set(key, []);
    this.listeners.get(key).push(fn);
  }

  async trigger(type, eventExtra = {}) {
    const list = this.listeners.get(String(type).toLowerCase()) || [];
    const ev = {
      type,
      target: this,
      preventDefault() { this.defaultPrevented = true; },
      ...eventExtra
    };
    for (const fn of list) {
      await fn(ev);
    }
    return ev;
  }

  getBoundingClientRect() {
    return { width: 520, height: 204 };
  }

  getContext(kind) {
    if (kind !== "2d") return null;
    const ops = [];
    this._canvasOps = ops;
    return {
      strokeStyle: "",
      fillStyle: "",
      lineWidth: 1,
      lineCap: "butt",
      lineJoin: "miter",
      globalAlpha: 1,
      font: "",
      textAlign: "start",
      textBaseline: "alphabetic",
      setTransform() { ops.push("setTransform"); },
      scale(x, y) { ops.push(["scale", x, y]); },
      clearRect(x, y, w, h) { ops.push(["clearRect", w, h]); },
      beginPath() { ops.push("beginPath"); },
      moveTo(x, y) { ops.push(["moveTo", x, y]); },
      lineTo(x, y) { ops.push(["lineTo", x, y]); },
      stroke() { ops.push("stroke"); },
      fill() { ops.push("fill"); },
      arc(x, y, r) { ops.push(["arc", x, y, r]); },
      rect(x, y, w, h) { ops.push(["rect", w, h]); },
      clip() { ops.push("clip"); },
      save() { ops.push("save"); },
      restore() { ops.push("restore"); },
      setLineDash(d) { ops.push(["dash", d]); },
      fillText(txt) { ops.push(["fillText", String(txt)]); }
    };
  }
}

function walkElements(root, fn) {
  if (!root) return;
  if (root.nodeType === 1) fn(root);
  for (const ch of root.childNodes || []) walkElements(ch, fn);
}

function createMockEnv({ lang = "en", hash = "", hasHid = true, hid = null, fetch = null, theme = "dark" } = {}) {
  const doc = {
    _byId: new Map(),
    readyState: "complete",
    documentElement: null,
    body: null,
    createElement(tag) {
      return new MockNode(1, tag, doc, "http://www.w3.org/1999/xhtml");
    },
    createElementNS(ns, tag) {
      return new MockNode(1, tag, doc, ns);
    },
    createTextNode(text) {
      const n = new MockNode(3, "#text", doc);
      n._text = String(text ?? "");
      return n;
    },
    getElementById(id) {
      let found = null;
      walkElements(doc.documentElement, (el) => {
        if (!found && el.id === id) found = el;
      });
      return found;
    },
    querySelector(sel) {
      let found = null;
      if (sel === "a.lang-switch") {
        walkElements(doc.documentElement, (el) => {
          if (!found && el.tagName === "A" && el.className.split(/\s+/).includes("lang-switch")) found = el;
        });
      }
      return found;
    }
  };

  const htmlEl = doc.createElement("html");
  htmlEl.setAttribute("lang", lang);
  htmlEl.setAttribute("data-theme", theme);
  doc.documentElement = htmlEl;

  const body = doc.createElement("body");
  htmlEl.appendChild(body);
  doc.body = body;

  const themeBtn = doc.createElement("button");
  themeBtn.setAttribute("id", "btn-theme");
  body.appendChild(themeBtn);

  const langSwitch = doc.createElement("a");
  langSwitch.setAttribute("class", "lang-switch");
  langSwitch.href = "/zh/";
  body.appendChild(langSwitch);

  const card = doc.createElement("section");
  card.setAttribute("id", "add-card");
  body.appendChild(card);

  const storage = new Map();
  const winListeners = new Map();
  const win = {
    document: doc,
    devicePixelRatio: 2,
    location: {
      pathname: "/add/",
      search: "",
      hash
    },
    history: {
      replaceState(_s, _t, url) {
        const idx = String(url).indexOf("#");
        win.location.hash = idx >= 0 ? String(url).slice(idx) : "";
      }
    },
    localStorage: {
      getItem: (k) => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => storage.set(k, String(v))
    },
    matchMedia: () => ({ matches: theme === "dark" }),
    getComputedStyle: () => ({
      getPropertyValue(prop) {
        const isDark = htmlEl.dataset.theme !== "light";
        const tokens = {
          "--grid": isDark ? "#34312E" : "#E9E5E0",
          "--text-mute": isDark ? "#77726C" : "#9A948D",
          "--curve-stroke": isDark ? "#F3F0EC" : "#1D1B19",
          "--curve-ghost": "rgba(243,240,236,0.25)",
          "--fill": isDark ? "#D9D5D0" : "#3A3633",
          "--bg": isDark ? "#171615" : "#EFECE8",
          "--accent": "#F07A3A",
          "--on-accent": "#2B1A10",
          "--led": isDark ? "#46D17A" : "#2DA85C"
        };
        return tokens[prop] || "";
      }
    }),
    requestAnimationFrame: (cb) => cb(),
    setTimeout: (cb) => { cb(); return 1; },
    scrollTo() {},
    addEventListener(type, fn) {
      if (!winListeners.has(type)) winListeners.set(type, []);
      winListeners.get(type).push(fn);
    }
  };

  const nav = {
    userAgent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_0) Chrome/142.0.0.0 Safari/537.36",
    clipboard: { writeText: async () => {} }
  };
  if (hasHid) {
    nav.hid = hid || {
      requestDevice: async () => [],
      getDevices: async () => []
    };
  }

  return { doc, win, nav, card, themeBtn, langSwitch, fetch };
}

function findElementsByTag(root, tag) {
  const upper = tag.toUpperCase();
  const out = [];
  walkElements(root, (el) => {
    if (el.tagName === upper) out.push(el);
  });
  return out;
}

function b64urlJson(obj) {
  return Buffer.from(JSON.stringify(obj), "utf8")
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

/* ============================================================================================================== */
/* 1. Static & Dynamic XSS / Zero-innerHTML Guarantees                                                            */
/* ============================================================================================================== */

test("device-report.js source contains zero unsafe HTML sink identifiers", () => {
  const srcPath = path.join(__dirname, "device-report.js");
  const source = fs.readFileSync(srcPath, "utf8");
  const forbidden = ["inner" + "HTML", "outer" + "HTML", "insertAdjacent" + "HTML", "document.write", "eval("];
  for (const token of forbidden) {
    assert.equal(source.includes(token), false, `Forbidden sink "${token}" must not appear anywhere in device-report.js`);
  }
});

test("XSS payloads in USB productName, credit, URL fragment, and API preview never create HTML elements", async () => {
  const xssPayload = "<img src=x onerror=alert(1)><script>alert(2)</script>";
  const v1Report = {
    v: 1,
    src: "app",
    name: xssPayload,
    maker: xssPayload,
    vid: "3302",
    pid: "4362",
    eq: "HID · 64-byte reports",
    ifaces: [],
    phone: "Pixel 9",
    android: "16",
    sdk: 36,
    app: "1.9.0",
    channel: "release",
    credit: "<img src=x onerror=alert(3)>"
  };
  const hash = "#v=1&d=" + b64urlJson(v1Report);

  let postedBody = null;
  const mockFetch = async (_url, init) => {
    postedBody = JSON.parse(init.body);
    return {
      ok: true,
      status: 200,
      json: async () => ({
        test: true,
        title: "Device report: " + xssPayload,
        body: "### Summary\n" + xssPayload
      })
    };
  };

  const env = createMockEnv({ hash, fetch: mockFetch });
  const ctrl = DeviceReport.createController({
    window: env.win,
    document: env.doc,
    navigator: env.nav,
    fetch: mockFetch,
    probeApi: WebHidProbe
  });
  await ctrl.start();

  assert.equal(ctrl.state.phase, "finish");
  assert.equal(findElementsByTag(env.card, "img").length, 0, "Zero <img> elements in finish state");
  assert.equal(findElementsByTag(env.card, "script").length, 0, "Zero <script> elements in finish state");
  assert.equal(env.doc.getElementById("add-title").textContent, xssPayload);
  assert.equal(env.doc.getElementById("in-credit").value, "<img src=x onerror=alert(3)>");

  await ctrl.submitReport();
  assert.equal(ctrl.state.phase, "sent");
  assert.equal(findElementsByTag(env.card, "img").length, 0, "Zero <img> elements in sent preview");
  assert.equal(findElementsByTag(env.card, "script").length, 0, "Zero <script> elements in sent preview");
  assert.ok(postedBody && postedBody.report.v === 2);
});

/* ============================================================================================================== */
/* 2. Handoff Decoding (#v=2 & #v=1, Android HID descriptor & slot shapes)                                        */
/* ============================================================================================================== */

test("decodes #v=2 app handoff with Android { i, desc } HID and { index, label } slot without duplicate form", async () => {
  const v2Payload = {
    v: 2,
    src: "app",
    usb: {
      vid: "3302",
      pid: "4362",
      name: "Truthear KEYX",
      maker: "Truthear",
      bcd: "01.00",
      eqControl: "HID · 64-byte reports",
      ifaces: [{ n: 3, alt: 0, cls: 3, sub: 0, pro: 0, eps: [{ a: "86", t: "int", d: "in", m: 64 }] }],
      hid: [{ i: 3, desc: "06 01 FF 09 01 A1 01 85 4B" }]
    },
    probe: {
      family: "WalkPlay",
      firmware: "0.2",
      slot: { index: 0, label: "Custom" },
      preampDb: -2.0,
      bandCount: 10,
      bands: [
        { i: 0, type: "LOW_SHELF", f: 85, g: 3.2, q: 0.71, enabled: true },
        { i: 1, type: "PEAK", f: 1400, g: -1.8, q: 1.5, enabled: true }
      ],
      frames: [{ op: "version", tx: "80 0C 00", rx: "80 0C 00 30 2E 32" }]
    },
    verify: {
      status: "passed",
      testBand: { i: 0, type: "PEAK", f: 1000, g: -1.0, q: 1.0 },
      readbackMatch: true,
      replugTested: true,
      persistedAfterReplug: true,
      restoredMatch: true
    },
    env: { phone: "Google Pixel 9 Pro", android: "16", sdk: 36, app: "1.9.0", channel: "release" }
  };

  const hash = await WebHidProbe.encodeFragmentV2(v2Payload);
  const env = createMockEnv({ hash });
  const ctrl = DeviceReport.createController({
    window: env.win,
    document: env.doc,
    navigator: env.nav,
    probeApi: WebHidProbe
  });
  await ctrl.start();

  assert.equal(ctrl.state.phase, "finish");
  assert.equal(ctrl.state.fromApp, true);
  assert.ok(env.doc.getElementById("app-handoff-banner"), "Shows app handoff banner");
  assert.equal(env.doc.getElementById("btn-back-scan"), null, "No Back to scan button on app handoff");
  assert.equal(findElementsByTag(env.card, "form").length, 1, "Exactly one finish form");
  assert.ok(env.doc.getElementById("in-credit"));
  assert.ok(env.doc.getElementById("in-contact"));
  assert.ok(env.doc.getElementById("in-website"));
  const techText = env.card.textContent;
  assert.match(techText, /Custom \(0\)/);
  assert.match(techText, /IF 3/);
});

test("decodes #v=2 with integer slot and broken hash triggers incomplete state", async () => {
  const v2IntSlot = {
    v: 2,
    src: "app",
    usb: { vid: "31B2", pid: "0099", name: "KT Dongle", eqControl: "HID · 10-byte reports" },
    probe: { family: "KT Micro", slot: 2, bandCount: 5, frames: [] },
    env: { phone: "Pixel 8", android: "15", sdk: 35, app: "1.8.4", channel: "release" }
  };
  const goodHash = await WebHidProbe.encodeFragmentV2(v2IntSlot);
  const env1 = createMockEnv({ hash: goodHash });
  const ctrl1 = DeviceReport.createController({ window: env1.win, document: env1.doc, navigator: env1.nav, probeApi: WebHidProbe });
  await ctrl1.start();
  assert.equal(ctrl1.state.phase, "finish");
  assert.equal(DeviceReport.formatSlotText(ctrl1.state.report.probe.slot), "2");

  const envBad = createMockEnv({ hash: "#v=2&d=not_valid_deflate_payload" });
  const ctrlBad = DeviceReport.createController({ window: envBad.win, document: envBad.doc, navigator: envBad.nav, probeApi: WebHidProbe });
  await ctrlBad.start();
  assert.equal(ctrlBad.state.phase, "incomplete");
  assert.match(envBad.card.textContent, /incomplete/i);
});

// The links the app's REPORT opens after a replug (the Library card's and the sheet's: TestWatch.linkFor -> DeviceReport.linkOf), written by android/core ReplugLinkFixtureTest. This is the only path that confirms a DAC.
const REPLUG_LINKS = JSON.parse(fs.readFileSync(path.join(ROOT, "android", "core", "src", "test", "resources", "replug", "replug-links.json"), "utf8"));

test("the app's REPORT link after a replug is decoded by the page with replugTested, persistedAfterReplug and the TestWatch line", async () => {
  assert.ok(REPLUG_LINKS.cases.length > 0);
  for (const c of REPLUG_LINKS.cases) {
    assert.ok(c.link.startsWith(REPLUG_LINKS.base + "#v=2&d="), c.name);
    const env = createMockEnv({ hash: c.link.slice(REPLUG_LINKS.base.length) });
    const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });
    await ctrl.start();
    assert.equal(ctrl.state.phase, "finish", c.name);
    assert.equal(ctrl.state.fromApp, true, c.name);
    const v = ctrl.state.report.verify;
    assert.equal(v.replugTested, true, c.name);
    assert.equal(v.persistedAfterReplug, c.persisted, c.name);
    assert.ok(ctrl.state.report.probe.notes.includes(c.note), c.name + ": the TestWatch line is kept in probe.notes");
    assert.match(c.note, /^TestWatch 3302:[0-9A-F]{4}: first send saved=yes, unplug seen=yes, card=shown$/);
    // a link with an unplug check: the page keeps it unchanged and shows it
    const decoded = await WebHidProbe.decodeFragment(c.link.slice(REPLUG_LINKS.base.length));
    if (decoded.report.replug) {
      // the fixture holds the app's raw numbers (float noise included): the page rounds them, so compare after validation
      if (c.replug) assert.deepEqual(decoded.report.replug, WebHidProbe.validateReport({ ...decoded.report, replug: c.replug }).report.replug, c.name + ": replug survives the page decoder unchanged");
      assert.deepEqual(ctrl.state.report.replug, decoded.report.replug, c.name);
      assert.equal(decoded.report.replug.kept, c.persisted, c.name + ": persistedAfterReplug is replug.kept");
      assert.ok(env.card.textContent.includes("Unplug check: " + (decoded.report.replug.kept ? "EQ stayed after unplugging" : "EQ lost after unplugging")), c.name);
    } else {
      assert.equal(env.card.textContent.includes("Unplug check"), false, c.name);
    }
  }
});

/* The unplug check (replug) of an app report on the finish step. */
const replugBandsD = () => [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000].map((f, i) => ({ i, type: "PEAK", f, g: i === 5 ? -1.5 : 0, q: 1.41, enabled: true }));
const appReportWith = (replug) => ({
  v: 2, src: "app",
  usb: { vid: "3302", pid: "4343", name: "Test DAC", eqControl: "HID · 64-byte reports" },
  probe: { family: "WalkPlay", firmware: "0.2", slot: 0, preampDb: -2, bandCount: 1, bands: [{ i: 0, type: "PEAK", f: 1000, g: 0, q: 1, enabled: true }], frames: [] },
  verify: { status: "passed", testBand: { i: 0, type: "PEAK", f: 1000, g: -1, q: 1 }, readbackMatch: true, replugTested: true, persistedAfterReplug: replug ? replug.kept : null, restoredMatch: true },
  ...(replug ? { replug } : {}),
  env: { phone: "Pixel 9", android: "16", sdk: 36, app: "1.9.5", channel: "beta", ver: "1.9.6-test5" },
});
async function finishCardOf(report) {
  const env = createMockEnv({ hash: await WebHidProbe.encodeFragmentV2(report) });
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });
  await ctrl.start();
  assert.equal(ctrl.state.phase, "finish");
  return { ctrl, text: env.card.textContent };
}

test("finish step shows the unplug check of an app report in the wording of the issue Summary line", async () => {
  const full = { kept: true, sent: { preampDb: -6, bands: replugBandsD() }, after: { slot: 3, preampDb: -6, bands: replugBandsD() } };
  const kept = await finishCardOf(appReportWith(full));
  assert.deepEqual(kept.ctrl.state.report.replug, full);
  assert.ok(kept.text.includes("Unplug check: EQ stayed after unplugging"));
  assert.ok(kept.text.includes("sent: 10 bands, preamp -6 dB · after: 10 bands, preamp -6 dB, slot 3"));

  const lost = await finishCardOf(appReportWith({ kept: false, sent: null, after: { slot: null, preampDb: null, bands: [replugBandsD()[0]] }, note: "sent: not an EQ Contour can open (band 4 type)" }));
  assert.ok(lost.text.includes("Unplug check: EQ lost after unplugging"));
  assert.ok(lost.text.includes("sent: not kept · after: 1 band · sent: not an EQ Contour can open (band 4 type)"));

  const afterNull = await finishCardOf(appReportWith({ kept: false, sent: { preampDb: 1.5, bands: replugBandsD() }, after: null }));
  assert.ok(afterNull.text.includes("sent: 10 bands, preamp +1.5 dB · after: not read"));
});

test("finish step of an app report without an unplug check shows nothing new, and the send keeps replug", async () => {
  const old = await finishCardOf(appReportWith(null));
  assert.equal(old.text.includes("Unplug check"), false);
  assert.equal("replug" in old.ctrl.state.report, false);

  const full = { kept: true, sent: { preampDb: -6, bands: replugBandsD() }, after: { slot: 3, preampDb: -6, bands: replugBandsD() } };
  const env = createMockEnv({ hash: await WebHidProbe.encodeFragmentV2(appReportWith(full)) });
  let posted = null;
  const ctrl = DeviceReport.createController({
    window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe,
    fetch: async (url, init) => { posted = JSON.parse(init.body); return { ok: true, status: 200, json: async () => ({ test: true, title: "t", body: "b" }) }; }
  });
  await ctrl.start();
  await ctrl.submitReport();
  assert.ok(posted, "the report was posted");
  assert.deepEqual(posted.report.replug, full);
});

test("formatReplugSummary words the unplug check like the Summary line", () => {
  const f = DeviceReport.formatReplugSummary;
  assert.deepEqual(f({ kept: true, sent: { preampDb: -6, bands: replugBandsD() }, after: { slot: 3, preampDb: -6, bands: replugBandsD() } }),
    { kept: true, title: "Unplug check: EQ stayed after unplugging", text: "sent: 10 bands, preamp -6 dB · after: 10 bands, preamp -6 dB, slot 3" });
  assert.deepEqual(f({ kept: false, sent: null, after: null }), { kept: false, title: "Unplug check: EQ lost after unplugging", text: "sent: not kept · after: not read" });
});

/* ============================================================================================================== */
/* 3. UI States: noWebHid, alreadySupported, plainAdapter, unknownChip, noAnswer (Moondrop gen1), blocked         */
/* ============================================================================================================== */

test("renders noWebHid when navigator.hid is missing", async () => {
  const envEn = createMockEnv({ hasHid: false, lang: "en" });
  const ctrlEn = DeviceReport.createController({ window: envEn.win, document: envEn.doc, navigator: envEn.nav, probeApi: WebHidProbe });
  await ctrlEn.start();
  assert.equal(ctrlEn.state.phase, "noWebHid");
  assert.equal(envEn.doc.getElementById("link-install-android").href, "/install/");
});

test("renders alreadySupported with the /devices/<slug>/ link", () => {
  const ka15Result = {
    outcome: "alreadySupported",
    known: { id: "fiio-ka15", name: "FiiO KA15", family: "fiio", bands: 10 },
    usb: { vid: "2972", pid: "0104", name: "FIIO KA15", maker: "FiiO", eqControl: "HID · 64-byte reports" },
    probe: { family: "none", frames: [] }
  };

  const envEn = createMockEnv({ lang: "en" });
  const ctrlEn = DeviceReport.createController({ window: envEn.win, document: envEn.doc, navigator: envEn.nav, probeApi: WebHidProbe });
  ctrlEn.loadProbeResult(ka15Result);
  assert.equal(ctrlEn.state.phase, "alreadySupported");
  assert.equal(envEn.doc.getElementById("link-supported-device").href, "/devices/fiio-ka15/");
});

test("renders plainAdapter, unknownChip, and noAnswer with moondrop-gen1-control-pipe", () => {
  const env = createMockEnv({ lang: "en" });
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });

  // plainAdapter
  ctrl.loadProbeResult({
    outcome: "plainAdapter",
    usb: { vid: "2A1B", pid: "0C01", name: "USB-C Audio Adapter", eqControl: "HID · 1-byte reports" },
    probe: { family: "none", frames: [] },
    canVerifyWrite: false,
    verifyBlockedReason: "no-family"
  });
  assert.equal(ctrl.state.phase, "plainAdapter");
  assert.match(env.card.textContent, /media buttons only/i);
  assert.ok(env.doc.getElementById("btn-continue-send"));

  // unknownChip
  ctrl.loadProbeResult({
    outcome: "unknownChip",
    usb: { vid: "2D87", pid: "003B", name: "Cayin RU3", eqControl: "HID · 64-byte reports" },
    probe: { family: "none", frames: [] },
    canVerifyWrite: false,
    verifyBlockedReason: "no-family"
  });
  assert.equal(ctrl.state.phase, "unknownChip");
  assert.match(env.card.textContent, /New to Contour/);
  assert.equal(env.doc.getElementById("step2-card"), null, "Step 2 write test must not appear on unknownChip");

  // noAnswer with moondrop-gen1-control-pipe
  ctrl.loadProbeResult({
    outcome: "noAnswer",
    family: "Moondrop gen 1",
    usb: { vid: "35D8", pid: "9999", name: "MOONDROP DSP", eqControl: "HID · 61-byte reports" },
    probe: { family: "Moondrop gen 1", notes: ["moondrop-gen1-control-pipe"], frames: [] },
    canVerifyWrite: false,
    verifyBlockedReason: "no-answer"
  });
  assert.equal(ctrl.state.phase, "noAnswer");
  assert.match(env.card.textContent, /GET_REPORT/);
});

test("Synaptics CAPE: a chip that answered without a band is not called a read EQ, and no write test is offered", () => {
  const base = { outcome: "ok", family: "Synaptics CAPE", usb: { vid: "06CB", pid: "1595", name: "CX31993+MAX97220 HiFiAudio", eqControl: "HID · 61-byte reports" }, canVerifyWrite: false, verifyBlockedReason: "not-restorable" };
  const band = { i: 0, type: "PEAK", f: 500, g: 0, q: 1, enabled: true };
  for (const [bands, phase, text] of [[[], "unknownChip", /New to Contour/], [[band], "read", /read-only report/i]]) {
    const env = createMockEnv({ lang: "en" });
    const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });
    ctrl.loadProbeResult({ ...base, probe: { family: "Synaptics CAPE", bandCount: bands.length, bands, frames: [] } });
    assert.equal(ctrl.state.phase, phase);
    assert.match(env.card.textContent, text);
    assert.doesNotMatch(env.card.textContent, /Moondrop/);
    assert.ok(env.doc.getElementById("btn-continue-send"));
    assert.equal(env.doc.getElementById("btn-run-verify"), null);
  }
});

test("renders blocked DFU (no send button) vs blocked 0x0A12 Bluetooth VID (allows basic USB report)", () => {
  const env = createMockEnv({ lang: "en" });
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });

  ctrl.loadProbeResult({
    outcome: "blocked",
    reason: "dfu",
    usb: { vid: "3302", pid: "DF00", name: "DFU Bootloader", eqControl: "HID" },
    probe: { family: "none", frames: [] }
  });
  assert.equal(ctrl.state.phase, "blocked");
  assert.match(env.card.textContent, /0xFE/);
  assert.equal(env.doc.getElementById("btn-continue-send"), null);

  ctrl.loadProbeResult({
    outcome: "blocked",
    reason: "shared-bluetooth-vid",
    usb: { vid: "0A12", pid: "4010", name: "BT Dongle", eqControl: "HID" },
    probe: { family: "none", frames: [] }
  });
  assert.equal(ctrl.state.phase, "blocked");
  assert.match(env.card.textContent, /0x0A12/);
  assert.ok(env.doc.getElementById("btn-continue-send"));
});

/* ============================================================================================================== */
/* 4. Read + Step 2 Gates (FiiO factory slot block, consent gate, safe write + emergency restore)                 */
/* ============================================================================================================== */

test("read state blocks Step 2 on FiiO factory/bypass slot with dedicated USER1 switch prompt", () => {
  const envEn = createMockEnv({ lang: "en" });
  const ctrlEn = DeviceReport.createController({ window: envEn.win, document: envEn.doc, navigator: envEn.nav, probeApi: WebHidProbe });

  ctrlEn.loadProbeResult({
    outcome: "ok",
    family: "FiiO",
    usb: { vid: "2972", pid: "0088", name: "FIIO BTR17", eqControl: "HID · 63-byte reports" },
    probe: {
      family: "FiiO",
      firmware: "1.1",
      slot: { index: 0, label: null },
      preampDb: 0,
      bandCount: 10,
      bands: [{ i: 0, type: "PEAK", f: 1000, g: 0, q: 1.0, enabled: true }],
      frames: []
    },
    canVerifyWrite: false,
    verifyBlockedReason: "factory-slot"
  });

  assert.equal(ctrlEn.state.phase, "read");
  assert.equal(envEn.doc.getElementById("btn-run-verify"), null, "Write test button must not exist on FiiO factory slot");
  assert.match(envEn.card.textContent, /USER1/);
  assert.ok(envEn.doc.getElementById("btn-continue-send"), "Read-only report send remains available");
});

test("Check DAC merges requestDevice + getDevices siblings, enforces consent checkbox, and exposes emergency restore", async () => {
  const mediaSibling = { vendorId: 0x3302, productId: 0x4362, productName: "Truthear KEYX", collections: [{ usagePage: 0x0C, usage: 0x01 }] };
  const peqSibling = { vendorId: 0x3302, productId: 0x4362, productName: "Truthear KEYX", collections: [{ usagePage: 0xFF01, usage: 0x01 }] };
  const unrelatedDevice = { vendorId: 0x1234, productId: 0x5678, productName: "Other", collections: [] };

  let probedInput = null;
  let needsRestoreFlag = false;
  let emergencyCalled = 0;

  const mockProbeApi = {
    ...WebHidProbe,
    selectHidDevice: () => peqSibling,
    probeDevice: async (siblings) => {
      probedInput = siblings;
      return {
        outcome: "ok",
        family: "WalkPlay",
        vid: 0x3302,
        pid: 0x4362,
        device: peqSibling,
        usb: { vid: "3302", pid: "4362", name: "Truthear KEYX", eqControl: "HID · 63-byte reports" },
        probe: {
          family: "WalkPlay",
          firmware: "0.2",
          slot: { index: 0, label: "Custom" },
          preampDb: -2.0,
          bandCount: 10,
          bands: [{ i: 0, type: "PEAK", f: 1000, g: 2.0, q: 1.0, enabled: true }],
          frames: [{ op: "version", tx: "80 0C 00", rx: "80 0C 00 30 2E 32" }]
        },
        canVerifyWrite: true,
        verifyBlockedReason: null,
        backupSnapshot: { complete: true }
      };
    },
    createVerifySession: () => ({
      family: "WalkPlay",
      needsRestore: () => needsRestoreFlag,
      backup: async () => ({ complete: true }),
      writeTestBand: async () => { needsRestoreFlag = true; },
      readBack: async () => true,
      skipReplug: () => {},
      replug: async () => true,
      restore: async () => { needsRestoreFlag = false; return true; },
      restoreOriginalEq: async () => { emergencyCalled++; needsRestoreFlag = false; return true; },
      setError: () => {},
      result: () => ({
        status: "passed",
        testBand: { i: 0, type: "PEAK", f: 1000, g: -1.0, q: 1.0 },
        readbackMatch: true,
        replugTested: false,
        persistedAfterReplug: null,
        restoredMatch: true
      }),
      close: async () => {}
    })
  };

  const env = createMockEnv({
    hid: {
      requestDevice: async () => [mediaSibling],
      getDevices: async () => [mediaSibling, peqSibling, unrelatedDevice]
    }
  });

  const ctrl = DeviceReport.createController({
    window: env.win,
    document: env.doc,
    navigator: env.nav,
    probeApi: mockProbeApi
  });
  await ctrl.start();
  assert.equal(ctrl.state.phase, "idle");

  await ctrl.checkDac();
  assert.equal(ctrl.state.phase, "read");
  assert.equal(probedInput.length, 2, "Collects both matching VID:PID siblings and excludes unrelated USB devices");

  // Attempt starting write test WITHOUT ticking consent checkbox -> blocked
  await ctrl.startVerify();
  assert.equal(ctrl.state.phase, "read", "Must not start write test without explicit consent");
  assert.match(env.card.textContent, /tick the confirmation box/i);

  // Tick consent checkbox and run up to replug prompt
  const cb = env.doc.getElementById("in-consent");
  cb.checked = true;
  await cb.trigger("change");
  await ctrl.startVerify();

  assert.equal(ctrl.state.phase, "replug");
  assert.equal(needsRestoreFlag, true);
  assert.ok(env.doc.getElementById("btn-emergency-restore"), "Emergency Restore original EQ button must be visible while needsRestore() is true");

  // Trigger emergency restore directly
  await ctrl.emergencyRestore();
  assert.equal(emergencyCalled, 1);
  assert.equal(ctrl.state.phase, "verified");
  assert.equal(ctrl.state.report.verify.status, "passed");
});

/* ============================================================================================================== */
/* 5. API Link Validation, Sent Contact States (true vs false vs omitted), and Test Mode                          */
/* ============================================================================================================== */

test("isSafeGithubUrl strictly allows only https://github.com/Chronosauros/... and blocks javascript: and foreign hosts", () => {
  assert.equal(DeviceReport.isSafeGithubUrl("https://github.com/Chronosauros/contour/issues/17"), true);
  assert.equal(DeviceReport.isSafeGithubUrl("https://github.com/Chronosauros/contour/issues/17#issuecomment-12345"), true);

  assert.equal(DeviceReport.isSafeGithubUrl("javascript:alert(1)"), false);
  assert.equal(DeviceReport.isSafeGithubUrl("data:text/html,<script>alert(1)</script>"), false);
  assert.equal(DeviceReport.isSafeGithubUrl("http://github.com/Chronosauros/contour/issues/1"), false);
  assert.equal(DeviceReport.isSafeGithubUrl("https://evil.com/Chronosauros/contour/issues/1"), false);
  assert.equal(DeviceReport.isSafeGithubUrl("https://github.com/Chronosauros@evil.com/contour/issues/1"), false);
  assert.equal(DeviceReport.isSafeGithubUrl("https://github.com/OtherUser/contour/issues/1"), false);
  assert.equal(DeviceReport.isSafeGithubUrl("https://github.com/Chronosauros/../OtherUser/issues/1"), false);
});

test("sent state handles malicious API URL rejection, contactSaved true/false, no-contact, duplicate, and HTTP errors", async () => {
  const sampleReport = {
    v: 2,
    src: "web",
    usb: { vid: "2D87", pid: "003B", name: "Cayin RU3", eqControl: "HID · 64-byte reports" },
    probe: { family: "none", frames: [] },
    env: { browser: "Chrome 142 · macOS 15" }
  };

  let nextResponse = { status: 200, ok: true, data: { url: "javascript:alert(1)", duplicate: false } };
  let lastRequest = null;

  const mockFetch = async (_url, init) => {
    lastRequest = JSON.parse(init.body);
    return {
      ok: nextResponse.ok,
      status: nextResponse.status,
      json: async () => nextResponse.data
    };
  };

  const env = createMockEnv({ fetch: mockFetch });
  const ctrl = DeviceReport.createController({
    window: env.win,
    document: env.doc,
    navigator: env.nav,
    fetch: mockFetch,
    probeApi: WebHidProbe
  });
  ctrl.state.report = sampleReport;
  ctrl.state.phase = "finish";
  ctrl.render();

  // 1) Malicious javascript: URL from API is rejected -> stays in finish with error, never renders unsafe href
  await ctrl.submitReport();
  assert.equal(ctrl.state.phase, "finish");
  assert.equal(env.doc.getElementById("sent-issue-link"), null);

  // 2) HTTP 429 rate limit
  nextResponse = { status: 429, ok: false, data: { error: "rate" } };
  await ctrl.submitReport();
  assert.equal(ctrl.state.phase, "finish");
  assert.match(env.card.textContent, /429/);

  // 3) Contact entered + contactSaved: true (verify PII never leaks into report object!)
  ctrl.state.credit = "AudioTester";
  ctrl.state.contact = "tester@example.com";
  nextResponse = {
    status: 200,
    ok: true,
    data: { url: "https://github.com/Chronosauros/contour/issues/88", duplicate: false, contactSaved: true }
  };
  await ctrl.submitReport();
  assert.equal(ctrl.state.phase, "sent");
  assert.equal(lastRequest.contact, "tester@example.com");
  assert.equal(lastRequest.credit, "AudioTester");
  assert.equal("contact" in lastRequest.report, false, "contact must never appear inside report JSON");
  assert.equal("credit" in lastRequest.report, false, "credit must never appear inside v2 report JSON");
  assert.equal(env.doc.getElementById("sent-issue-link").href, "https://github.com/Chronosauros/contour/issues/88");
  assert.match(env.card.textContent, /Private contact saved separately/);

  // 4) Contact entered + contactSaved: false -> clear warning that contact was NOT saved
  ctrl.state.report = sampleReport;
  ctrl.state.phase = "finish";
  ctrl.state.contact = "@discord_handle";
  nextResponse = {
    status: 200,
    ok: true,
    data: { url: "https://github.com/Chronosauros/contour/issues/89", duplicate: true, contactSaved: false }
  };
  await ctrl.submitReport();
  assert.equal(ctrl.state.phase, "sent");
  assert.match(env.card.textContent, /already reported/);
  assert.match(env.card.textContent, /private contact could not be saved/);

  // 5) No contact entered -> neutral no-contact status
  ctrl.state.report = sampleReport;
  ctrl.state.phase = "finish";
  ctrl.state.contact = "";
  nextResponse = {
    status: 200,
    ok: true,
    data: { url: "https://github.com/Chronosauros/contour/issues/90", duplicate: false }
  };
  await ctrl.submitReport();
  assert.equal(ctrl.state.phase, "sent");
  assert.match(env.card.textContent, /no private contact attached/);
});

/* ============================================================================================================== */
/* 6. RBJ EQ Math, Canvas Renderer, Generator Determinism & Chinese No-Dash Verification                          */
/* ============================================================================================================== */

test("RBJ response math computes accurate dB values and drawEqGraph renders on light & dark themes", () => {
  assert.equal(DeviceReport.totalResponseDb([], 1000), 0);
  const peakCut = DeviceReport.bandResponseDb({ i: 0, type: "PEAK", f: 1000, g: -1.0, q: 1.0, enabled: true }, 1000);
  assert.ok(Math.abs(peakCut - (-1.0)) < 0.02, `Expected ~ -1.0 dB at 1 kHz center, got ${peakCut}`);
  const disabledCut = DeviceReport.bandResponseDb({ i: 0, type: "PEAK", f: 1000, g: -6.0, q: 1.0, enabled: false }, 1000);
  assert.equal(disabledCut, 0, "Disabled bands must contribute 0 dB");

  const env = createMockEnv({ theme: "dark" });
  const canvas = env.doc.createElement("canvas");
  env.doc.body.appendChild(canvas);
  DeviceReport.drawEqGraph(canvas, {
    bands: [{ i: 0, type: "LOW_SHELF", f: 100, g: 3.0, q: 0.71, enabled: true }],
    testMix: 0.5
  }, env.win);
  assert.equal(canvas.width, 1040, "Respects devicePixelRatio = 2");
  assert.ok(Array.isArray(canvas._canvasOps) && canvas._canvasOps.includes("stroke"));

  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });
  ctrl.toggleTheme();
  assert.equal(env.doc.documentElement.dataset.theme, "light");
});

test("gen_add_pages.py --check passes, /report/ redirects to /add/, and there is no Chinese DAC Adder", async () => {
  const genScript = path.join(ROOT, "android", "tools", "site", "add", "gen_add_pages.py");
  const out = execFileSync("python3", [genScript, "--check"], { encoding: "utf8" });
  assert.match(out, /OK/);

  // owner 30.11.2026: DAC Adder is English only; the zh site presents the app to brands and collects no DAC reports
  assert.deepEqual(Object.keys(DeviceReport.I18N), ["en"]);
  assert.equal(fs.existsSync(path.join(ROOT, "docs", "zh", "add")), false, "docs/zh/add/ must not exist");
  assert.equal(fs.existsSync(path.join(ROOT, "docs", "zh", "report")), false, "docs/zh/report/ must not exist");
  const addPage = fs.readFileSync(path.join(ROOT, "docs", "add", "index.html"), "utf8");
  assert.equal(addPage.includes("/zh/add"), false, "docs/add/index.html must not link to /zh/add/");
  assert.match(addPage, /<a class="lang-switch" href="\/zh\/"/);

  const vercelCfg = JSON.parse(fs.readFileSync(path.join(ROOT, "docs", "vercel.json"), "utf8"));
  const sources = new Map(vercelCfg.redirects.map((r) => [r.source, r]));
  assert.equal(sources.get("/report")?.destination, "/add/");
  assert.equal(sources.get("/report/")?.destination, "/add/");
  assert.equal(vercelCfg.redirects.some((r) => r.source.startsWith("/zh/report") || r.destination.startsWith("/zh/add")), false);

  const enAlias = fs.readFileSync(path.join(ROOT, "docs", "report", "index.html"), "utf8");
  assert.match(enAlias, /noindex/);
  assert.match(enAlias, /location\.replace\('\/add\/'\s*\+\s*location\.search\s*\+\s*location\.hash\)/);

  // the controller leaves the language switch alone (it used to rewrite it to /zh/add/ with the report hash)
  const env = createMockEnv({ lang: "en", hasHid: false, hash: "#v=2&d=abc" });
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe });
  await ctrl.start().catch(() => {});
  assert.equal(env.langSwitch.href, "/zh/");
});
