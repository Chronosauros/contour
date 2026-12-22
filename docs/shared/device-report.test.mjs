import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";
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
    },
    removeEventListener(type, fn) {
      winListeners.set(type, (winListeners.get(type) || []).filter(f => f !== fn));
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

  return { doc, win, nav, card, themeBtn, langSwitch, fetch, winListeners };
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
      const { after, kept } = decoded.report.replug;
      const verdict = !after ? "EQ state unknown after unplugging" : kept ? "EQ stayed after unplugging" : "EQ lost after unplugging";
      assert.ok(env.card.textContent.includes("Unplug check: " + verdict), c.name);
      if (c.name === "added-after-not-read") {
        assert.doesNotMatch(env.card.textContent, /EQ lost after unplugging|Active Slot101/);
        assert.equal(env.doc.getElementById("add-canvas"), null);
      }
      if (c.name === "added-kept" || c.name === "added-lost") {
        assert.ok(env.card.textContent.includes("Active Slot" + after.slot));
        assert.ok(env.card.textContent.includes("Preamp" + after.preampDb.toFixed(1) + " dB"));
        assert.ok(env.card.textContent.includes(after.bands.length + " bands read"));
        const expected = env.doc.createElement("canvas");
        DeviceReport.drawEqGraph(expected, { bands: after.bands }, env.win);
        assert.deepEqual(env.doc.getElementById("add-canvas")._canvasOps, expected._canvasOps);
      }
    } else {
      assert.equal(env.card.textContent.includes("Unplug check"), false, c.name);
    }
    // the answers of the app (model, makerApp, tone) survive the page decoder unchanged and the finish screen shows them read-only (spec 09.12.2026)
    const rowsNode = env.doc.getElementById("report-answers");
    if (c.answers) {
      assert.deepEqual(decoded.report.answers, c.answers, c.name + ": answers survive the page decoder unchanged");
      assert.deepEqual(ctrl.state.report.answers, c.answers, c.name + ": the validated report has exactly those answers");
      const expected = (c.answers.model ? "Model" + c.answers.model : "") +
        (c.answers.makerApp ? "Maker app with EQ" + c.answers.makerApp : "") +
        (c.answers.tone ? "Tone check" + (c.answers.tone === "none" ? "No difference" : c.answers.tone + " Hz quieter") : "");
      assert.ok(rowsNode, c.name + ": the answer rows are shown");
      assert.equal(rowsNode.textContent, expected, c.name + ": the read-only rows Model / Maker app with EQ / Tone check");
    } else {
      assert.equal("answers" in ctrl.state.report, false, c.name + ": no answers in the link, none in the report");
      assert.equal(rowsNode, null, c.name);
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
  assert.deepEqual(f({ kept: false, sent: null, after: null }), { kept: false, title: "Unplug check: EQ state unknown after unplugging", text: "sent: not kept · after: not read" });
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

test("WalkPlay remains report-only even if a stale probe offers a write test", async () => {
  const env = createMockEnv();
  let sessions = 0;
  const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav,
    probeApi: { ...WebHidProbe, createVerifySession: () => { sessions++; } } });
  for (const canVerifyWrite of [false, true]) {
    ctrl.loadProbeResult({ ...appReportWith(), outcome: "ok", canVerifyWrite, verifyBlockedReason: canVerifyWrite ? null : "not-restorable" });
    assert.deepEqual(ctrl.state.classification, { phase: "read", step2Mode: "unavailable", blockedReason: "not-restorable" });
    ctrl.state.consentChecked = true;
    await ctrl.startVerify();
    assert.equal(sessions, 0);
    assert.equal(ctrl.state.phase, "read");
    assert.equal(ctrl.state.report.probe.family, "WalkPlay");
    assert.equal(ctrl.state.report.verify, undefined);
  }
});

const fiioUserProbe = () => ({
  outcome: "ok", family: "FiiO", vid: 0x2972, pid: 0x0999,
  usb: { vid: "2972", pid: "0999", name: "Test DAC", eqControl: "HID · 63-byte reports" },
  probe: {
    family: "FiiO", slot: { index: 160, label: "USER1" }, preampDb: -2, bandCount: 1,
    bands: [{ i: 0, type: "PEAK", f: 1000, g: 2, q: 1, enabled: true }],
    frames: [{ op: "SLOT", tx: "BB 0B 00 00 16 00 C9 EE", rx: "BB 0B 00 00 16 01 A0 3D EE" }]
  },
  canVerifyWrite: true, verifyBlockedReason: null, backupSnapshot: { complete: true }
});

test("Check DAC keeps only chooser interfaces, enforces consent and exposes emergency restore", async () => {
  const mediaSibling = { vendorId: 0x2972, productId: 0x0999, productName: "Test DAC", collections: [{ usagePage: 0x0C, usage: 0x01 }] };
  const peqSibling = { vendorId: 0x2972, productId: 0x0999, productName: "Test DAC", collections: [{ usagePage: 0xFF01, usage: 0x01 }] };
  const unrelatedDevice = { vendorId: 0x1234, productId: 0x5678, productName: "Other", collections: [] };

  let probedInput = null;
  let needsRestoreFlag = false;
  let emergencyCalled = 0;

  const mockProbeApi = {
    ...WebHidProbe,
    selectHidDevice: () => peqSibling,
    probeDevice: async (siblings) => {
      probedInput = siblings;
      return { ...fiioUserProbe(), device: peqSibling };
    },
    createVerifySession: (device) => ({
      device,
      family: "FiiO",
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
      requestDevice: async () => [mediaSibling, peqSibling],
      getDevices: async () => [mediaSibling, peqSibling, { ...peqSibling }, unrelatedDevice]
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
  assert.deepEqual(probedInput, [mediaSibling, peqSibling]);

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
  assert.equal(ctrl.state.verifySession.device, peqSibling);
  assert.equal(needsRestoreFlag, true);
  assert.ok(env.doc.getElementById("btn-emergency-restore"), "Emergency Restore original EQ button must be visible while needsRestore() is true");

  // Trigger emergency restore directly
  await ctrl.emergencyRestore();
  assert.equal(emergencyCalled, 1);
  assert.equal(ctrl.state.phase, "verified");
  assert.equal(ctrl.state.report.verify.status, "passed");
});

test("Restore debt survives navigation and serializes both restore orders", async () => {
  for (const emergencyFirst of [true, false]) {
    const env = createMockEnv(), fetch = mkFetch();
    let release, restores = 0, closed = 0, owed = false;
    const restore = async () => {
      if (++restores === 1) { await new Promise(resolve => { release = resolve; }); return false; }
      owed = false;
      return true;
    };
    const session = {
      backup: async () => ({}), writeTestBand: async () => { owed = true; }, readBack: async () => true,
      needsRestore: () => owed, skipReplug() {}, restore, restoreOriginalEq: restore, close() { closed++; },
      result: () => ({ ...appReportWith().verify, status: owed ? "restore-mismatch" : "passed", restoredMatch: !owed })
    };
    const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav, fetch,
      probeApi: { ...WebHidProbe, createVerifySession: () => session } });
    ctrl.loadProbeResult(fiioUserProbe());
    ctrl.state.consentChecked = true;
    await ctrl.startVerify();
    const event = { preventDefault() { this.prevented = true; } };
    env.winListeners.get("beforeunload")[0](event);
    assert.ok(event.prevented && event.returnValue);
    await ctrl.start("#about");
    assert.equal(ctrl.state.phase, "replug");
    let cancel;
    env.nav.hid.requestDevice = () => new Promise(resolve => { cancel = resolve; });
    const chooser = ctrl.replugNow();
    await Promise.all([ctrl.emergencyRestore(), ctrl.skipReplug()]);
    assert.equal(restores, 0);
    cancel([]);
    await chooser;
    env.nav.hid.requestDevice = async () => [];
    const pending = emergencyFirst ? ctrl.emergencyRestore() : ctrl.skipReplug();
    assert.ok(env.doc.getElementById("btn-emergency-restore").disabled);
    if (emergencyFirst) assert.ok(env.doc.getElementById("btn-skip-replug").disabled);
    await Promise.all([ctrl.emergencyRestore(), ctrl.skipReplug(), ctrl.replugNow(), ctrl.reset(), ctrl.checkDac()]);
    assert.equal(restores, 1);
    release();
    await pending;
    await ctrl.reset();
    await ctrl.checkDac();
    await ctrl.start(await WebHidProbe.encodeFragmentV2(appReportWith()));
    assert.equal(ctrl.state.verifySession, session);
    assert.equal(closed, 0);
    assert.equal(ctrl.state.report.verify.status, "restore-mismatch");
    if (emergencyFirst) assert.ok(env.doc.getElementById("btn-replug-now"));
    else assert.ok(env.doc.getElementById("btn-reset").disabled);
    await ctrl.emergencyRestore();
    assert.equal(ctrl.state.verifyResult.status, "passed");
    assert.equal(ctrl.state.report.verify.restoredMatch, true);
    assert.equal(closed, 1);
    assert.equal(env.winListeners.get("beforeunload").length, 0);
    await env.doc.getElementById("btn-continue-send").trigger("click");
    await ctrl.submitReport();
    assert.equal(fetch.calls.at(-1).body.report.verify.status, "passed");
  }
});

test("Failed comparison goes straight to restore with the fresh probe", async () => {
  const env = createMockEnv();
  let owed = false, restored = false, done;
  const fresh = { ...fiioUserProbe().probe, preampDb: -3, frames: [{ op: "PREAMP", tx: "BB 0B 00 02 17 00 42 EE", rx: "BB 0B 00 02 17 02 FF E2 91 EE" }] };
  const session = {
    backup: async () => ({}), backupProbe: fresh, needsRestore: () => owed,
    writeTestBand: async () => { owed = true; },
    readBack: async () => {
      assert.ok(!env.doc.getElementById("add-canvas")._canvasOps.some(op => op[1] === "✓"));
      return false;
    },
    restore: async () => {
      done = env.card.textContent.includes("✓Read back & compare");
      restored = true;
      owed = false;
      return true;
    },
    result: () => ({ ...appReportWith().verify, status: "readback-mismatch", readbackMatch: false, restoredMatch: restored })
  };
  const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav, fetch: mkFetch(),
    probeApi: { ...WebHidProbe, createVerifySession: () => session } });
  ctrl.loadProbeResult(fiioUserProbe());
  ctrl.state.consentChecked = true;
  await ctrl.startVerify();
  assert.equal(ctrl.state.phase, "verified");
  assert.equal(done, false);
  assert.equal(ctrl.state.report.verify.restoredMatch, true);
  assert.deepEqual(ctrl.state.report.probe, fresh);
  await env.doc.getElementById("btn-continue-send").trigger("click");
  assert.doesNotMatch(env.card.textContent, /Read-only scan/);
  assert.match(env.card.textContent, /Write test finished with a mismatch/);
});

test("Slot drift before writing shows a skipped test and offers Check DAC", async () => {
  const env = createMockEnv();
  const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav,
    probeApi: { ...WebHidProbe, createVerifySession: () => ({
      backup: async () => { throw new WebHidProbe.ProbeSafetyError("slot-drift"); },
      needsRestore: () => false, setError() {},
      result: () => ({ ...appReportWith().verify, status: "skipped", readbackMatch: null, restoredMatch: null })
    }) } });
  ctrl.loadProbeResult(fiioUserProbe());
  ctrl.state.consentChecked = true;
  await ctrl.startVerify();
  assert.match(env.card.textContent, /Safe write test skipped/);
  assert.match(env.card.textContent, /The active EQ slot changed/);
  assert.doesNotMatch(env.card.textContent, /mismatch|restore was attempted/i);
  assert.equal(env.doc.getElementById("btn-reset").textContent, "Check DAC");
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

/* ============================================================================================================== */
/* Reporting stage 2: tester answers, not-read reasons, lookup notices, contact texts                              */
/* ============================================================================================================== */

const flush = () => new Promise((resolve) => setImmediate(resolve));

/* A fetch that answers the read-only lookup (GET) with [match] and files the POST in test mode; every call is recorded. */
function mkFetch({ match = null, fail = false } = {}) {
  const calls = [];
  const fn = async (url, init) => {
    const method = (init && init.method) || "GET";
    calls.push({ url: String(url), method, body: init && init.body ? JSON.parse(init.body) : null });
    if (method === "GET") {
      if (fail) throw new Error("offline");
      return { ok: true, status: 200, json: async () => ({ match }) };
    }
    return { ok: true, status: 200, json: async () => ({ test: true, title: "t", body: "b" }) };
  };
  fn.calls = calls;
  return fn;
}

/* The finish screen of an app link (fromApp) or of a computer report put into the controller. */
async function finishOf(report, { fromApp = true, fetch = mkFetch() } = {}) {
  const env = createMockEnv(fromApp ? { hash: await WebHidProbe.encodeFragmentV2(report) } : {});
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe, fetch });
  if (fromApp) {
    await ctrl.start();
  } else {
    ctrl.state.report = report;
    ctrl.state.phase = "finish";
    ctrl.render();
  }
  assert.equal(ctrl.state.phase, "finish");
  await flush();
  return { ctrl, env, fetch, text: () => env.card.textContent, notice: () => env.doc.getElementById("report-notice").textContent };
}

const unreadApp = (over = {}) => ({
  v: 2, src: "app",
  usb: { vid: "1234", pid: "5678", name: "Mystery DAC", eqControl: "HID · 64-byte reports", ...(over.usb || {}) },
  probe: { family: "none", frames: [], ...(over.probe || {}) },
  ...(over.top || {}),
  env: { phone: "Pixel 9", android: "16", sdk: 36, app: "1.9.5", channel: "beta", ver: "1.9.6-test6" },
});
const unreadWeb = (over = {}) => ({
  v: 2, src: "web",
  usb: { vid: "1234", pid: "5678", name: "Mystery DAC", eqControl: "HID · 64-byte reports", ...(over.usb || {}) },
  probe: { family: "none", frames: [], ...(over.probe || {}) },
  env: { browser: "Chrome 142 · macOS 15" },
});

test("A late POST cannot change a newer fragment", async () => {
  for (const fail of [false, true]) {
    let release;
    const fetch = async (url, init) => {
      if (init.method === "GET") return { ok: true, json: async () => ({}) };
      await new Promise(resolve => { release = resolve; });
      if (fail) throw new Error("offline");
      return { ok: true, json: async () => ({ url: "https://github.com/Chronosauros/contour/issues/42" }) };
    };
    const { ctrl, env } = await finishOf(unreadApp(), { fetch });
    const old = ctrl.submitReport();
    await ctrl.start(await WebHidProbe.encodeFragmentV2(unreadApp({ usb: { pid: "8888" } })));
    release();
    await old;
    assert.equal(ctrl.state.phase, "finish");
    assert.equal(ctrl.state.report.usb.pid, "8888");
    assert.equal(ctrl.state.sentResponse, null);
    assert.equal(ctrl.state.networkError, "");
    assert.equal(env.doc.getElementById("btn-submit-report").disabled, false);
  }
});

test("Rechecking a different DAC clears model and maker answers", async () => {
  const first = { productName: "FiiO" }, second = { productName: "Other" };
  const env = createMockEnv({ hid: { requestDevice: async () => [second] } }), fetch = mkFetch();
  const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav, fetch,
    probeApi: { ...WebHidProbe, probeDevice: async () => ({ ...unreadWeb(), device: second, outcome: "unknownChip" }) } });
  ctrl.loadProbeResult({ ...unreadWeb({ probe: { family: "FiiO" } }), device: first, outcome: "ok", verifyBlockedReason: "factory-slot" });
  await env.doc.getElementById("btn-continue-send").trigger("click");
  for (const id of ["in-answer-model", "in-answer-maker"]) {
    const field = env.doc.getElementById(id);
    field.value = "FiiO";
    await field.trigger("input");
  }
  await env.doc.getElementById("btn-back-scan").trigger("click");
  await env.doc.getElementById("btn-recheck-fiio").trigger("click");
  assert.equal(ctrl.state.answerModel, "");
  assert.equal(ctrl.state.answerMaker, "");
  await env.doc.getElementById("btn-continue-send").trigger("click");
  await ctrl.submitReport();
  assert.equal(fetch.calls.at(-1).body.report.answers, undefined);
});

test("Only enabled pass filters count at zero gain", async () => {
  const bands = ["LOW_PASS", "HIGH_PASS", "BAND_PASS", "PEAK", "LOW_PASS"].map((type, i) =>
    ({ i, type, f: 1000, g: 0, q: 1, enabled: i !== 4 }));
  const { text } = await finishOf(unreadWeb({ probe: { family: "FiiO", bands } }), { fromApp: false });
  assert.match(text(), /3 active \/ 5/);
});

test("Copy raw JSON waits for successful clipboard completion", async () => {
  const { ctrl, env } = await finishOf(unreadApp());
  env.win.setTimeout = () => 1;
  const copy = () => env.doc.getElementById("btn-copy-json").trigger("click");
  for (const clipboard of [undefined, { writeText: async () => { throw new Error("denied"); } }]) {
    env.nav.clipboard = clipboard;
    await copy();
    assert.equal(ctrl.state.copiedJson, false);
  }
  let release;
  env.nav.clipboard = { writeText: () => new Promise(resolve => { release = resolve; }) };
  const pending = copy();
  assert.equal(ctrl.state.copiedJson, false);
  release();
  await pending;
  assert.equal(ctrl.state.copiedJson, true);
});

test("Unknown replug persistence is never called volatile", () => {
  const env = createMockEnv();
  const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav, probeApi: WebHidProbe });
  ctrl.state.verifyResult = appReportWith().verify;
  ctrl.state.phase = "verified";
  ctrl.render();
  assert.match(env.card.textContent, /Unplug check: EQ state unknown after unplugging/);
  assert.doesNotMatch(env.card.textContent, /volatile|replug check skipped/);
});

test("Fallback reports omit out-of-range preamp and count but keep frames", () => {
  const env = createMockEnv();
  const ctrl = DeviceReport.createController({ window: env.win, navigator: env.nav, probeApi: WebHidProbe });
  const frames = [{ op: "PREAMP", tx: "80 03", rx: "80 03 00 00 2D" }];
  ctrl.loadProbeResult({ ...unreadWeb({ probe: { family: "WalkPlay", frames, preampDb: 45, bandCount: 200 } }), outcome: "ok" });
  assert.deepEqual(ctrl.state.report.probe, { family: "WalkPlay", frames });
  assert.ok(WebHidProbe.validateReport(ctrl.state.report).ok);
  const bands = [{ i: 0, type: "PEAK", f: 13619, g: 1464, q: 0 }];
  ctrl.loadProbeResult({ ...unreadWeb({ probe: { family: "KT Micro", frames, bands, bandCount: 1 } }), outcome: "ok" });
  assert.deepEqual(ctrl.state.report.probe, { family: "KT Micro", frames });
});

test("app report with answers: the finish screen shows Model, Maker app with EQ and Tone check read-only, with no inputs, and sends them unchanged", async () => {
  const report = unreadApp({ top: { answers: { model: "JCally JM6 Pro", makerApp: "FiiO Control", tone: "1000" } } });
  const { ctrl, env, fetch } = await finishOf(report);
  assert.deepEqual(ctrl.state.report.answers, { model: "JCally JM6 Pro", makerApp: "FiiO Control", tone: "1000" });
  const rows = env.doc.getElementById("report-answers").textContent;
  assert.equal(rows, "ModelJCally JM6 ProMaker app with EQFiiO ControlTone check1000 Hz quieter");
  assert.equal(env.doc.getElementById("in-answer-model"), null);
  assert.equal(env.doc.getElementById("in-answer-maker"), null);
  await ctrl.submitReport();
  const post = fetch.calls.find((c) => c.method === "POST");
  assert.deepEqual(post.body.report.answers, { model: "JCally JM6 Pro", makerApp: "FiiO Control", tone: "1000" });

  const none = await finishOf(unreadApp({ top: { answers: { tone: "none" } } }));
  assert.equal(none.env.doc.getElementById("report-answers").textContent, "Tone checkNo difference");
  const onlyModel = await finishOf(unreadApp({ top: { answers: { model: "Box" } } }));
  assert.equal(onlyModel.env.doc.getElementById("report-answers").textContent, "ModelBox");
  // a link without answers shows no rows
  assert.equal((await finishOf(unreadApp())).env.doc.getElementById("report-answers"), null);
});

test("computer report: two optional public inputs above the credit field, typed values go to report.answers before POST", async () => {
  const { ctrl, env, fetch } = await finishOf(unreadWeb(), { fromApp: false });
  const model = env.doc.getElementById("in-answer-model");
  const maker = env.doc.getElementById("in-answer-maker");
  assert.ok(model && maker);
  assert.equal(model.maxLength, 80);
  assert.equal(maker.maxLength, 80);
  assert.equal(model.placeholder, "e.g. JCally JM6 Pro, as on the box");
  assert.equal(maker.placeholder, "e.g. FiiO Control, a web EQ page, or none");
  const text = env.card.textContent;
  assert.ok(text.includes("Model nameOptional · Public"));
  assert.ok(text.includes("Maker app or website with EQOptional · Public"));
  assert.ok(text.indexOf("Model name") < text.indexOf("Maker app or website with EQ"));
  assert.ok(text.indexOf("Maker app or website with EQ") < text.indexOf("Name on the supported devices list"));

  model.value = "  JCally   JM6 Pro ";
  await model.trigger("input");
  maker.value = "FiiO Control https://evil.example";
  await maker.trigger("input");
  ctrl.state.credit = "Nick";
  await ctrl.submitReport();
  const post = fetch.calls.find((c) => c.method === "POST");
  assert.deepEqual(post.body.report.answers, { model: "JCally JM6 Pro", makerApp: "FiiO Control" });
  assert.equal("credit" in post.body.report, false);
  assert.equal("tone" in post.body.report.answers, false, "no tone check on the web");

  // nothing typed: no answers key at all
  const blank = await finishOf(unreadWeb(), { fromApp: false });
  await blank.ctrl.submitReport();
  assert.equal("answers" in blank.fetch.calls.find((c) => c.method === "POST").body.report, false);
});

test("not read: each reason has its approved sentence on the finish screen, and only a not-read report shows one", async () => {
  const U = "Contour does not know this DAC's chip yet.";
  const cases = [
    ["unknown, computer", unreadWeb(), false, U + " If the maker has an app or website with EQ for it, name it above - that is how a new chip gets added."],
    ["unknown, app", unreadApp(), true, U],
    ["unknown, app, plain HID", unreadApp({ usb: { eqControl: "HID" } }), true, U],
    ["buttons, app", unreadApp({ usb: { eqControl: "Buttons only" } }), true, "This DAC has only playback buttons and no EQ that Contour can reach, so it cannot be added."],
    ["buttons, computer (media keys only)", unreadWeb({ usb: { hid: [{ page: "000C", usage: "0001", reports: [{ kind: "in", id: 0, bytes: 3, pages: ["000C"] }] }] } }), false, "This DAC has only playback buttons and no EQ that Contour can reach, so it cannot be added."],
    ["nohid, app", unreadApp({ usb: { eqControl: "No HID interface" } }), true, "This DAC shows no HID interface, so Contour has no way to reach an EQ in it yet."],
    ["nohid, app, with the tester's answer", unreadApp({ usb: { eqControl: "No HID interface" }, top: { answers: { makerApp: "FiiO Control" } } }), true, "This DAC shows no HID interface, so Contour has no way to reach an EQ in it yet."],
    ["noAnswer, app", unreadApp({ probe: { family: "WalkPlay" } }), true, "The DAC did not answer. Plug headphones into it, close other audio apps, unplug and plug it back in, then send the report again."],
    ["web, known family", unreadWeb({ probe: { family: "KT Micro" } }), false, "A computer browser reaches less of this DAC than Contour on Android. If you have an Android phone, send the report from Contour."],
    ["web, Moondrop gen 1", unreadWeb({ probe: { family: "Moondrop gen 1", notes: ["moondrop-gen1-control-pipe"] } }), false, "A computer browser reaches less of this DAC than Contour on Android. If you have an Android phone, send the report from Contour."],
  ];
  for (const [name, report, fromApp, sentence] of cases) {
    const f = await finishOf(report, { fromApp });
    const node = f.env.doc.getElementById("report-not-read");
    assert.ok(node, name);
    assert.equal(node.textContent, sentence, name);
  }
  // a read (bands) shows nothing, with or without "No HID interface"
  const read = unreadApp({ probe: { family: "WalkPlay", bandCount: 1, bands: [{ i: 0, type: "PEAK", f: 1000, g: 0, q: 1, enabled: true }] } });
  assert.equal((await finishOf(read)).env.doc.getElementById("report-not-read"), null);
  assert.equal((await finishOf(unreadApp({ probe: { family: "WalkPlay", bandCount: 10 } }))).env.doc.getElementById("report-not-read"), null);
  assert.equal((await finishOf(unreadApp({ usb: { eqControl: "No HID interface" }, probe: { family: "WalkPlay", bandCount: 10 } }))).env.doc.getElementById("report-not-read"), null);
});

test("notReadReason on the page gives the same reason as the API puts into the issue (Why not read line)", async () => {
  const handler = require("../api/device-report.js");
  const { Readable } = require("node:stream");
  async function issueBody(report) {
    delete process.env.CONTOUR_REPORT_TOKEN;
    const req = Readable.from([Buffer.from(JSON.stringify({ report }))]);
    req.method = "POST";
    req.headers = { "x-forwarded-for": "198.19." + Math.floor(Math.random() * 250) + "." + (1 + Math.floor(Math.random() * 250)), "content-type": "application/json", origin: "https://contoureq.app" };
    let out = "";
    const res = { setHeader() {}, end(s) { out = s; res.done(); } };
    const finished = new Promise((resolve) => { res.done = resolve; });
    await handler(req, res);
    await finished;
    return JSON.parse(out).body;
  }
  const why = (body) => (body.split("\n").find((l) => l.startsWith("- **Why not read:**")) || "");
  const prefix = { unknown: "chip family unknown", buttons: "playback buttons only", nohid: "no HID interface. Next: close as not planned", noAnswer: "shape, no answer", web: "web only (" };
  const media = [{ page: "000C", usage: "0001", reports: [{ kind: "in", id: 0, bytes: 3 }] }];
  const vendorToo = media.concat([{ page: "FF00", usage: "0001", reports: [{ kind: "in", id: 1, bytes: 64 }] }]);
  const reports = [
    unreadApp(), unreadApp({ usb: { eqControl: "HID" } }), unreadApp({ usb: { eqControl: "Buttons only" } }), unreadApp({ usb: { eqControl: "No HID interface" } }),
    unreadApp({ probe: { family: "FiiO" } }), unreadApp({ probe: { family: "WalkPlay", bandCount: 3 } }),
    unreadWeb(), unreadWeb({ usb: { hid: media } }), unreadWeb({ usb: { hid: vendorToo } }), unreadWeb({ probe: { family: "KT Micro" } }),
    unreadWeb({ probe: { family: "Moondrop gen 1", notes: ["moondrop-gen1-control-pipe"] } }), unreadWeb({ probe: { family: "FiiO", bandCount: 5 } }),
    // a known DAC under test (the record, not a chip read: only the USB identity, the note, and the unplug check) - 09.12 FiiO Air Link test6 report
    unreadApp({ probe: { notes: ["chip check not run in the app"] }, top: { replug: { kept: true, sent: { bands: [{ i: 0, type: "PEAK", f: 1000, g: -12, q: 3, enabled: true }], preampDb: 0 }, after: { bands: [{ i: 0, type: "PEAK", f: 1000, g: -12, q: 3, enabled: true }], preampDb: 0, slot: 1 } } } }),
    unreadApp({ probe: { notes: ["chip check not run in the app"] } }),
  ];
  assert.equal(DeviceReport.notReadReason(reports[12]), null, "a report with an unplug check gets no not-read reason");
  assert.equal(DeviceReport.notReadReason(reports[13]), null, "a chip check the app never ran is not an unknown chip");
  for (const r of reports) {
    const page = DeviceReport.notReadReason(r);
    const line = why(await issueBody(r));
    if (!page) {
      assert.equal(line, "", JSON.stringify(r.usb) + JSON.stringify(r.probe));
    } else {
      assert.ok(line.includes(prefix[page.code]), page.code + ": " + line);
      if (page.code === "web") assert.ok(line.includes("(" + page.reason + ")"), line);
    }
  }
});

test("notReadReason nohid: only an app report of chip family none with the USB EQ control \"No HID interface\", no bands, no unplug check, a chip check that ran", () => {
  const nohid = { usb: { eqControl: "No HID interface" } };
  assert.deepEqual(DeviceReport.notReadReason(unreadApp(nohid)), { code: "nohid" });
  assert.deepEqual(DeviceReport.notReadReason(unreadApp({ ...nohid, top: { answers: { makerApp: "FiiO Control" } } })), { code: "nohid" }, "an answer does not change the reason");
  // everything else is unchanged
  assert.equal(DeviceReport.notReadReason(unreadApp({ ...nohid, probe: { bandCount: 3 } })), null, "bands: a read");
  assert.equal(DeviceReport.notReadReason(unreadApp({ ...nohid, probe: { notes: ["chip check not run in the app"] } })), null, "a chip check the app never ran");
  assert.equal(DeviceReport.notReadReason(unreadApp({ ...nohid, top: { replug: { kept: false, sent: null, after: null } } })), null, "a DAC under test");
  assert.deepEqual(DeviceReport.notReadReason(unreadApp({ ...nohid, probe: { family: "WalkPlay" } })), { code: "noAnswer" }, "a known family stays noAnswer");
  assert.deepEqual(DeviceReport.notReadReason(unreadWeb(nohid)), { code: "unknown" }, "a computer report stays unknown");
  assert.deepEqual(DeviceReport.notReadReason(unreadApp({ usb: { eqControl: "HID" } })), { code: "unknown" });
  assert.deepEqual(DeviceReport.notReadReason(unreadApp({ usb: { eqControl: "Buttons only" } })), { code: "buttons" });
  assert.equal(DeviceReport.notReadReason(unreadApp({ usb: { eqControl: "something else" } })), null);
});

test("lookup notices: once per report, the stable notice wins and never shows for a replug report, a match shows one of two notices, a failure shows nothing", async () => {
  // ---- a) a DAC Contour already supports (stable record), app report without replug
  const supported = { v: 2, src: "app", usb: { vid: "3302", pid: "44D9", name: "AFUL EMBER-01", eqControl: "HID · 64-byte reports" }, probe: { family: "none", frames: [] }, env: { phone: "Pixel 9", android: "16", sdk: 36, app: "1.9.5", channel: "release" } };
  assert.equal(WebHidProbe.findKnownDevice("3302", "44D9", "AFUL EMBER-01").status, "stable");
  const a = await finishOf(supported, { fetch: mkFetch({ match: { number: 5, state: "open", reason: null } }) });
  assert.equal(a.notice(), "Contour already supports this DAC. Update Contour from contoureq.app/install and plug the DAC in again - no report needed.");
  const install = a.env.doc.getElementById("link-install-contour");
  assert.equal(install.textContent, "Install Contour");
  assert.equal(install.href, "/install/");
  assert.equal(install.className.includes("c-btn-primary"), true);
  const link = findElementsByTag(a.env.doc.getElementById("report-notice"), "a")[0];
  assert.equal(link.href, "/install/");
  const sendAnyway = a.env.doc.getElementById("btn-submit-report");
  assert.equal(sendAnyway.textContent, "Send anyway");
  assert.equal(sendAnyway.className.includes("c-btn-secondary"), true);
  assert.ok(a.text().indexOf("Install Contour") < a.text().indexOf("Send anyway"), "Install Contour first, Send anyway under it");
  assert.equal(a.text().includes("This DAC already has a report"), false, "the supported notice wins over a lookup match");
  await a.ctrl.submitReport();
  assert.equal(a.fetch.calls.filter((c) => c.method === "POST").length, 1, "Send anyway sends as SEND does");

  // never for a report with replug (a DAC under test the owner waits for)
  const withReplug = await finishOf({ ...supported, replug: { kept: true, sent: null, after: null } });
  assert.equal(withReplug.notice(), "");
  assert.equal(withReplug.env.doc.getElementById("link-install-contour"), null);
  assert.equal(withReplug.env.doc.getElementById("btn-submit-report").textContent.includes("Send"), true);
  assert.notEqual(withReplug.env.doc.getElementById("btn-submit-report").textContent, "Send anyway");
  // not for a computer report of a supported DAC either (web probes keep their alreadySupported state)
  const web = await finishOf({ ...supported, src: "web", env: { browser: "Chrome 142" } }, { fromApp: false });
  assert.equal(web.env.doc.getElementById("link-install-contour"), null);
  // not for a DAC that is only records-only, not stable
  assert.equal(WebHidProbe.findKnownDevice("3302", "12C5", "ECHO-A").status, "records-only");
  const records = await finishOf({ ...supported, usb: { ...supported.usb, pid: "12C5", name: "ECHO-A" } });
  assert.equal(records.env.doc.getElementById("link-install-contour"), null);

  // ---- b) a report exists (open, or closed as completed)
  const open = await finishOf(unreadApp(), { fetch: mkFetch({ match: { number: 12, state: "open", reason: null } }) });
  assert.equal(open.notice(), "This DAC already has a report: #12. Yours is added to it.");
  const issueLink = findElementsByTag(open.env.doc.getElementById("report-notice"), "a")[0];
  assert.equal(issueLink.href, "https://github.com/Chronosauros/contour/issues/12");
  assert.equal(issueLink.textContent, "#12");
  assert.equal(open.env.doc.getElementById("btn-submit-report").textContent.includes("Send report"), true, "SEND stays");
  const done = await finishOf(unreadApp(), { fetch: mkFetch({ match: { number: 14, state: "closed", reason: "completed" } }) });
  assert.equal(done.notice(), "This DAC already has a report: #14. Yours is added to it.");

  // ---- c) closed as not planned
  const np = await finishOf(unreadApp(), { fetch: mkFetch({ match: { number: 13, state: "closed", reason: "not_planned" } }) });
  assert.equal(np.notice(), "This DAC was checked before and is not planned: #13. You can still send your report - it is added there.");
  assert.equal(findElementsByTag(np.env.doc.getElementById("report-notice"), "a")[0].href, "https://github.com/Chronosauros/contour/issues/13");
  // computer reports get the notices too
  const webOpen = await finishOf(unreadWeb(), { fromApp: false, fetch: mkFetch({ match: { number: 12, state: "open", reason: null } }) });
  assert.equal(webOpen.notice(), "This DAC already has a report: #12. Yours is added to it.");

  // ---- no match, a failed lookup, a malformed answer: nothing extra, SEND works
  for (const f of [mkFetch({ match: null }), mkFetch({ fail: true }), mkFetch({ match: { number: "12; drop", state: "open" } })]) {
    const none = await finishOf(unreadApp(), { fetch: f });
    assert.equal(none.notice(), "");
    await none.ctrl.submitReport();
    assert.equal(f.calls.filter((c) => c.method === "POST").length, 1);
  }

  // ---- the lookup: one GET per report, with the USB ID and the exact USB name
  const f = mkFetch();
  const one = await finishOf(unreadApp({ usb: { name: "Name & Co 100%" } }), { fetch: f });
  one.ctrl.render();
  one.ctrl.render();
  await flush();
  const gets = f.calls.filter((c) => c.method === "GET");
  assert.equal(gets.length, 1);
  assert.equal(gets[0].url, "/api/device-report/?usb=1234%3A5678&name=Name%20%26%20Co%20100%25");
  // a new report of another DAC asks again
  one.ctrl.state.report = unreadApp({ usb: { pid: "9999" } });
  one.ctrl.render();
  await flush();
  assert.equal(f.calls.filter((c) => c.method === "GET").length, 2);
});

test("the notice arrives without wiping what was typed (updated in place, not re-rendered)", async () => {
  let release;
  const gate = new Promise((resolve) => { release = resolve; });
  const slow = async (url, init) => {
    if (!init || init.method === "GET") { await gate; return { ok: true, status: 200, json: async () => ({ match: { number: 12, state: "open", reason: null } }) }; }
    return { ok: true, status: 200, json: async () => ({ test: true, title: "t", body: "b" }) };
  };
  const env = createMockEnv({});
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, navigator: env.nav, probeApi: WebHidProbe, fetch: slow });
  ctrl.state.report = unreadWeb();
  ctrl.state.phase = "finish";
  ctrl.render();
  const input = env.doc.getElementById("in-answer-model");
  input.value = "typed";
  await input.trigger("input");
  assert.equal(env.doc.getElementById("report-notice").textContent, "");
  release();
  await flush();
  assert.equal(env.doc.getElementById("report-notice").textContent, "This DAC already has a report: #12. Yours is added to it.");
  assert.equal(env.doc.getElementById("in-answer-model"), input, "same input node");
  assert.equal(ctrl.state.answerModel, "typed");
});

test("the private contact field has the approved texts", async () => {
  const { env } = await finishOf(unreadWeb(), { fromApp: false });
  const F = DeviceReport.I18N.en.states.finish;
  assert.equal(F.contactLabel, "Where can the developer ask you about this DAC? (optional)");
  assert.equal(F.contactBadge, "Private");
  assert.equal(F.contactPlaceholder, "Email or Discord handle");
  assert.equal(F.contactHint, "Never posted in the public issue. Replies about your DAC and test builds are e-mailed here. Stored in the private repository Chronosauros/contour-dev and deleted once the DAC is added or when you ask (privacy@contoureq.app).");
  const contact = env.doc.getElementById("in-contact");
  assert.equal(contact.placeholder, "Email or Discord handle");
  assert.ok(env.card.textContent.includes("Where can the developer ask you about this DAC? (optional)Private"));
  assert.ok(env.card.textContent.includes(F.contactHint));
  const badge = findElementsByTag(env.card, "span").find((s) => s.textContent === "Private");
  assert.equal(badge.className, "field-badge priv", "the private styling stays");
});

test("upload=1 reads a sanitized app file, previews and submits the complete replay only on request", async () => {
  let posted;
  const env = createMockEnv({ hasHid: false, fetch: async (_url, init) => {
    if (init.body) posted = JSON.parse(init.body);
    return { ok: true, status: 200, json: async () => ({ test: true, title: "Report", body: "ok" }) };
  } });
  env.win.location.search = "?upload=1";
  env.win.FileReader = class {
    readAsText(file) { this.result = file.text; this.onload(); }
  };
  const ctrl = DeviceReport.createController({ window: env.win, document: env.doc, probeApi: WebHidProbe, fetch: env.fetch });
  await ctrl.start();
  assert.equal(ctrl.state.phase, "upload");
  async function load(text, size = text.length) {
    const input = env.doc.getElementById("in-report-file");
    input.files = [{ name: "contour-report-1234-5678.json", size, text }];
    await input.trigger("change");
  }
  const frames = Array.from({ length: 120 }, (_, gapMs) =>
    ({ op: "READ", mode: "READ_ONLY", dir: "RX", rx: "AB".repeat(64), gapMs }));
  const replay = { format: "contour-replay-v1", frames };
  const file = unreadApp({ top: { replay, contact: "hidden", credit: "hidden", profiles: ["hidden"] } });
  for (const bad of ["{", "{}", JSON.stringify({ ...file, replay: { ...replay, frames: [{}] } })]) {
    await load(bad);
    assert.equal(ctrl.state.phase, "incomplete");
  }
  await load(JSON.stringify(file), 256 * 1024 + 1);
  assert.equal(ctrl.state.phase, "incomplete");
  await load(JSON.stringify({ ...file, replay: { ...replay,
    frames: frames.map(f => ({ ...f, mac: "hidden", serial: "hidden", extra: "</details>" })) } }));
  assert.equal(ctrl.state.phase, "finish");
  assert.equal(ctrl.state.fromApp, true);
  assert.deepEqual(ctrl.state.report.replay, replay);
  assert.equal(posted, undefined);
  await ctrl.submitReport();
  assert.deepEqual(posted.report.replay, replay);
  assert.ok(!JSON.stringify(posted).includes("hidden"));
});

test("browser waits for the device catalog before opening the picker", async () => {
  const calls = [];
  let respond;
  const env = createMockEnv({ hid: { requestDevice: async () => { calls.push("picker"); return []; } } });
  const api = { ...WebHidProbe, KNOWN_DEVICES: [], setKnownDevices(list) {
    calls.push("loaded");
    this.KNOWN_DEVICES = list;
  } };
  const ctrl = DeviceReport.createController({
    window: env.win, navigator: env.nav, probeApi: api, autoStart: true,
    fetch: url => new Promise(resolve => { calls.push(url); respond = resolve; })
  });
  const scan = ctrl.checkDac();
  await Promise.resolve();
  assert.deepEqual(calls, ["/shared/known-devices.json"]);
  respond({ ok: true, json: async () => WebHidProbe.KNOWN_DEVICES });
  await Promise.all([ctrl.ready, scan]);
  assert.deepEqual(calls, ["/shared/known-devices.json", "loaded", "picker"]);
  assert.deepEqual(api.KNOWN_DEVICES, WebHidProbe.KNOWN_DEVICES);
});

test("catalog errors block probing and leave file upload available", async () => {
  for (const fetch of [async () => { throw Error("offline"); }, async () => ({ ok: false }),
    async () => ({ ok: true, json: async () => [] })]) {
    let pick = false;
    const env = createMockEnv({ hid: { requestDevice: async () => { pick = true; return []; } } });
    const ctrl = DeviceReport.createController({
      window: env.win, navigator: env.nav, probeApi: { ...WebHidProbe, KNOWN_DEVICES: [] }, fetch, autoStart: true
    });
    await ctrl.ready;
    await ctrl.checkDac();
    assert.equal(pick, false);
    assert.match(ctrl.state.idleNotice, /Reload/);
    env.win.location.search = "?upload=1";
    await ctrl.start();
    assert.equal(ctrl.state.phase, "upload");
  }
});

test("an app handoff waits for the browser catalog and shows the supported notice", async () => {
  const report = unreadApp({ usb: { vid: "3302", pid: "44D9", name: "AFUL EMBER-01" } });
  const env = createMockEnv({ hash: await WebHidProbe.encodeFragmentV2(report) });
  vm.runInNewContext(fs.readFileSync(path.join(__dirname, "webhid-probe.js"), "utf8"), {
    window: env.win, DecompressionStream, TextDecoder, atob, Uint8Array
  });
  let respond;
  const ctrl = DeviceReport.createController({
    window: env.win, autoStart: true, fetch: url => url === "/shared/known-devices.json"
      ? new Promise(resolve => { respond = resolve; })
      : Promise.resolve({ ok: true, json: async () => ({}) })
  });
  assert.equal(env.win.WebHidProbe.KNOWN_DEVICES.length, 0);
  assert.equal(ctrl.state.report, null);
  respond({ ok: true, json: async () => JSON.parse(fs.readFileSync(path.join(__dirname, "known-devices.json"))) });
  await ctrl.ready;
  assert.equal(ctrl.state.phase, "finish");
  assert.match(env.doc.getElementById("report-notice").textContent, /already supports/);
});
