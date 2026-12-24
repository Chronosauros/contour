/*
  contoureq.app/add/ (English only, owner 30.11.2026: no Chinese DAC Adder): WebHID hardware scan, optional safe write verification,
  and app handoff (#v=2&d=... and legacy #v=1&d=...) controller for Contour.

  Security contract:
  - Every string from USB descriptors, URL fragments, user inputs, or network responses is placed into the DOM
    exclusively through document.createElement / createElementNS and textContent / createTextNode.
  - External links from API responses are accepted only when matching https://github.com/Chronosauros/...
  - Personal contact never enters the URL fragment or the public report object; it is sent only in the POST body
    for isolated storage in Chronosauros/contour-dev.
*/
(function (root, factory) {
  "use strict";
  var mod = factory();
  if (typeof module === "object" && module && module.exports) {
    module.exports = mod;
  }
  if (root) {
    root.ContourDeviceReport = mod;
    if (root.document && root.document.getElementById && root.document.getElementById("add-card")) {
      // The script is the last element of the page, so the card exists: a slow deferred script does not hold the first screen back.
      mod.createController({ window: root, document: root.document, autoStart: true });
    }
  }
})(typeof window !== "undefined" ? window : typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  var API_ENDPOINT = "/api/device-report/";
  var SEND_TIMEOUT_MS = 60000;   // a stalled connection must give the buttons back; a repeated report is recognised by the API
  var SVG_NS = "http://www.w3.org/2000/svg";
  var SAFE_GITHUB_URL_RE = /^https:\/\/github\.com\/Chronosauros\/[A-Za-z0-9_.-]+\/[A-Za-z0-9_./#-]+$/;
  var SAFE_SLUG_RE = /^[a-z0-9][a-z0-9-]{0,63}$/;

  /* ============================================================================================================ */
  /* UI strings (English only)                                                                                    */
  /* ============================================================================================================ */

  var SLOT_CHANGED = "The active EQ slot changed";
  var I18N = {
    en: {
      hero: {
        eyebrow: "Add a DAC",
        eyebrowDiagnostic: "USB DAC Diagnostic",
        webHead: "Add your DAC to Contour",
        webSub: "Plug in your USB DAC. Contour reads its EQ safely — nothing is changed without asking.",
        appHead: "Review and send this report",
        appHeadSave: "Save and send your report",
        appSub: "This hardware scan came from Contour on your phone, with no personal contact info. Check it and send.",
        appBannerBadge: "FROM CONTOUR APP",
        appBannerText: "Received hardware scan from Contour, with no personal contact details."
      },
      theme: {
        toLight: "Light mode",
        toDark: "Dark mode",
        ariaToLight: "Switch to light theme",
        ariaToDark: "Switch to dark theme"
      },
      buttons: {
        checkDac: "Check DAC",
        checkAnotherDac: "Check another DAC",
        checking: "Checking…",
        showTechDetails: "Technical details",
        hideTechDetails: "Technical details",
        copyJson: "Copy raw JSON",
        copiedJson: "Copied JSON ✓",
        copyFailed: "Copy failed. The text is selected.",
        restoreOriginalEq: "Restore original EQ",
        restoringEq: "Restoring original EQ…",
        replugNow: "Replug now",
        skipReplug: "Skip replug",
        checkWriteSafely: "Run safe write test",
        continueToSend: "Continue to send report",
        sendReadOnlyReport: "Send read-only report",
        sendVerifiedReport: "Send verified report",
        sendReport: "Send report",
        sending: "Sending…",
        backToScan: "Back to scan",
        openDevicePage: "Open {name} setup guide",
        openDevicesList: "Supported devices",
        downloadContourApk: "Install Contour on Android",
        sendAnyway: "Send report anyway (if this DAC has PEQ)"
      },
      pills: {
        ready: "READY",
        reading: "READING",
        readOk: "READ OK",
        captured: "CAPTURED",
        supported: "SUPPORTED",
        testing: "TESTING",
        replug: "REPLUG",
        verified: "VERIFIED",
        sent: "SENT",
        noUsb: "NO WEBHID",
        blocked: "SKIPPED",
        error: "ERROR"
      },
      rows: {
        name: "Name",
        maker: "Maker",
        usbId: "USB ID",
        usbName: "USB Name",
        eq: "EQ Control",
        family: "Chip Family",
        firmware: "Firmware",
        bands: "EQ Bands",
        bandsRead: "Bands Read",
        preamp: "Preamp",
        slot: "Active Slot",
        writeTest: "Write Test",
        hid: "HID Descriptor",
        privacy: "Privacy",
        privacyValue: "No serial number · No personal profiles",
        phone: "Phone",
        contour: "Contour",
        browser: "Browser"
      },
      filterTypes: {
        PEAK: "Peak",
        LOW_SHELF: "Low shelf",
        HIGH_SHELF: "High shelf",
        LOW_PASS: "Low pass",
        HIGH_PASS: "High pass",
        BAND_PASS: "Band pass",
        ALL_PASS: "All pass"
      },
      states: {
        idle: {
          head: "Add your DAC to Contour",
          catalogError: "Could not load the supported device list. Reload the page before scanning.",
          desktopLine: "Plug in your USB DAC and press Check DAC. Works in Chrome and Edge — read-only by default.",
          graphOverlay: "Waiting for USB DAC · Chrome or Edge",
          footNote: "Read-only by default · No serial number · No account required",
          phoneEndNote: "On a phone, open Contour instead — it reads your DAC directly over USB.",
          phoneLinkText: "Install Contour for Android",
          phoneLinkHref: "/install/",
          noneChosen: "No DAC selected."
        },
        reading: {
          head: "Reading {name}…",
          headGeneric: "Reading DAC…",
          sub: "Inspecting USB and HID descriptors, chip family, and current EQ bands.",
          verdictTitle: "Safe read-only scan in progress",
          verdictDesc: "Sending read-only queries only. Zero write commands sent.",
          steps: {
            device: "Read USB device & HID report descriptors",
            family: "Identify chip protocol family",
            bandsAndPreamp: "Read active slot, EQ bands, and preamp",
            backupNote: "Capture snapshot so your EQ stays safe"
          }
        },
        read: {
          subKnown: "Good news — Contour already understands {family} and read your live EQ.",
          bandsActive: "{active} active / {total}",
          bandsCount: "{count} bands",
          preampNone: "None",
          step2Title: "Optional Step 2 · Safe write test (30 sec)",
          step2Desc: "Helps unlock write support faster. Saves a copy of your EQ first, writes a -1 dB cut at 1000 Hz (PEAK, Q 1.0) over band 0, checks read-back, then restores your exact original EQ. If band 0 held a deeper cut, the sound is a little louder until the restore, so keep the volume moderate.",
          step2ConsentLabel: "I understand and agree: temporarily write PEAK -1 dB @ 1000 Hz (Q 1.0) to band 0, check read-back, and restore my original EQ backup. I do this at my own risk and, as far as the law allows, the developer is not liable for any damage.",
          step2ConsentRequired: "Please tick the confirmation box first to run the safe write test.",
          fiioSwitchUser1Title: "Switch to USER1 to run the write test",
          fiioSwitchUser1Desc: "Your FiiO DAC is currently on a factory or bypass preset. Switch it to USER1 and press Check DAC again to test writing, or send this read-only report right away.",
          moondropGen1ReadOnlyTitle: "Safe write test unavailable over WebHID",
          moondropGen1ReadOnlyDesc: "Moondrop first-generation cables do not support safe read-back write testing in desktop WebHID. Send this read-only report as is.",
          writeUnavailableTitle: "Safe write test skipped for this state",
          writeUnavailableDesc: "Write verification is disabled ({reason}). You can send this read-only report right away.",
          blockedReasons: {
            "factory-slot": "active slot is a factory preset",
            "bypass-slot": "EQ is currently bypassed or off",
            "incomplete-backup": "current EQ backup is incomplete",
            "unrestorable-backup": "band 0 cannot be restored byte-for-byte",
            "not-restorable": "write test not supported over WebHID for this chip",
            "kt-other-register-layout": "this KT chip keeps its bands in other registers",
            "kt-bands-not-plausible": "the five bands read do not look like bands at the registers the test writes",
            "no-family": "unrecognised chip protocol",
            "no-answer": "device did not answer read commands",
            "blocked-device": "protected by hardware safety gate",
            "already-supported": "already supported by Contour",
            "error": "read error"
          }
        },
        verifying: {
          title: "Running safe write verification…",
          steps: [
            "Backup current EQ snapshot",
            "Write PEAK -1 dB @ 1000 Hz (Q 1.0) to band 0",
            "Read back & compare coefficients",
            "Check persistence after replug (optional)",
            "Restore original EQ & verify read-back"
          ],
          restoreHint: "You can write your original EQ backup back immediately at any time.",
          restoreDone: "Original EQ restored and confirmed by read-back.",
          restoreFailed: "Could not confirm full EQ restore yet. Press Restore original EQ to try again."
        },
        replug: {
          title: "Unplug and plug this DAC back in",
          desc: "Unplug this DAC, plug it back in, and press Replug now to check whether EQ settings survive power off — or press Skip replug to restore your original EQ right away.",
          wrongDevice: "The selected device does not match the DAC being tested. Plug the same DAC back in, or press Skip replug.",
          slotChanged: SLOT_CHANGED + " after replugging. Automatic write-back stopped for safety — please check your DAC's active slot."
        },
        verified: {
          title: "Write verified · Original EQ restored",
          descPersisted: "Read-back matched and survived a USB replug. Your original EQ is back on the DAC.",
          descNotPersisted: "Read-back matched (volatile across power-off by default during RAM test). Your original EQ is back on the DAC.",
          descSkippedReplug: "Read-back matched, replug check skipped. Your original EQ is back on the DAC.",
          partialTitle: "Write test finished with a mismatch",
          readbackMismatchDesc: "Read-back after the test write did not match as expected, and restore was attempted. Sending this report helps us inspect the protocol.",
          restoreMismatchDesc: "Restore read-back did not confirm an exact match. Press Restore original EQ to retry, and send this report so we can investigate."
        },
        finish: {
          rejectedTitle: "Contour can't add this DAC",
          rejectedPrompt: "Found an app that changes its EQ? Write its name in the issue:",
          eyebrow: "Ready to send",
          eyebrowVerified: "Verified · Ready to send",
          subKnownReadOnly: "{family} · {bandCount} bands read · Read-only scan",
          subKnownVerified: "{family} · {bandCount} bands read · Safe write verified",
          subUnknown: "{vid}:{pid} · {eqControl}",
          unplugTitle: "Unplug check: {result}",
          unplugKept: "EQ stayed after unplugging",
          unplugLost: "EQ lost after unplugging",
          unplugUnknown: "EQ state unknown after unplugging",
          unplugSent: "sent: {what}",
          unplugSentNone: "sent: not kept",
          unplugAfter: "after: {what}",
          unplugAfterNone: "after: not read",
          unplugBand: "{count} band",
          unplugBands: "{count} bands",
          unplugPreamp: "preamp {db} dB",
          unplugSlot: "slot {slot}",
          creditLabel: "Name on the supported devices list (optional)",
          creditBadge: "Optional · Public",
          creditPlaceholder: "e.g. Alex or handle (optional)",
          creditHint: "Sending posts a public issue on GitHub (Chronosauros/contour). Your name appears only if you type one.",
          contactLabel: "Where can the developer ask you about this DAC? (optional)",
          contactBadge: "Private",
          contactPlaceholder: "Email or Discord handle",
          contactHint: "Never posted in the public issue. Replies about your DAC and test builds are e-mailed here. Stored in the private repository Chronosauros/contour-dev and deleted once the DAC is added or when you ask (privacy@contoureq.app).",
          answerModelLabel: "Model name",
          answerModelBadge: "Optional · Public",
          answerModelPlaceholder: "e.g. JCally JM6 Pro, as on the box",
          answerMakerLabel: "Maker app or website with EQ",
          answerMakerBadge: "Optional · Public",
          answerMakerPlaceholder: "e.g. FiiO Control, a web EQ page, or none",
          answerRowModel: "Model",
          answerRowMaker: "Maker app with EQ",
          answerRowTone: "Tone check",
          answerToneQuieter: "{hz} Hz quieter",
          answerToneNone: "No difference",
          notRead: {
            unknownWeb: "Contour does not know this DAC's chip yet. If the maker has an app or website with EQ for it, name it above - that is how a new chip gets added.",
            unknownApp: "Contour does not know this DAC's chip yet.",
            buttons: "This DAC has only playback buttons and no EQ that Contour can reach, so it cannot be added.",
            nohid: "This DAC shows no HID interface, so Contour has no way to reach an EQ in it yet.",
            noAnswer: "The DAC did not answer. Plug headphones into it, close other audio apps, unplug and plug it back in, then send the report again.",
            web: "A computer browser reaches less of this DAC than Contour on Android. If you have an Android phone, send the report from Contour."
          },
          noticeSupportedLead: "Contour already supports this DAC.",
          noticeSupportedBefore: " Update Contour from ",
          noticeSupportedLinkText: "contoureq.app/install",
          noticeSupportedAfter: " and plug the DAC in again - no report needed.",
          noticeInstall: "Install Contour",
          noticeSendAnyway: "Send anyway",
          noticeReportedBefore: "This DAC already has a report: ",
          noticeReportedAfter: ". Yours is added to it.",
          noticeNotPlannedBefore: "This DAC was checked before and is not planned: ",
          noticeNotPlannedAfter: ". You can still send your report - it is added there."
        },
        sent: {
          head: "Sent. Thank you!",
          subVerified: "Your full EQ scan and safe write verification give us nearly everything needed to add support.",
          subReadOnly: "Your USB profile and chip scan are logged. You can follow progress on GitHub.",
          yourReport: "Your public report:",
          duplicate: "This DAC was already reported — your scan was added to it:",
          replies: "Progress and test builds are posted there.",
          contactSavedTrueTitle: "Private contact saved separately",
          contactSavedTrueDesc: "Stored only in the isolated private repository Chronosauros/contour-dev — never shown publicly. Deleted after release or whenever you ask.",
          contactSavedFalseTitle: "No private contact stored",
          contactSavedFalseDesc: "No private contact was saved. Follow the GitHub issue above for updates.",
          contactSavedFalseWithContactTitle: "Public report sent, but private contact could not be saved",
          contactSavedFalseWithContactDesc: "Your hardware report is live on GitHub, but saving your private contact failed this time. To get test builds, email chronosaur@soundblooms.com with the issue link above.",
          contactSavedFalseNoContactTitle: "Public report sent (no private contact attached)",
          contactSavedFalseNoContactDesc: "You left the private contact field empty. Follow the GitHub issue above for updates.",
          testMode: "Test mode: nothing was sent to GitHub.",
          testModeTitleLabel: "Preview title:",
          testModeContactNote: "In test mode, private contact details are previewed locally and not stored anywhere.",
          contactBefore: "Want to test a build for your DAC? Write to ",
          contactAfter: "."
        },
        alreadySupported: {
          head: "Contour already supports {name}",
          desc: "Good news — Contour supports this DAC out of the box, so there is no need to send a report.",
          statusValue: "Supported",
          devicePageLinkText: "Open {name} page",
          devicePageHrefTemplate: "/devices/{slug}/",
          listHref: "/install/"
        },
        plainAdapter: {
          head: "No hardware PEQ interface detected",
          sub: "Standard USB audio adapter (media buttons only, no hardware PEQ chip).",
          desc: "This adapter exposes only playback buttons (volume / play-pause Consumer HID) without a programmable hardware PEQ interface. Contour supports USB DACs with built-in hardware PEQ."
        },
        unknownChip: {
          head: "USB & HID descriptors captured",
          sub: "Hardware profile captured. This chip family is new to Contour — sending this report helps us investigate.",
          desc: "Contour does not recognise this DAC's PEQ protocol yet, so no write test is run. Send this descriptor report to help us evaluate support.",
          familyValue: "New to Contour"
        },
        noAnswer: {
          head: "No reply over WebHID",
          descFamily: "This DAC matches the {family} descriptor shape, but did not reply in desktop WebHID. You can still send the captured descriptor report.",
          descMoondropGen1: "This device uses the Moondrop first-generation chip family, which answers only on the USB control pipe (GET_REPORT) — a path desktop WebHID does not expose. Open Contour on an Android phone to scan it, or send this descriptor report now.",
          descTroubleshooting: "Tip: close vendor audio apps that may hold the HID interface; on Linux, Chrome and Edge need udev permissions for hidraw. Retry or send the current report."
        },
        noWebHid: {
          head: "Use Chrome or Edge on a computer, or Contour on Android",
          desc: "This browser does not support WebHID (Safari, Firefox, and mobile browsers cannot talk to USB DACs directly). Open this page in Chrome or Edge on a computer, or install Contour on Android and plug your DAC in — it shows NEW DAC and prepares this report for you.",
          apkLinkText: "Install Contour on Android",
          apkHref: "/install/"
        },
        errors: {
          incomplete: "This report link looks incomplete. Please open it again from Contour.",
          wrongFile: "This is not a Contour report file. Choose the .json file saved from the share menu.",
          blockedDfuTitle: "DFU firmware interface detected — probe skipped",
          blockedDfuDesc: "This device exposes a USB DFU firmware update interface (class 0xFE). For hardware safety, Contour sends zero probe commands to DFU devices.",
          blockedBtTitle: "Shared Bluetooth VID (0x0A12) — probe skipped",
          blockedBtDesc: "USB VID 0x0A12 is shared across many Bluetooth audio chips. For safety, Contour skips active probing on unlisted 0x0A12 devices; you can still send basic USB details.",
          incompleteBandsTitle: "Could not read all EQ bands",
          incompleteBandsDesc: "The DAC did not return a complete EQ band list, so safe write verification is disabled. You can still send the captured report.",
          timeoutTitle: "Device timed out",
          timeoutDesc: "The DAC did not reply in time. Make sure headphones are plugged into the dongle (some DACs wake USB only with headphones connected), close other audio apps, and try again.",
          genericError: "Could not finish reading this DAC. Replug it and try again."
        },
        networkErrors: {
          sendFailed: "Could not send right now. Please try again in a minute.",
          rateLimited: "Too many reports sent recently (HTTP 429). Please wait an hour and try again.",
          badCredit: "The display name contains unsupported characters or a link. Please edit it and retry.",
          payloadTooLarge: "This report exceeds the size limit (HTTP 413). Refresh the page and scan again.",
          timedOut: "Sending took too long. Check your connection and try again.",
          offline: "Network request failed. Check your connection, or open Technical details to copy the raw JSON.",
          duplicateFound: "This DAC was already reported — your scan was added to it:"
        }
      }
    }
  };

  /* ============================================================================================================ */
  /* Pure helpers (exported for unit tests)                                                                       */
  /* ============================================================================================================ */

  function fmt(template, vars) {
    var s = String(template == null ? "" : template);
    if (!vars) return s;
    return s.replace(/\{([A-Za-z0-9_]+)\}/g, function (m, k) {
      return Object.prototype.hasOwnProperty.call(vars, k) && vars[k] !== undefined && vars[k] !== null
        ? String(vars[k])
        : m;
    });
  }

  function isSafeGithubUrl(url) {
    if (typeof url !== "string" || url.length > 240) return false;
    if (url.indexOf("..") >= 0 || url.indexOf("@") >= 0 || url.indexOf("\\") >= 0) return false;
    if (/[\s<>"'`\u0000-\u001F\u007F]/.test(url)) return false;
    return SAFE_GITHUB_URL_RE.test(url);
  }

  /** The unplug check of an app report as the Summary line of the GitHub issue words it: { kept, title, text } (plain text, no markdown). */
  function formatReplugSummary(replug) {
    var F = I18N.en.states.finish;
    function side(sd) {
      var parts = [fmt(sd.bands.length === 1 ? F.unplugBand : F.unplugBands, { count: sd.bands.length })];
      if (typeof sd.preampDb === "number") parts.push(fmt(F.unplugPreamp, { db: (sd.preampDb > 0 ? "+" : "") + sd.preampDb }));
      if (typeof sd.slot === "number") parts.push(fmt(F.unplugSlot, { slot: sd.slot }));
      return parts.join(", ");
    }
    var out = [
      replug.sent ? fmt(F.unplugSent, { what: side(replug.sent) }) : F.unplugSentNone,
      replug.after ? fmt(F.unplugAfter, { what: side(replug.after) }) : F.unplugAfterNone
    ];
    if (replug.note) out.push(replug.note);
    var result = !replug.after ? F.unplugUnknown : replug.kept ? F.unplugKept : F.unplugLost;
    return { kept: replug.kept === true, title: fmt(F.unplugTitle, { result: result }), text: out.join(" · ") };
  }

  /**
   * Why a report has no EQ read (no bands), or null when it has bands or no reason applies. Twin of notReadReason in docs/api/device-report.js (same rules):
   * { code: "unknown" } chip family none and an HID control; { code: "buttons" } playback buttons only ("Buttons only" from the app, or all Consumer-page short
   * reports of a computer); { code: "noAnswer" } an app report of a known family; { code: "web", reason } a computer report of a known family;
   * { code: "nohid" } an app report of chip family none whose USB EQ control is "No HID interface" (owner's decision 09.12.2026: every Contour DAC changes its EQ
   * over an HID interface, so such a DAC cannot be added unless its maker adds EQ in a firmware update).
   */
  function notReadReason(r) {
    var p = r && r.probe;
    if (!p) return null;
    var bands = Array.isArray(p.bands) && p.bands.length > 0;
    if (bands || (typeof p.bandCount === "number" && p.bandCount > 0)) return null;
    // a DAC under test sends its unplug check, not a chip read; and a chip check the app never ran is not an unknown chip
    if (r.replug) return null;
    if (Array.isArray(p.notes) && p.notes.indexOf("chip check not run in the app") >= 0) return null;
    var eq = r.usb && r.usb.eqControl;
    if (eq === "Buttons only") return { code: "buttons" };
    if (r.src === "web") {
      if (p.family === "none") return isButtonsOnlyHid(r.usb && r.usb.hid) ? { code: "buttons" } : { code: "unknown" };
      var pipe = p.family === "Moondrop gen 1" || (Array.isArray(p.notes) && p.notes.indexOf("moondrop-gen1-control-pipe") >= 0);
      return { code: "web", reason: pipe ? "Moondrop first-generation chip, control pipe only" : "no answer over WebHID" };
    }
    if (p.family === "none") {
      if (eq === "No HID interface") return { code: "nohid" };
      return typeof eq === "string" && eq.indexOf("HID") === 0 ? { code: "unknown" } : null;
    }
    return { code: "noAnswer" };
  }

  function isButtonsOnlyHid(hid) {
    if (!Array.isArray(hid) || !hid.length) return false;
    return hid.every(function (c) {
      return c && typeof c === "object" && c.page === "000C" && Array.isArray(c.reports) && c.reports.every(function (rep) {
        return rep.bytes < 16 && (!Array.isArray(rep.pages) || rep.pages.every(function (pg) { return pg === "000C"; }));
      });
    });
  }

  /** The tester-facing sentence for a not-read report, or "" (the answer inputs exist only on a computer report). */
  function notReadText(r) {
    var why = notReadReason(r);
    if (!why) return "";
    var N = I18N.en.states.finish.notRead;
    if (why.code === "unknown") return r.src === "web" ? N.unknownWeb : N.unknownApp;
    return N[why.code] || "";
  }

  /** The one lookup notice of the finish screen: { kind: "supported" } | { kind: "reported"|"notPlanned", number } | null. See the spec of 2026-12-09, part 2. */
  function chooseNotice(r, fromApp, lookupMatch, probeApi) {
    if (!r || !r.usb) return null;
    if (fromApp && r.src === "app" && !("replug" in r) && probeApi && typeof probeApi.findKnownDevice === "function") {
      var known = probeApi.findKnownDevice(r.usb.vid, r.usb.pid, r.usb.name);
      if (known && known.status === "stable") return { kind: "supported" };
    }
    if (lookupMatch && Number.isInteger(lookupMatch.number) && lookupMatch.number > 0) {
      if (lookupMatch.state === "closed" && lookupMatch.reason === "not_planned") return { kind: "notPlanned", number: lookupMatch.number };
      return { kind: "reported", number: lookupMatch.number };
    }
    return null;
  }

  function safeDeviceHref(slug) {
    var s = typeof slug === "string" ? slug.trim() : "";
    if (!SAFE_SLUG_RE.test(s)) return "/install/";
    return fmt(I18N.en.states.alreadySupported.devicePageHrefTemplate, { slug: s });
  }

  function safeInternalOrMailHref(href) {
    if (typeof href !== "string") return "#";
    if (/^\/[A-Za-z0-9_./#-]*$/.test(href) && href.indexOf("//") !== 0 && href.indexOf("..") < 0) return href;
    if (href === "mailto:chronosaur@soundblooms.com" || href === "mailto:privacy@contoureq.app") return href;
    if (isSafeGithubUrl(href)) return href;
    return "#";
  }

  function formatSlotText(slot) {
    if (slot === null || slot === undefined) return "";
    if (typeof slot === "number" && isFinite(slot)) return String(slot);
    if (typeof slot === "object" && !Array.isArray(slot)) {
      var hasIdx = typeof slot.index === "number" && isFinite(slot.index);
      var lbl = typeof slot.label === "string" ? slot.label.trim() : "";
      if (lbl && hasIdx) return lbl + " (" + slot.index + ")";
      if (lbl) return lbl;
      if (hasIdx) return String(slot.index);
    }
    return "";
  }

  function formatSlotChipLabel(slot) {
    if (slot === null || slot === undefined) return "";
    if (typeof slot === "number" && isFinite(slot)) return "Slot " + slot;
    if (typeof slot === "object" && !Array.isArray(slot)) {
      if (typeof slot.label === "string" && slot.label.trim()) return slot.label.trim();
      if (typeof slot.index === "number" && isFinite(slot.index)) return "Slot " + slot.index;
    }
    return "";
  }

  function formatHidSummary(hidList) {
    if (!Array.isArray(hidList) || !hidList.length) return "";
    var parts = [];
    for (var i = 0; i < hidList.length && i < 4; i++) {
      var item = hidList[i];
      if (!item || typeof item !== "object") continue;
      if (typeof item.page === "string" && typeof item.usage === "string") {
        var repCount = Array.isArray(item.reports) ? item.reports.length : 0;
        parts.push("0x" + item.page + ":0x" + item.usage + " (" + repCount + ")");
      } else if (typeof item.i === "number" && typeof item.desc === "string") {
        var byteCount = item.desc.trim() ? item.desc.trim().split(/\s+/).length : 0;
        parts.push("IF " + item.i + " (" + byteCount + " B)");
      }
    }
    return parts.join(", ");
  }

  function familyDisplayName(family) {
    var map = {
      walkplay: "WalkPlay",
      ktmicro: "KT Micro",
      fiio: "FiiO",
      moondrop: "Moondrop",
      "moondrop-gen1": "Moondrop gen 1",
      "synaptics-cape": "Synaptics CAPE"
    };
    var k = String(family || "");
    return map[k.toLowerCase()] || k;
  }

  function collectSiblingDevices(pickedDevices, allGrantedDevices) {
    // Only the chooser groups interfaces of one physical device. Prior grants may be identical DACs.
    return Array.isArray(pickedDevices) ? pickedDevices.filter(Boolean) : (pickedDevices ? [pickedDevices] : []);
  }

  function classifyProbeState(probeResult) {
    if (!probeResult || typeof probeResult !== "object") {
      return { phase: "error", step2Mode: "none", blockedReason: "error" };
    }
    var outcome = probeResult.outcome;
    if (outcome === "alreadySupported") return { phase: "alreadySupported", step2Mode: "none", blockedReason: "already-supported" };
    if (outcome === "blocked") return { phase: "blocked", step2Mode: "none", blockedReason: probeResult.reason || "blocked-device" };
    if (outcome === "plainAdapter") return { phase: "plainAdapter", step2Mode: "none", blockedReason: "no-family" };
    if (outcome === "unknownChip") return { phase: "unknownChip", step2Mode: "none", blockedReason: "no-family" };
    if (outcome === "noAnswer") {
      var notes = (probeResult.probe && Array.isArray(probeResult.probe.notes)) ? probeResult.probe.notes : [];
      var isGen1Pipe = notes.indexOf("moondrop-gen1-control-pipe") >= 0;
      return { phase: "noAnswer", step2Mode: "none", blockedReason: "no-answer", moondropGen1Pipe: isGen1Pipe };
    }
    if (outcome === "ok") {
      var fam = familyDisplayName((probeResult.probe && probeResult.probe.family) || probeResult.family);
      if (fam === "WalkPlay" || fam === "Moondrop" || (probeResult.gate && probeResult.gate.key === "walkplay")) {
        return { phase: "read", step2Mode: "unavailable", blockedReason: "not-restorable" };
      }
      if (probeResult.canVerifyWrite === true) {
        return { phase: "read", step2Mode: "ready", blockedReason: null };
      }
      var reason = probeResult.verifyBlockedReason || "unavailable";
      if (fam === "FiiO" && (reason === "factory-slot" || reason === "bypass-slot")) {
        return { phase: "read", step2Mode: "fiio-switch-user1", blockedReason: reason };
      }
      if (fam === "Synaptics CAPE") {
        // the chip answered but not with an EQ (an error to every EQ read): the page must not say that it read one
        var hasBands = Boolean(probeResult.probe && Array.isArray(probeResult.probe.bands) && probeResult.probe.bands.length);
        return { phase: hasBands ? "read" : "unknownChip", step2Mode: hasBands ? "unavailable" : "none", blockedReason: reason };
      }
      if (fam === "Moondrop gen 1" || reason === "not-restorable") {
        return { phase: "read", step2Mode: "moondrop-gen1-readonly", blockedReason: reason };
      }
      if (reason === "incomplete-backup") {
        return { phase: "read", step2Mode: "incomplete-bands", blockedReason: reason };
      }
      return { phase: "read", step2Mode: "unavailable", blockedReason: reason };
    }
    return { phase: "error", step2Mode: "none", blockedReason: probeResult.reason || "error" };
  }

  /* ============================================================================================================ */
  /* Real RBJ Biquad Magnitude Response (20 Hz to 20 kHz, matches prototype.html & Contour ResponseGraph.kt)      */
  /* ============================================================================================================ */

  function bandResponseDb(band, freq) {
    if (!band || band.enabled === false) return 0;
    var f0 = Number(band.f);
    if (!(f0 > 0) || !(freq > 0)) return 0;
    var fs = 96000;
    var w0 = (2 * Math.PI * f0) / fs;
    var cosw = Math.cos(w0);
    var sinw = Math.sin(w0);
    var g = Number(band.g) || 0;
    var A = Math.pow(10, g / 40);
    var Q = Math.max(0.1, Number(band.q) || 0.71);
    var alpha = sinw / (2 * Q);
    var b0, b1, b2, a0, a1, a2;
    var type = String(band.type || "PEAK").toUpperCase();

    if (type === "LOW_SHELF" || type === "LS" || type === "LSQ") {
      var twoSqrtAAlphaL = 2 * Math.sqrt(A) * alpha;
      b0 = A * ((A + 1) - (A - 1) * cosw + twoSqrtAAlphaL);
      b1 = 2 * A * ((A - 1) - (A + 1) * cosw);
      b2 = A * ((A + 1) - (A - 1) * cosw - twoSqrtAAlphaL);
      a0 = (A + 1) + (A - 1) * cosw + twoSqrtAAlphaL;
      a1 = -2 * ((A - 1) + (A + 1) * cosw);
      a2 = (A + 1) + (A - 1) * cosw - twoSqrtAAlphaL;
    } else if (type === "HIGH_SHELF" || type === "HS" || type === "HSQ") {
      var twoSqrtAAlphaH = 2 * Math.sqrt(A) * alpha;
      b0 = A * ((A + 1) + (A - 1) * cosw + twoSqrtAAlphaH);
      b1 = -2 * A * ((A - 1) + (A + 1) * cosw);
      b2 = A * ((A + 1) + (A - 1) * cosw - twoSqrtAAlphaH);
      a0 = (A + 1) - (A - 1) * cosw + twoSqrtAAlphaH;
      a1 = 2 * ((A - 1) - (A + 1) * cosw);
      a2 = (A + 1) - (A - 1) * cosw - twoSqrtAAlphaH;
    } else if (type === "LOW_PASS" || type === "LP") {
      b0 = (1 - cosw) / 2;
      b1 = 1 - cosw;
      b2 = (1 - cosw) / 2;
      a0 = 1 + alpha;
      a1 = -2 * cosw;
      a2 = 1 - alpha;
    } else if (type === "HIGH_PASS" || type === "HP") {
      b0 = (1 + cosw) / 2;
      b1 = -(1 + cosw);
      b2 = (1 + cosw) / 2;
      a0 = 1 + alpha;
      a1 = -2 * cosw;
      a2 = 1 - alpha;
    } else if (type === "BAND_PASS" || type === "BP") {
      b0 = alpha;
      b1 = 0;
      b2 = -alpha;
      a0 = 1 + alpha;
      a1 = -2 * cosw;
      a2 = 1 - alpha;
    } else if (type === "ALL_PASS" || type === "AP") {
      return 0;
    } else {
      b0 = 1 + alpha * A;
      b1 = -2 * cosw;
      b2 = 1 - alpha * A;
      a0 = 1 + alpha / A;
      a1 = -2 * cosw;
      a2 = 1 - alpha / A;
    }

    var w = (2 * Math.PI * freq) / fs;
    var phi = Math.sin(w / 2);
    var phi2 = phi * phi;
    var b0n = b0 / a0, b1n = b1 / a0, b2n = b2 / a0;
    var a1n = a1 / a0, a2n = a2 / a0;

    var num = Math.pow(b0n + b1n + b2n, 2) - 4 * (b0n * b1n + 4 * b0n * b2n + b1n * b2n) * phi2 + 16 * b0n * b2n * phi2 * phi2;
    var den = Math.pow(1 + a1n + a2n, 2) - 4 * (a1n + 4 * a2n + a1n * a2n) * phi2 + 16 * a2n * phi2 * phi2;
    if (den <= 0 || num <= 0) return 0;
    return 10 * Math.log10(num / den);
  }

  function totalResponseDb(bands, freq) {
    if (!Array.isArray(bands) || !bands.length) return 0;
    var sum = 0;
    for (var i = 0; i < bands.length; i++) {
      sum += bandResponseDb(bands[i], freq);
    }
    return sum;
  }

  function isPassFilter(b) {
    var t = String(b.type || "").toUpperCase();
    return t === "LOW_PASS" || t === "HIGH_PASS" || t === "BAND_PASS";
  }

  function drawEqGraph(canvas, opts, win) {
    if (!canvas || typeof canvas.getContext !== "function") return;
    opts = opts || {};
    var wObj = win || (typeof window !== "undefined" ? window : null);
    var dpr = Math.min((wObj && wObj.devicePixelRatio) || 1, 2);
    var rect = typeof canvas.getBoundingClientRect === "function" ? canvas.getBoundingClientRect() : { width: 520, height: 204 };
    if (!rect || !rect.width || !rect.height) return;
    canvas.width = Math.round(rect.width * dpr);
    canvas.height = Math.round(rect.height * dpr);
    var ctx = canvas.getContext("2d");
    if (!ctx) return;
    if (typeof ctx.setTransform === "function") ctx.setTransform(1, 0, 0, 1, 0, 0);
    ctx.scale(dpr, dpr);

    var w = rect.width;
    var h = rect.height;
    var padX = 18;
    var padY = 18;
    var plotW = w - padX * 2;
    var plotH = h - padY * 2;

    var doc = canvas.ownerDocument || (wObj && wObj.document) || null;
    var style = (wObj && doc && doc.documentElement && typeof wObj.getComputedStyle === "function")
      ? wObj.getComputedStyle(canvas)
      : null;
    function token(name, fallback) {
      var v = style && typeof style.getPropertyValue === "function" ? String(style.getPropertyValue(name) || "").trim() : "";
      return v || fallback;
    }

    var cGrid = token("--chart-grid", token("--grid", "#34312E"));
    var cLabel = token("--chart-label", token("--text-mute", "#77726C"));
    var cMute = token("--text-mute", "#77726C");
    var cCurve = token("--curve-stroke", "#F3F0EC");
    var cGhost = token("--curve-ghost", "rgba(243, 240, 236, 0.25)");
    var cFill = token("--fill", "#D9D5D0");
    var cBg = token("--bg", "#171615");
    var cAccent = token("--accent", "#F07A3A");
    var cOnAccent = token("--on-accent", "#2B1A10");
    var cLed = token("--led", "#46D17A");

    var logSpan = Math.log(1000);
    function xOf(f) {
      var clamped = Math.max(20, Math.min(20000, Number(f) || 1000));
      return padX + plotW * (Math.log(clamped / 20) / logSpan);
    }
    function yOf(db) {
      return padY + plotH * ((8 - Math.max(-8, Math.min(8, db))) / 16);
    }

    ctx.clearRect(0, 0, w, h);

    var gridFreqs = [30, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 15000];
    ctx.strokeStyle = cGrid;
    ctx.lineWidth = 1;
    for (var gf = 0; gf < gridFreqs.length; gf++) {
      var gx = Math.round(xOf(gridFreqs[gf])) + 0.5;
      ctx.beginPath();
      ctx.moveTo(gx, 6);
      ctx.lineTo(gx, h - padY);   // ends above the frequency labels
      ctx.stroke();
    }

    var dbLines = [-6, 0, 6];
    for (var gi = 0; gi < dbLines.length; gi++) {
      var gdb = dbLines[gi];
      var gy = Math.round(yOf(gdb)) + 0.5;
      ctx.strokeStyle = gdb === 0 ? cMute : cGrid;
      ctx.globalAlpha = gdb === 0 ? 0.35 : 1;
      ctx.beginPath();
      ctx.moveTo(6, gy);
      ctx.lineTo(w - 6, gy);
      ctx.stroke();
      ctx.globalAlpha = 1;
    }

    ctx.font = '600 10.5px "Google Sans Flex", system-ui, sans-serif';
    ctx.fillStyle = cLabel;
    ctx.textAlign = "center";
    ctx.textBaseline = "alphabetic";
    var axisLabels = [[100, "100"], [1000, "1K"], [2000, "2K"], [5000, "5K"], [10000, "10K"]];
    for (var ai = 0; ai < axisLabels.length; ai++) {
      ctx.fillText(axisLabels[ai][1], xOf(axisLabels[ai][0]), h - 6);
    }
    ctx.textAlign = "left";
    ctx.fillText("+6", 10, yOf(6) - 4);
    ctx.fillText("-6", 10, yOf(-6) - 4);

    var rawBands = Array.isArray(opts.bands) ? opts.bands : [];
    var bands = rawBands.filter(function (b) { return b && b.enabled !== false && Number(b.f) > 0; });
    var mix = opts.testMix !== undefined ? opts.testMix : (opts.testActive ? 1 : 0);
    var testBandSpec = opts.testBand || { i: 0, type: "PEAK", f: 1000, g: -1.0, q: 1.0 };

    // During Step 2 test write on band 0, morph band 0 from its backup value toward TEST_BAND
    var activeBands;
    if (mix > 0.005) {
      var others = bands.filter(function (b) { return b.i !== 0; });
      var orig0 = null;
      for (var bi = 0; bi < rawBands.length; bi++) {
        if (rawBands[bi] && rawBands[bi].i === 0) { orig0 = rawBands[bi]; break; }
      }
      var blended = [];
      if (orig0 && orig0.enabled !== false && (1 - mix) > 0.005) {
        blended.push({ i: 0, type: orig0.type, f: orig0.f, g: (Number(orig0.g) || 0) * (1 - mix), q: orig0.q, enabled: true });
      }
      blended.push({
        i: 99,
        type: testBandSpec.type || "PEAK",
        f: testBandSpec.f || 1000,
        g: (Number(testBandSpec.g) || -1.0) * mix,
        q: testBandSpec.q || 1.0,
        enabled: true,
        isTest: true
      });
      activeBands = others.concat(blended);
    } else {
      activeBands = bands;
    }

    if (mix > 0.005 && bands.length) {
      ctx.save();
      ctx.strokeStyle = cGhost;
      ctx.lineWidth = 1.75;
      if (typeof ctx.setLineDash === "function") ctx.setLineDash([4, 4]);
      ctx.beginPath();
      var ghostSteps = 120;
      for (var gs = 0; gs <= ghostSteps; gs++) {
        var gf2 = 20 * Math.pow(1000, gs / ghostSteps);
        var gx2 = xOf(gf2);
        var gy2 = yOf(totalResponseDb(bands, gf2));
        if (gs === 0) ctx.moveTo(gx2, gy2); else ctx.lineTo(gx2, gy2);
      }
      ctx.stroke();
      ctx.restore();
    }

    var reveal = opts.reveal !== undefined ? opts.reveal : 1;
    var showCurve = opts.showCurve !== false;
    if (showCurve) {
      var steps = 140;
      var maxX = padX + plotW * reveal;
      ctx.save();
      ctx.beginPath();
      ctx.rect(0, 0, reveal < 1 ? maxX : w, h);   // a full curve keeps both round ends
      if (typeof ctx.clip === "function") ctx.clip();

      ctx.strokeStyle = opts.dimCurve ? cMute : cCurve;
      ctx.lineWidth = 2.6;
      ctx.lineCap = "round";
      ctx.lineJoin = "round";
      ctx.beginPath();
      for (var s = 0; s <= steps; s++) {
        var f = 20 * Math.pow(1000, s / steps);
        var db = activeBands.length ? totalResponseDb(activeBands, f) : 0;
        var x = xOf(f);
        var y = yOf(db);
        if (s === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
      }
      ctx.stroke();
      ctx.restore();

      if (reveal > 0 && reveal < 1) {
        ctx.save();
        ctx.strokeStyle = cAccent;
        ctx.lineWidth = 2;
        ctx.beginPath();
        ctx.moveTo(maxX, 10);
        ctx.lineTo(maxX, h - 10);
        ctx.stroke();
        ctx.restore();
      }

      if (!opts.hideNodes) {
        var nodeBands = activeBands.filter(function (b) {
          if (b.isTest) return true;
          if (isPassFilter(b)) return true;
          return Math.abs(Number(b.g) || 0) > 0.01 || activeBands.length <= 5;
        });
        for (var ni = 0; ni < nodeBands.length; ni++) {
          var nb = nodeBands[ni];
          var nx = xOf(nb.f);
          if (nx > maxX + 2) continue;
          var ny = yOf(totalResponseDb(activeBands, nb.f));
          var radius = nb.isTest ? 11.5 : 10;
          ctx.beginPath();
          ctx.arc(nx, ny, radius, 0, Math.PI * 2);
          ctx.fillStyle = nb.isTest ? (opts.testVerified ? cLed : cAccent) : (ni === 0 ? cAccent : cFill);
          ctx.fill();

          ctx.fillStyle = (nb.isTest || ni === 0) ? cOnAccent : cBg;
          ctx.font = '700 10.5px "Google Sans Flex", system-ui, sans-serif';
          ctx.textAlign = "center";
          ctx.textBaseline = "middle";
          var nodeLabel = nb.isTest ? (opts.testVerified ? "✓" : "-1") : String((typeof nb.i === "number" ? nb.i : ni) + 1);
          ctx.fillText(nodeLabel, nx, ny + 0.5);
        }
      }
    }
  }

  /* ============================================================================================================ */
  /* Browser environment & safe report construction                                                               */
  /* ============================================================================================================ */

  function detectBrowserString(nav) {
    if (!nav) return "Browser";
    var ua = nav.userAgentData;
    var name = "";
    var ver = "";
    if (ua && Array.isArray(ua.brands)) {
      var order = ["Microsoft Edge", "Google Chrome", "Opera", "Brave", "Chromium"];
      for (var i = 0; i < order.length && !name; i++) {
        for (var j = 0; j < ua.brands.length; j++) {
          if (ua.brands[j] && ua.brands[j].brand === order[i]) {
            name = order[i] === "Google Chrome" ? "Chrome" : order[i] === "Microsoft Edge" ? "Edge" : order[i];
            ver = String(ua.brands[j].version || "");
            break;
          }
        }
      }
    }
    if (!name) {
      var m = /(Edg|Chrome|OPR)\/(\d+)/.exec(String(nav.userAgent || ""));
      if (m) {
        name = m[1] === "Edg" ? "Edge" : m[1] === "OPR" ? "Opera" : "Chrome";
        ver = m[2];
      }
    }
    var platform = (ua && ua.platform) || "";
    if (!platform) {
      var s = String(nav.userAgent || "");
      platform = /Windows/.test(s) ? "Windows" : /Mac OS X|Macintosh/.test(s) ? "macOS" : /CrOS/.test(s) ? "ChromeOS" : /Linux/.test(s) ? "Linux" : "";
    }
    var base = (name || "Browser") + (ver ? " " + ver : "");
    var full = (base + (platform ? " · " + platform : "")).replace(/[\u0000-\u001F\u007F]/g, "").trim();
    return (full || "Browser").slice(0, 64);
  }

  function detectBrowserEnvAsync(nav) {
    var baseSync = detectBrowserString(nav);
    var ua = nav && nav.userAgentData;
    if (ua && typeof ua.getHighEntropyValues === "function" && ua.platform) {
      return ua.getHighEntropyValues(["platformVersion"]).then(function (v) {
        var plat = ua.platform;
        if (plat === "Windows") plat = parseInt(v && v.platformVersion, 10) >= 13 ? "Windows 11" : "Windows 10";
        else if (plat === "macOS" && v && v.platformVersion) plat = "macOS " + String(v.platformVersion).split(".").slice(0, 2).join(".");
        var left = baseSync.split(" · ")[0] || "Browser";
        return (left + (plat ? " · " + plat : "")).replace(/[\u0000-\u001F\u007F]/g, "").slice(0, 64) || "Browser";
      }).catch(function () {
        return baseSync;
      });
    }
    return Promise.resolve(baseSync);
  }

  function buildSafeReportFromProbe(probeResult, browserStr, verifyObj, probeApi) {
    var env = { browser: String(browserStr || "Browser").slice(0, 64) };
    if (probeApi && typeof probeApi.buildReport === "function" && probeResult && probeResult.usb && probeResult.probe) {
      try {
        return probeApi.buildReport(probeResult, {
          src: "web",
          env: env,
          verify: verifyObj || undefined,
          maker: probeResult.usb.maker || undefined
        });
      } catch (e) {
        /* Fall back to explicit sanitized v2 structure if schema helper rejects an edge field */
      }
    }
    var u = (probeResult && probeResult.usb) || {};
    var p = (probeResult && probeResult.probe) || { family: "none", frames: [] };
    var usbOut = {
      vid: /^[0-9A-Fa-f]{4}$/.test(String(u.vid || "")) ? String(u.vid).toUpperCase() : "0000",
      pid: /^[0-9A-Fa-f]{4}$/.test(String(u.pid || "")) ? String(u.pid).toUpperCase() : "0000",
      name: String(u.name || "").replace(/[\u0000-\u001F\u007F]/g, "").slice(0, 64),
      eqControl: String(u.eqControl || "HID").replace(/[\u0000-\u001F\u007F]/g, "").slice(0, 64) || "HID"
    };
    if (u.maker) usbOut.maker = String(u.maker).replace(/[\u0000-\u001F\u007F]/g, "").slice(0, 64);
    if (u.bcd) usbOut.bcd = String(u.bcd).replace(/[\u0000-\u001F\u007F]/g, "").slice(0, 16);
    if (Array.isArray(u.hid) && u.hid.length) usbOut.hid = JSON.parse(JSON.stringify(u.hid));

    var probeOut = {
      family: String(p.family || "none").slice(0, 32),
      frames: Array.isArray(p.frames) ? JSON.parse(JSON.stringify(p.frames.slice(0, 64))) : []
    };
    if (p.firmware) probeOut.firmware = String(p.firmware).slice(0, 32);
    if (p.slot !== undefined && p.slot !== null) probeOut.slot = JSON.parse(JSON.stringify(p.slot));
    if (typeof p.preampDb === "number" && p.preampDb >= -128 && p.preampDb <= 32) probeOut.preampDb = p.preampDb;
    if (Number.isInteger(p.bandCount) && p.bandCount >= 0 && p.bandCount <= 32) probeOut.bandCount = p.bandCount;
    if (Array.isArray(p.bands) && p.bands.length) probeOut.bands = JSON.parse(JSON.stringify(p.bands.slice(0, 32)));

    var out = { v: 2, src: "web", usb: usbOut, probe: probeOut };
    if (verifyObj) out.verify = JSON.parse(JSON.stringify(verifyObj));
    out.env = env;
    if (probeOut.bands && probeApi && typeof probeApi.validateReport === "function") {
      var checked = probeApi.validateReport(out);
      if (!checked.ok && /^schema:probe\.bands/.test(checked.reason)) {
        delete probeOut.bands;
        delete probeOut.bandCount;
      }
    }
    if (probeApi && typeof probeApi.stripPii === "function") return probeApi.stripPii(out);
    return out;
  }

  /* ============================================================================================================ */
  /* Safe DOM builders (strict createElement / createElementNS + textContent only)                                */
  /* ============================================================================================================ */

  function clearNode(node) {
    if (!node) return;
    while (node.firstChild) node.removeChild(node.firstChild);
  }

  function makeDomFactory(doc) {
    function el(tag, props, children) {
      var node = doc.createElement(tag);
      if (props) {
        var keys = Object.keys(props);
        for (var i = 0; i < keys.length; i++) {
          var k = keys[i];
          var v = props[k];
          if (v === undefined || v === null || v === false) continue;
          if (k === "className") node.className = String(v);
          else if (k === "text") node.textContent = String(v);
          else if (k === "id") node.id = String(v);
          else if (k === "type") node.type = String(v);
          else if (k === "name") node.name = String(v);
          else if (k === "value") node.value = String(v);
          else if (k === "placeholder") node.placeholder = String(v);
          else if (k === "maxLength") node.maxLength = Number(v);
          else if (k === "tabIndex") node.tabIndex = Number(v);
          else if (k === "autocomplete") node.autocomplete = String(v);
          else if (k === "htmlFor") { node.htmlFor = String(v); if (node.setAttribute) node.setAttribute("for", String(v)); }
          else if (k === "disabled") node.disabled = Boolean(v);
          else if (k === "checked") node.checked = Boolean(v);
          else if (k === "open") { node.open = Boolean(v); if (v && node.setAttribute) node.setAttribute("open", ""); }
          else if (k === "hidden") node.hidden = Boolean(v);
          else if (k === "rel") node.rel = String(v);
          else if (k === "target") node.target = String(v);
          else if (k === "role") node.setAttribute("role", String(v));
          else if (k === "href") {
            var safe = safeInternalOrMailHref(String(v));
            node.href = safe;
            if (node.setAttribute) node.setAttribute("href", safe);
          } else if (k === "dataset" && typeof v === "object") {
            var dks = Object.keys(v);
            for (var di = 0; di < dks.length; di++) {
              var dk = dks[di];
              if (v[dk] !== undefined && v[dk] !== null) {
                if (node.dataset) node.dataset[dk] = String(v[dk]);
                if (node.setAttribute) {
                  var attrName = "data-" + dk.replace(/[A-Z]/g, function (m) { return "-" + m.toLowerCase(); });
                  node.setAttribute(attrName, String(v[dk]));
                }
              }
            }
          } else if (k === "style" && typeof v === "object") {
            var sks = Object.keys(v);
            for (var si = 0; si < sks.length; si++) {
              if (node.style) node.style[sks[si]] = String(v[sks[si]]);
            }
          } else if (k.indexOf("aria-") === 0) {
            node.setAttribute(k, String(v));
          } else if (k.indexOf("on") === 0 && typeof v === "function") {
            node.addEventListener(k.slice(2).toLowerCase(), v);
          }
        }
      }
      if (Array.isArray(children)) {
        for (var ci = 0; ci < children.length; ci++) {
          var child = children[ci];
          if (child === null || child === undefined || child === false) continue;
          if (typeof child === "string" || typeof child === "number") {
            node.appendChild(doc.createTextNode(String(child)));
          } else {
            node.appendChild(child);
          }
        }
      }
      return node;
    }

    function svg(attrs, pathDefs) {
      var s = doc.createElementNS ? doc.createElementNS(SVG_NS, "svg") : doc.createElement("svg");
      var base = Object.assign({
        viewBox: "0 0 24 24",
        fill: "none",
        stroke: "currentColor",
        "stroke-width": "2",
        "stroke-linecap": "round",
        "stroke-linejoin": "round",
        "aria-hidden": "true"
      }, attrs || {});
      var keys = Object.keys(base);
      for (var i = 0; i < keys.length; i++) s.setAttribute(keys[i], String(base[keys[i]]));
      var list = pathDefs || [];
      for (var j = 0; j < list.length; j++) {
        var p = doc.createElementNS ? doc.createElementNS(SVG_NS, "path") : doc.createElement("path");
        p.setAttribute("d", list[j]);
        s.appendChild(p);
      }
      return s;
    }

    function iconDongle() {
      return svg({ width: "22", height: "22", "stroke-width": "1.8" }, [
        "M2.5 10.2 H6.5 V13.8 H2.5 Z M9 7.5 H19 A2.5 2.5 0 0 1 21.5 10 V14 A2.5 2.5 0 0 1 19 16.5 H9 A2.5 2.5 0 0 1 6.5 14 V10 A2.5 2.5 0 0 1 9 7.5 Z M15.2 12 H18"
      ]);
    }

    function iconCheck() {
      return svg({ width: "24", height: "24", "stroke-width": "2.4" }, ["M5 13l4 4L19 7"]);
    }

    // No arrow beside a button's text (owner's rule of 04.11.2026, applied here on 09.12.2026): the buttons that called this get nothing; a null child is skipped.
    function iconArrow() {
      return null;
    }

    return { el: el, iconDongle: iconDongle, iconCheck: iconCheck, iconArrow: iconArrow };
  }

  /* ============================================================================================================ */
  /* Main UI Controller                                                                                           */
  /* ============================================================================================================ */

  function resolveDefaultProbeApi(win) {
    if (win && win.WebHidProbe) return win.WebHidProbe;
    try {
      if (typeof require === "function") return require("./webhid-probe.js");
    } catch (e) { /* browser without require */ }
    return null;
  }

  function createController(options) {
    options = options || {};
    var win = options.window || (typeof window !== "undefined" ? window : null);
    var doc = options.document || (win && win.document) || null;
    if (!doc) throw new Error("document is required");

    var nav = options.navigator !== undefined ? options.navigator : (win && win.navigator ? win.navigator : null);
    var fetchFn = options.fetch || (win && typeof win.fetch === "function" ? win.fetch.bind(win) : (typeof fetch === "function" ? fetch : null));
    var probeApi = options.probeApi || resolveDefaultProbeApi(win);

    // Fetch on startup so the picker can still open directly from the user gesture.
    // A missing catalog must never turn a supported DAC into an unknown probe target.
    var catalogReady = null;
    var catalogLoading = false;
    if (probeApi && probeApi.setKnownDevices && !probeApi.KNOWN_DEVICES.length) {
      catalogLoading = true;
      catalogReady = loadCatalog().then(function (ok) {
        catalogLoading = false;
        catalogSettled(ok);
        return ok;
      });
    }

    async function loadCatalog() {
      try {
        var init = { cache: "no-cache" };
        if (win && win.AbortSignal && win.AbortSignal.timeout) init.signal = win.AbortSignal.timeout(10000);
        var res = await fetchFn("/shared/known-devices.json", init);
        if (!res.ok) return false;
        probeApi.setKnownDevices(await res.json());
        return true;
      } catch (e) { return false; }
    }

    var T = I18N.en;
    var dom = makeDomFactory(doc);
    var h = dom.el;

    var card = options.rootCard || doc.getElementById("add-card");
    var statusLine = doc.getElementById("add-status");
    var siteTheme = doc.getElementById("theme");
    var themeBtn = options.themeButton || doc.getElementById("btn-theme");

    var state = {
      phase: "idle",
      fromApp: false,
      fromVersion: null,
      browserStr: detectBrowserString(nav),
      siblings: [],
      probeResult: null,
      classification: null,
      report: null,
      verifySession: null,
      verifyResult: null,
      verifyStep: 0,
      testMix: 0,
      consentChecked: false,
      consentError: "",
      replugError: "",
      restoreNotice: "",
      sessionBusy: false,
      idleNotice: "",
      networkError: "",
      sending: false,
      credit: "",
      contact: "",
      answerModel: "",
      answerMaker: "",
      lookup: null,
      trap: "",
      submittedCredit: "",
      submittedContact: "",
      sentResponse: null,
      wrongFile: false,
      copiedJson: false,
      techOpen: false
    };

    function currentTheme() {
      var htmlEl = doc.documentElement;
      var attr = htmlEl && ((htmlEl.dataset && htmlEl.dataset.theme) || (htmlEl.getAttribute && htmlEl.getAttribute("data-theme")));
      if (attr === "light" || attr === "dark") return attr;
      try {
        if (win && win.matchMedia && win.matchMedia("(prefers-color-scheme: dark)").matches) return "dark";
      } catch (e) { /* ignore */ }
      return "dark";
    }

    function syncThemeButton() {
      if (!themeBtn) return;
      var cur = currentTheme();
      var label = cur === "dark" ? T.theme.toLight : T.theme.toDark;
      var aria = cur === "dark" ? T.theme.ariaToLight : T.theme.ariaToDark;
      themeBtn.textContent = label;
      if (themeBtn.setAttribute) themeBtn.setAttribute("aria-label", aria);
    }

    function applyTheme(nextTheme, persist) {
      var htmlEl = doc.documentElement;
      if (htmlEl) {
        if (htmlEl.dataset) htmlEl.dataset.theme = nextTheme;
        if (htmlEl.setAttribute) htmlEl.setAttribute("data-theme", nextTheme);
      }
      if (persist && win && win.localStorage) {
        try { win.localStorage.setItem("contour-theme", nextTheme); } catch (e) { /* private mode */ }
      }
      syncThemeButton();
      redrawCanvas();
    }

    function toggleTheme() {
      if (siteTheme) return siteTheme.click();
      applyTheme(currentTheme() === "dark" ? "light" : "dark", true);
    }

    function hasWebHid() {
      return Boolean(nav && nav.hid && typeof nav.hid.requestDevice === "function");
    }

    function isVerifiedPass() {
      var v = state.verifyResult || (state.report && state.report.verify) || null;
      return Boolean(v && (v.status === "passed" || v.status === "ok"));
    }

    function failedTestLabel() {
      var v = state.verifyResult || (state.report && state.report.verify);
      if (!v || isVerifiedPass() || v.status === "skipped") return "";
      return v.status === "error" ? T.rows.writeTest + " · " + T.pills.error : T.states.verified.partialTitle;
    }

    // The ADD-time scan stays in the raw report. Only the post-unplug read describes the active EQ.
    function activeProbe(report) {
      var p = (report && report.probe) || (state.probeResult && state.probeResult.probe) || {};
      if (!report || !report.replug) return p;
      return Object.assign({ family: p.family, firmware: p.firmware }, report.replug.after);
    }

    function bandsRead(p) {
      return Array.isArray(p.bands) ? p.bands.length : (p.bandCount || 0);
    }

    function currentBandsForGraph() {
      var p = activeProbe(state.report);
      return (p && Array.isArray(p.bands)) ? p.bands : [];
    }

    function hasKnownLiveCurve() {
      var p = activeProbe(state.report);
      return Boolean(((p.family && p.family !== "none") || (state.report && state.report.replug)) && Array.isArray(p.bands) && p.bands.length > 0);
    }

    function redrawCanvas() {
      if (!card) return;
      var canvas = doc.getElementById ? doc.getElementById("add-canvas") : null;
      if (!canvas) return;
      var bands = currentBandsForGraph();
      var knownCurve = hasKnownLiveCurve();
      drawEqGraph(canvas, {
        bands: (state.phase !== "idle" && knownCurve) ? bands : [],
        reveal: state.phase === "reading" ? 0.55 : 1,
        dimCurve: state.phase === "idle" || !knownCurve,
        hideNodes: state.phase === "idle" || !knownCurve,
        testMix: state.testMix,
        testVerified: state.phase === "replug",
        testBand: probeApi && probeApi.TEST_BAND ? probeApi.TEST_BAND : undefined
      }, win);
    }

    function scheduleRedraw() {
      if (win && typeof win.requestAnimationFrame === "function") {
        win.requestAnimationFrame(redrawCanvas);
      } else {
        redrawCanvas();
      }
    }

    /* ---------- Shared UI building blocks ---------- */

    var pillShown = "";   // the label on screen, for the status line

    function renderPill(label, pillState) {
      pillShown = label;
      return h("div", { className: "status-pill", dataset: { state: pillState } }, [
        h("span", { text: label }),
        h("span", { className: "led" })
      ]);
    }

    function renderHead(eyebrow, title, subtitle, pillLabel, pillState) {
      return h("div", { className: "inst-head" }, [
        h("div", { className: "inst-title-group" }, [
          eyebrow ? h("div", { className: "inst-eyebrow", text: eyebrow }) : null,
          h("h1", { className: "inst-title", id: "add-title", tabIndex: -1, text: title }),
          subtitle ? h("p", { className: "inst-sub", text: subtitle }) : null
        ]),
        pillLabel ? renderPill(pillLabel, pillState) : null
      ]);
    }

    function renderGraphBox(compact) {
      var p = activeProbe(state.report);
      var knownCurve = hasKnownLiveCurve();
      var showOverlay = state.phase === "idle";
      var chipParts = [];
      if (p && p.family && p.family !== "none") {
        chipParts.push(p.family + (p.firmware ? (/^v/i.test(p.firmware) ? " " + p.firmware : " v" + p.firmware) : ""));
        var sl = formatSlotChipLabel(p.slot);
        if (sl) chipParts.push(sl);
      }
      var showTag = !showOverlay && state.phase !== "reading" && chipParts.length > 0;
      var canvas = h("canvas", { id: "add-canvas" });
      var shown = doc.getElementById("add-canvas");
      if (shown && shown.width) {   // same size as the drawn one, so an unchanged graph counts as unchanged
        canvas.width = shown.width;
        canvas.height = shown.height;
      }
      return h("div", { className: "graph-box" + (compact ? " compact" : "") }, [
        canvas,
        h("div", { className: "graph-overlay" + (showOverlay ? "" : " hidden") }, [
          h("div", { className: "dongle-badge" }, [dom.iconDongle()]),
          h("div", { className: "graph-overlay-label", text: T.states.idle.graphOverlay })
        ]),
        h("div", { className: "graph-chip-tag" + (showTag ? " show" : ""), text: chipParts.join(" · ") })
      ]);
    }

    function renderVerdict(tone, title, desc, extraChild, role) {
      return h("div", { className: "verdict", dataset: { tone: tone || "ok" }, role: role }, [
        h("span", { className: "verdict-dot" }),
        h("div", { className: "verdict-body" }, [
          title ? h("div", { className: "verdict-title", text: title }) : null,
          desc ? h("div", { className: "verdict-desc", text: desc }) : null,
          extraChild || null
        ])
      ]);
    }

    function renderFactStrip(cells) {
      return h("div", { className: "fact-strip" }, cells.map(function (c) {
        return h("div", { className: "fact-cell" }, [
          h("div", { className: "fact-k", text: c.k }),
          h("div", { className: "fact-v", style: c.color ? { color: c.color } : undefined, text: c.v })
        ]);
      }));
    }

    function renderKnownFacts(reportObj) {
      var p = activeProbe(reportObj);
      var bands = Array.isArray(p.bands) ? p.bands : [];
      var activeCount = bands.filter(function (b) {
        return b && b.enabled !== false && (Math.abs(Number(b.g) || 0) > 0.001 || (b.f > 0 && isPassFilter(b)));
      }).length;
      var totalCount = bandsRead(p);
      var bandsText = totalCount > 0
        ? fmt(T.states.read.bandsActive, { active: activeCount, total: totalCount })
        : T.states.read.preampNone;
      var preampText = typeof p.preampDb === "number" && isFinite(p.preampDb)
        ? ((p.preampDb > 0 ? "+" : "") + p.preampDb.toFixed(1) + " dB")
        : T.states.read.preampNone;
      var chipText = (p.family || "") + (p.firmware ? (/^v/i.test(p.firmware) ? " " + p.firmware : " v" + p.firmware) : "");
      return renderFactStrip([
        { k: T.rows.family, v: chipText || T.states.read.preampNone },
        { k: T.rows.bandsRead, v: bandsText },
        { k: T.rows.preamp, v: preampText }
      ]);
    }

    function renderReplugVerdict(reportObj) {
      if (!reportObj || !reportObj.replug) return null;
      var sum = formatReplugSummary(reportObj.replug);
      return renderVerdict(reportObj.replug.after && sum.kept ? "ok" : "warn", sum.title, sum.text);
    }

    function renderEmergencyRestoreBox() {
      if (!needsRestore()) {
        return state.restoreNotice
          ? renderVerdict(state.restoreNotice === T.states.verifying.restoreDone ? "ok" : "warn", state.restoreNotice, "")
          : null;
      }
      return h("div", { className: "emergency-box" }, [
        h("div", { className: "verify-sub", text: state.restoreNotice || T.states.verifying.restoreHint }),
        h("button", {
          type: "button",
          id: "btn-emergency-restore",
          className: "c-btn c-btn-secondary c-btn-compact",
          disabled: state.sessionBusy,
          onclick: handleEmergencyRestore,
          text: state.sessionBusy && state.verifyStep === 5 ? T.buttons.restoringEq : T.buttons.restoreOriginalEq
        })
      ]);
    }

    async function copyRawJson() {
      var button = doc.getElementById("btn-copy-json");
      var pre = doc.getElementById("tech-json-pre");
      if (!button || !pre) return;
      var ok = false;
      try {
        if (nav && nav.clipboard && typeof nav.clipboard.writeText === "function") {
          await nav.clipboard.writeText(pre.textContent);
          ok = true;
        }
      } catch (e) { /* refused: the older way below */ }
      if (doc.getElementById("btn-copy-json") !== button) return;
      if (!ok && doc.createRange && win && win.getSelection) {
        var range = doc.createRange();
        var selection = win.getSelection();
        range.selectNodeContents(pre);
        selection.removeAllRanges();
        selection.addRange(range);
        try { ok = doc.execCommand("copy"); } catch (e) { ok = false; }
        if (ok) selection.removeAllRanges();   // otherwise the text stays selected, to copy by hand
      }
      state.copiedJson = ok;
      button.textContent = ok ? T.buttons.copiedJson : T.buttons.copyFailed;
      announce(button.textContent);
      if (win && typeof win.setTimeout === "function") {
        win.setTimeout(function () {
          state.copiedJson = false;
          var b = doc.getElementById("btn-copy-json");
          if (b) b.textContent = T.buttons.copyJson;
        }, ok ? 1800 : 6000);
      }
    }

    function renderTechDetails(reportObj) {
      if (!reportObj || !reportObj.usb) return null;
      var u = reportObj.usb;
      var p = activeProbe(reportObj);
      var env = reportObj.env || {};
      var kvPairs = [];
      kvPairs.push([T.rows.usbId, u.vid + ":" + u.pid + (u.bcd ? " · bcd " + u.bcd : "")]);
      kvPairs.push([T.rows.usbName, '"' + (u.name || "") + '"']);
      if (u.maker) kvPairs.push([T.rows.maker, u.maker]);
      kvPairs.push([T.rows.eq, u.eqControl || "HID"]);
      if (p.family && p.family !== "none") {
        kvPairs.push([T.rows.family, p.family + (p.firmware ? (/^v/i.test(p.firmware) ? " " + p.firmware : " v" + p.firmware) : "")]);
      }
      var slotStr = formatSlotText(p.slot);
      if (slotStr) kvPairs.push([T.rows.slot, slotStr]);
      var hidStr = formatHidSummary(u.hid);
      if (hidStr) kvPairs.push([T.rows.hid, hidStr]);
      if (reportObj.src === "app" && env.phone) {
        kvPairs.push([T.rows.phone, env.phone + " · Android " + (env.android || "")]);
        if (env.app) kvPairs.push([T.rows.contour, (env.ver || env.app) + (env.channel ? " (" + env.channel + ")" : "")]);
      } else if (env.browser) {
        kvPairs.push([T.rows.browser, env.browser]);
      }
      kvPairs.push([T.rows.privacy, T.rows.privacyValue]);

      var jsonStr = JSON.stringify(reportObj, null, 2);
      var detailsNode = h("details", {
        className: "tech",
        open: state.techOpen,
        ontoggle: function (ev) {
          if (ev && ev.target) state.techOpen = Boolean(ev.target.open);
        }
      }, [
        h("summary", { id: "tech-summary", text: T.buttons.showTechDetails }),
        h("div", { className: "tech-body" },
          kvPairs.map(function (pair) {
            return h("div", { className: "tech-kv" }, [
              h("span", { text: pair[0] }),
              h("span", { text: pair[1] })
            ]);
          }).concat([
            h("pre", { className: "tech-pre", id: "tech-json-pre", text: jsonStr }),
            h("button", {
              type: "button",
              id: "btn-copy-json",
              className: "c-btn c-btn-secondary c-btn-compact",
              style: { alignSelf: "flex-start" },
              onclick: copyRawJson,
              text: state.copiedJson ? T.buttons.copiedJson : T.buttons.copyJson
            })
          ])
        )
      ]);
      return detailsNode;
    }

    /* ---------- State renderers ---------- */

    function renderNoWebHid() {
      return [
        renderHead(T.hero.eyebrow, T.states.noWebHid.head, "", T.pills.noUsb, "mute"),
        renderVerdict("mute", "", T.states.noWebHid.desc),
        h("a", {
          className: "c-btn c-btn-primary",
          id: "link-install-android",
          href: T.states.noWebHid.apkHref
        }, [
          h("span", { text: T.states.noWebHid.apkLinkText }),
          dom.iconArrow()
        ])
      ];
    }

    function renderUpload() {
      var input = h("input", { id: "in-report-file", type: "file" });
      input.setAttribute("accept", ".json,application/json");
      input.addEventListener("click", function () { input.value = ""; });   // the same file can be chosen again after a fix
      input.addEventListener("change", function () {
        if (input.files && input.files[0]) return loadReportFile(input.files[0]);
      });
      return [
        renderHead(T.hero.eyebrow, T.hero.appHead, "", "", "mute"),
        h("label", { htmlFor: input.id, text: "Choose the Contour report (.json) saved from the share menu." }),
        input,
        state.phase === "incomplete"
          ? renderVerdict("warn", state.wrongFile ? T.states.errors.wrongFile : T.states.errors.incomplete, "", null, "alert") : null
      ];
    }

    function renderIncomplete() {
      var out = [
        renderHead(T.hero.eyebrow, T.hero.appHead, "", T.pills.error, "accent"),
        renderVerdict("warn", T.states.errors.incomplete, "")
      ];
      if (hasWebHid()) {
        out.push(h("button", {
          type: "button",
          id: "btn-check-dac",
          className: "c-btn c-btn-secondary",
          disabled: catalogLoading,
          onclick: handleCheckDac
        }, [dom.iconDongle(), h("span", { text: T.buttons.checkDac })]));
      }
      return out;
    }

    // No line break inside one of the short statements: the line wraps after a separator.
    function keepTogether(text) {
      return text.split(" · ").map(function (part) { return part.replace(/ /g, "\u00a0"); }).join("\u00a0· ");
    }

    function renderIdle() {
      return [
        renderHead(T.hero.eyebrowDiagnostic, T.states.idle.head, T.states.idle.desktopLine, T.pills.ready, "mute"),
        renderGraphBox(false),
        state.idleNotice ? renderVerdict("mute", state.idleNotice, "") : null,
        h("button", {
          type: "button",
          id: "btn-check-dac",
          className: "c-btn c-btn-primary",
          disabled: catalogLoading,   // no probe without the device list; the browser prompt needs a fresh click
          onclick: handleCheckDac
        }, [dom.iconDongle(), h("span", { text: T.buttons.checkDac })]),
        h("div", { className: "idle-foot" }, [
          h("div", { text: keepTogether(T.states.idle.footNote) }),
          h("div", { className: "idle-phone-line" }, [
            h("span", { text: T.states.idle.phoneEndNote + " " }),
            h("a", { href: T.states.idle.phoneLinkHref, text: T.states.idle.phoneLinkText })
          ])
        ])
      ];
    }

    function renderReading() {
      var uName = (state.probeResult && state.probeResult.usb && state.probeResult.usb.name) || "";
      var title = uName ? fmt(T.states.reading.head, { name: uName }) : T.states.reading.headGeneric;
      var stepLabels = [
        T.states.reading.steps.device,
        T.states.reading.steps.family,
        T.states.reading.steps.bandsAndPreamp,
        T.states.reading.steps.backupNote
      ];
      return [
        renderHead(T.hero.eyebrowDiagnostic, title, T.states.reading.sub, T.pills.reading, "busy"),
        renderGraphBox(false),
        renderVerdict("warn", T.states.reading.verdictTitle, T.states.reading.verdictDesc),
        h("div", { className: "verify-card" }, [
          h("div", { className: "step-list" }, stepLabels.map(function (lbl, idx) {
            return h("div", { className: "step-item" + (idx === 0 ? " active" : "") }, [
              h("span", { className: "step-icon", text: String(idx + 1) }),
              h("span", { text: lbl })
            ]);
          }))
        ])
      ];
    }

    function renderAlreadySupported() {
      var known = (state.probeResult && state.probeResult.known) || { id: "", name: "DAC", family: "", bands: 0 };
      var u = (state.probeResult && state.probeResult.usb) || {};
      var devHref = safeDeviceHref(known.id);
      return [
        renderHead(
          u.maker || T.hero.eyebrow,
          fmt(T.states.alreadySupported.head, { name: known.name }),
          T.states.alreadySupported.desc,
          T.pills.supported,
          "live"
        ),
        renderFactStrip([
          { k: T.rows.writeTest, v: T.states.alreadySupported.statusValue, color: "var(--led-ink)" },
          { k: T.rows.family, v: familyDisplayName(known.family) },
          { k: T.rows.bands, v: fmt(T.states.read.bandsCount, { count: known.bands || 0 }) }
        ]),
        h("a", {
          className: "c-btn c-btn-primary",
          id: "link-supported-device",
          href: devHref
        }, [
          h("span", { text: fmt(T.states.alreadySupported.devicePageLinkText, { name: known.name }) }),
          dom.iconArrow()
        ]),
        h("a", {
          className: "c-btn c-btn-secondary",
          href: T.states.alreadySupported.listHref,
          text: T.buttons.openDevicesList
        }),
        h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-ghost",
          onclick: resetToIdle,
          text: T.buttons.checkAnotherDac
        })
      ];
    }

    function renderBlocked() {
      var u = (state.probeResult && state.probeResult.usb) || { vid: "0000", pid: "0000", name: "" };
      var isDfu = state.classification && state.classification.blockedReason === "dfu";
      var vTitle = isDfu ? T.states.errors.blockedDfuTitle : T.states.errors.blockedBtTitle;
      var vDesc = isDfu ? T.states.errors.blockedDfuDesc : T.states.errors.blockedBtDesc;
      var out = [
        renderHead(T.hero.eyebrowDiagnostic, u.name || (u.vid + ":" + u.pid), "", T.pills.blocked, "accent"),
        renderVerdict("warn", vTitle, vDesc),
        renderTechDetails(state.report)
      ];
      if (!isDfu && state.report) {
        out.push(h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-primary",
          onclick: goToFinish
        }, [h("span", { text: T.buttons.continueToSend }), dom.iconArrow()]));
      }
      out.push(h("button", {
        type: "button",
        id: "btn-reset",
        className: "c-btn c-btn-ghost",
        onclick: resetToIdle,
        text: T.buttons.checkAnotherDac
      }));
      return out;
    }

    function renderPlainAdapter() {
      var u = (state.probeResult && state.probeResult.usb) || {};
      return [
        renderHead(u.maker || T.hero.eyebrowDiagnostic, u.name || T.states.plainAdapter.head, T.states.plainAdapter.sub, T.pills.captured, "mute"),
        renderGraphBox(false),
        renderVerdict("mute", T.states.plainAdapter.head, T.states.plainAdapter.desc),
        renderTechDetails(state.report),
        h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-secondary",
          onclick: goToFinish,
          text: T.buttons.sendAnyway
        }),
        h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-ghost",
          onclick: resetToIdle,
          text: T.buttons.checkAnotherDac
        })
      ];
    }

    function renderUnknownChip() {
      var u = (state.probeResult && state.probeResult.usb) || { vid: "0000", pid: "0000", name: "", eqControl: "HID" };
      return [
        renderHead(u.maker || T.hero.eyebrowDiagnostic, u.name || T.states.unknownChip.head, T.states.unknownChip.sub, T.pills.captured, "accent"),
        renderGraphBox(false),
        renderFactStrip([
          { k: T.rows.usbId, v: u.vid + ":" + u.pid },
          { k: T.rows.eq, v: u.eqControl || "HID" },
          { k: T.rows.family, v: T.states.unknownChip.familyValue, color: "var(--accent-ink)" }
        ]),
        renderVerdict("warn", T.states.unknownChip.head, T.states.unknownChip.desc),
        renderTechDetails(state.report),
        h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-primary",
          onclick: goToFinish
        }, [h("span", { text: T.buttons.continueToSend }), dom.iconArrow()]),
        h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-ghost",
          onclick: resetToIdle,
          text: T.buttons.checkAnotherDac
        })
      ];
    }

    function renderNoAnswer() {
      var u = (state.probeResult && state.probeResult.usb) || { vid: "0000", pid: "0000", name: "" };
      var fam = (state.probeResult && (state.probeResult.family || (state.probeResult.probe && state.probeResult.probe.family))) || "HID";
      var isGen1Pipe = Boolean(state.classification && state.classification.moondropGen1Pipe);
      var desc = isGen1Pipe
        ? T.states.noAnswer.descMoondropGen1
        : fmt(T.states.noAnswer.descFamily, { family: fam }) + " " + T.states.noAnswer.descTroubleshooting;

      return [
        renderHead(u.maker || T.hero.eyebrowDiagnostic, u.name || (u.vid + ":" + u.pid), T.states.noAnswer.head, T.pills.captured, "accent"),
        renderGraphBox(false),
        renderVerdict("warn", T.states.noAnswer.head, desc),
        renderTechDetails(state.report),
        h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-primary",
          onclick: goToFinish
        }, [h("span", { text: T.buttons.continueToSend }), dom.iconArrow()]),
        h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-ghost",
          onclick: resetToIdle,
          text: T.buttons.checkAnotherDac
        })
      ];
    }

    function renderError() {
      var u = (state.probeResult && state.probeResult.usb) || null;
      var reason = String((state.probeResult && state.probeResult.reason) || "");
      var isTimeout = /timeout/i.test(reason);
      var vTitle = isTimeout ? T.states.errors.timeoutTitle : T.pills.error;
      var vDesc = isTimeout ? T.states.errors.timeoutDesc : T.states.errors.genericError;
      var hasUsb = Boolean(u && u.vid && u.vid !== "0000");

      var out = [
        renderHead(T.hero.eyebrowDiagnostic, (u && u.name) || vTitle, "", T.pills.error, "accent"),
        renderVerdict("warn", vTitle, vDesc)
      ];
      if (hasUsb && state.report) {
        out.push(renderTechDetails(state.report));
        out.push(h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-secondary",
          onclick: goToFinish
        }, [h("span", { text: T.buttons.continueToSend }), dom.iconArrow()]));
      }
      out.push(h("button", {
        type: "button",
        id: "btn-check-dac",
        className: "c-btn c-btn-primary",
        onclick: handleCheckDac
      }, [dom.iconDongle(), h("span", { text: T.buttons.checkAnotherDac })]));
      return out;
    }

    function renderStep2Block() {
      var mode = (state.classification && state.classification.step2Mode) || "unavailable";
      var reasonKey = (state.classification && state.classification.blockedReason) || "error";

      if (mode === "ready") {
        return h("div", { className: "verify-card", id: "step2-card" }, [
          h("div", { className: "verify-top" }, [
            h("div", null, [
              h("div", { className: "verify-head", text: T.states.read.step2Title }),
              h("div", { className: "verify-sub", text: T.states.read.step2Desc })
            ])
          ]),
          h("label", { className: "consent-row", htmlFor: "in-consent" }, [
            h("input", {
              type: "checkbox",
              id: "in-consent",
              checked: state.consentChecked,
              onchange: function (ev) {
                state.consentChecked = Boolean(ev && ev.target && ev.target.checked);
                if (!state.consentChecked || !state.consentError) return;
                state.consentError = "";
                render();
              }
            }),
            h("span", { text: T.states.read.step2ConsentLabel })
          ]),
          state.consentError ? h("div", { className: "consent-err", role: "alert", text: state.consentError }) : null,
          h("button", {
            type: "button",
            id: "btn-run-verify",
            className: "c-btn c-btn-secondary",
            onclick: handleStartVerify,
            text: T.buttons.checkWriteSafely
          })
        ]);
      }

      if (mode === "fiio-switch-user1") {
        return renderVerdict("warn", T.states.read.fiioSwitchUser1Title, T.states.read.fiioSwitchUser1Desc,
          h("button", {
            type: "button",
            id: "btn-recheck-fiio",
            className: "c-btn c-btn-secondary c-btn-compact",
            style: { marginTop: "10px" },
            onclick: handleCheckDac,
            text: T.buttons.checkDac
          })
        );
      }

      if (mode === "moondrop-gen1-readonly") {
        return renderVerdict("mute", T.states.read.moondropGen1ReadOnlyTitle, T.states.read.moondropGen1ReadOnlyDesc);
      }

      if (mode === "incomplete-bands") {
        return renderVerdict("warn", T.states.errors.incompleteBandsTitle, T.states.errors.incompleteBandsDesc);
      }

      if (reasonKey === "test-band-unchanged") return renderVerdict("mute", T.states.read.writeUnavailableTitle, "");
      var localizedReason = (T.states.read.blockedReasons && T.states.read.blockedReasons[reasonKey]) || reasonKey;
      return renderVerdict(
        "mute",
        T.states.read.writeUnavailableTitle,
        fmt(T.states.read.writeUnavailableDesc, { reason: localizedReason })
      );
    }

    function renderRead() {
      var u = (state.probeResult && state.probeResult.usb) || { vid: "0000", pid: "0000", name: "" };
      var p = (state.probeResult && state.probeResult.probe) || { family: "HID" };
      return [
        renderHead(
          u.maker || T.hero.eyebrowDiagnostic,
          u.name || (u.vid + ":" + u.pid),
          bandsRead(p) && state.classification.step2Mode !== "incomplete-bands" ? fmt(T.states.read.subKnown, { family: p.family }) : "",
          T.pills.readOk,
          "live"
        ),
        renderGraphBox(false),
        renderKnownFacts(state.report),
        renderStep2Block(),
        renderTechDetails(state.report),
        h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-primary",
          onclick: goToFinish
        }, [h("span", { text: T.buttons.sendReadOnlyReport }), dom.iconArrow()]),
        h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-ghost",
          onclick: resetToIdle,
          text: T.buttons.checkAnotherDac
        })
      ];
    }

    function renderVerifyingOrReplug() {
      var u = (state.probeResult && state.probeResult.usb) || { vid: "0000", pid: "0000", name: "" };
      var p = (state.probeResult && state.probeResult.probe) || { family: "HID" };
      var isReplug = state.phase === "replug";
      var pillLabel = isReplug ? T.pills.replug : T.pills.testing;
      var pillState = isReplug ? "accent" : "busy";
      var stepLabels = T.states.verifying.steps;
      var progress = state.verifyStep >= 4 && state.verifySession ? state.verifySession.result() : {};

      return [
        renderHead(
          u.maker || T.hero.eyebrowDiagnostic,
          u.name || (u.vid + ":" + u.pid),
          fmt(T.states.read.subKnown, { family: p.family }),
          pillLabel,
          pillState
        ),
        renderGraphBox(false),
        renderKnownFacts(state.report),
        h("div", { className: "verify-card" }, [
          h("div", { className: "verify-head", text: isReplug ? T.states.replug.title : T.states.verifying.title }),
          isReplug ? h("div", { className: "verify-sub", text: T.states.replug.desc }) : null,
          h("div", { className: "step-list" }, stepLabels.map(function (lbl, idx) {
            var n = idx + 1;
            var done = n < state.verifyStep && (n !== 3 || progress.readbackMatch === true) &&
              (n !== 4 || (progress.replugTested && progress.persistedAfterReplug !== null));
            var cls = done ? "done" : (n === state.verifyStep ? "active" : "");
            var sym = done ? "✓" : String(n);
            return h("div", { className: "step-item" + (cls ? " " + cls : "") }, [
              h("span", { className: "step-icon", text: sym }),
              h("span", { text: lbl })
            ]);
          })),
          isReplug && state.replugError ? h("div", { className: "consent-err", role: "alert", text: state.replugError }) : null,
          isReplug ? h("div", { className: "replug-actions" }, [
            h("button", {
              type: "button",
              id: "btn-replug-now",
              disabled: state.sessionBusy,
              className: "c-btn c-btn-primary c-btn-compact",
              style: { flex: "1" },
              onclick: handleReplugNow,
              text: T.buttons.replugNow
            }),
            h("button", {
              type: "button",
              id: "btn-skip-replug",
              disabled: state.sessionBusy,
              className: "c-btn c-btn-secondary c-btn-compact",
              onclick: handleSkipReplug,
              text: T.buttons.skipReplug
            })
          ]) : null,
          renderEmergencyRestoreBox()
        ])
      ];
    }

    function renderVerified() {
      var u = (state.probeResult && state.probeResult.usb) || { vid: "0000", pid: "0000", name: "" };
      var p = (state.probeResult && state.probeResult.probe) || { family: "HID" };
      var vr = state.verifyResult || {};
      var passed = vr.status === "passed" || vr.status === "ok";
      var skipped = vr.status === "skipped";
      var vTitle, vDesc, tone;
      if (passed) {
        tone = "ok";
        vTitle = T.states.verified.title;
        if (vr.replugTested && vr.persistedAfterReplug === true) vDesc = T.states.verified.descPersisted;
        else if (vr.replugTested && vr.persistedAfterReplug === false) vDesc = T.states.verified.descNotPersisted;
        else if (vr.replugTested) vDesc = fmt(T.states.finish.unplugTitle, { result: T.states.finish.unplugUnknown }) + " · " + T.states.verifying.restoreDone;
        else vDesc = T.states.verified.descSkippedReplug;
      } else if (skipped) {
        tone = "mute";
        vTitle = T.states.read.writeUnavailableTitle;
        vDesc = state.replugError;
      } else {
        tone = "warn";
        vTitle = failedTestLabel();
        vDesc = vr.status === "restore-mismatch" || needsRestore()
          ? T.states.verified.restoreMismatchDesc
          : (state.replugError || (vr.readbackMatch === false ? T.states.verified.readbackMismatchDesc : ""));
      }

      return [
        renderHead(
          u.maker || T.hero.eyebrowDiagnostic,
          u.name || (u.vid + ":" + u.pid),
          skipped ? "" : fmt(T.states.read.subKnown, { family: p.family }),
          passed ? T.pills.verified : skipped ? T.pills.blocked : T.pills.captured,
          passed ? "live" : "accent"
        ),
        renderGraphBox(false),
        renderKnownFacts(state.report),
        renderVerdict(tone, vTitle, vDesc),
        renderEmergencyRestoreBox(),
        renderTechDetails(state.report),
        h("button", {
          type: "button",
          id: "btn-continue-send",
          className: "c-btn c-btn-primary",
          disabled: state.sessionBusy,
          onclick: goToFinish
        }, [
          h("span", { text: passed ? T.buttons.sendVerifiedReport : T.buttons.continueToSend }),
          dom.iconArrow()
        ]),
        h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-ghost",
          disabled: state.sessionBusy || needsRestore(),
          onclick: skipped ? handleCheckDac : resetToIdle,
          text: skipped ? T.buttons.checkDac : T.buttons.checkAnotherDac
        })
      ];
    }

    function renderAnswerRows(reportObj) {
      var a = reportObj && reportObj.answers;
      if (!a) return null;
      var F = T.states.finish;
      var cells = [];
      if (a.model) cells.push({ k: F.answerRowModel, v: a.model });
      if (a.makerApp) cells.push({ k: F.answerRowMaker, v: a.makerApp });
      if (a.tone) cells.push({ k: F.answerRowTone, v: a.tone === "none" ? F.answerToneNone : fmt(F.answerToneQuieter, { hz: a.tone }) });
      return cells.length ? h("div", { id: "report-answers" }, [renderFactStrip(cells)]) : null;
    }

    function renderNotReadVerdict(reportObj) {
      var text = notReadText(reportObj);
      return text ? h("div", { id: "report-not-read" }, [renderVerdict("mute", "", text)]) : null;
    }

    function issueLink(number) {
      return h("a", { href: "https://github.com/Chronosauros/contour/issues/" + number, rel: "noopener", target: "_blank", text: "#" + number });
    }

    function currentNotice() {
      var m = state.lookup && state.lookup.status === "done" ? state.lookup.match : null;
      return chooseNotice(state.report, state.fromApp, m, probeApi);
    }

    // The one notice above the SEND button: the DAC is already supported, or its issue exists (open / completed), or it was closed as not planned.
    function renderNoticeNodes() {
      var n = currentNotice();
      var F = T.states.finish;
      if (!n) return [];
      if (n.kind === "supported") {
        return [renderVerdict("ok", "", "", h("div", { className: "verdict-desc" }, [
          h("strong", { text: F.noticeSupportedLead }),
          F.noticeSupportedBefore,
          h("a", { href: "/install/", text: F.noticeSupportedLinkText }),
          F.noticeSupportedAfter
        ]))];
      }
      var before = n.kind === "notPlanned" ? F.noticeNotPlannedBefore : F.noticeReportedBefore;
      var after = n.kind === "notPlanned" ? F.noticeNotPlannedAfter : F.noticeReportedAfter;
      return [renderVerdict("warn", "", "", h("div", { className: "verdict-desc" }, [before, issueLink(n.number), after]))];
    }

    function refreshNotice() {
      var box = doc.getElementById("report-notice");
      if (!box || state.phase !== "finish") return;
      clearNode(box);
      renderNoticeNodes().forEach(function (node) { box.appendChild(node); });
      var installOffered = Boolean(doc.getElementById("link-install-contour"));
      if (((currentNotice() || {}).kind === "supported") !== installOffered) render();
    }

    /** The device list has loaded, or failed to: the button wakes up, and a report opened meanwhile gets its notice. */
    function catalogSettled(ok) {
      if (!ok) state.idleNotice = T.states.idle.catalogError;
      if (shownView === null) return;
      if (state.phase === "idle" || state.phase === "incomplete") render();
      else refreshNotice();
    }

    // Once per report. A failed lookup still leaves the final decision to POST.
    function ensureLookup() {
      var r = state.report;
      if (!r || !r.usb || !fetchFn) return;
      var key = r.usb.vid + ":" + r.usb.pid + "|" + r.usb.name;
      if (state.lookup && state.lookup.key === key) return;
      var entry = { key: key, status: "pending", match: null };
      state.lookup = entry;
      var url = API_ENDPOINT + "?usb=" + encodeURIComponent(r.usb.vid + ":" + r.usb.pid) + "&name=" + encodeURIComponent(r.usb.name || "");
      var request;
      try { request = Promise.resolve(fetchFn(url, { method: "GET", headers: { Accept: "application/json" } })); } catch (e) { entry.status = "failed"; return; }
      request.then(function (res) {
        if (!res || !res.ok) throw new Error("lookup");
        return res.json();
      }).then(function (data) {
        if (state.lookup !== entry || entry.rejected) return;
        entry.status = "done";
        if (data && data.rejected) {
          entry.rejected = data.rejected;
          if (state.phase === "finish") render();
          return;
        }
        var m = data && data.match;
        entry.match = m && typeof m === "object" ? { number: m.number, state: m.state, reason: m.reason === undefined ? null : m.reason } : null;
        refreshNotice();
      }).catch(function () {
        if (state.lookup === entry) entry.status = "failed";
      });
    }

    function renderRejection(rejected) {
      var url = isSafeGithubUrl(rejected.issueUrl) ? rejected.issueUrl : "";
      return [
        h("div", { className: "inst-title-group" }, [
          h("h1", { className: "inst-title", id: "add-title", tabIndex: -1, text: T.states.finish.rejectedTitle }),
          h("p", { className: "inst-sub", text: rejected.reason })
        ]),
        h("div", { className: "sent-issue-group" }, [
          h("div", { className: "sent-issue-lead", text: T.states.finish.rejectedPrompt }),
          url ? h("a", { className: "issue-link-card", href: url, rel: "noopener", target: "_blank" }, [
            h("strong", { text: url.replace(/^https:\/\//, "") })
          ]) : null
        ])
      ];
    }

    function renderFinishActions() {
      var supportedNotice = (currentNotice() || {}).kind === "supported";
      var submitLabel = state.sending
        ? T.buttons.sending
        : (isVerifiedPass() ? T.buttons.sendVerifiedReport : T.buttons.sendReport);
      return [
        supportedNotice ? h("a", {
          id: "link-install-contour",
          className: "c-btn c-btn-primary",
          href: "/install/",
          text: T.states.finish.noticeInstall
        }) : null,
        // While sending the button stays focusable (aria-disabled); handleSubmitReport ignores a second press.
        h("button", {
          type: "submit",
          id: "btn-submit-report",
          className: supportedNotice ? "c-btn c-btn-secondary" : "c-btn c-btn-primary",
          disabled: state.sessionBusy,
          "aria-disabled": state.sending ? "true" : undefined
        }, supportedNotice
          ? [h("span", { text: state.sending ? T.buttons.sending : T.states.finish.noticeSendAnyway })]
          : [h("span", { text: submitLabel }), dom.iconArrow()]),
        !state.fromApp ? h("button", {
          type: "button",
          id: "btn-back-scan",
          className: "c-btn c-btn-ghost",
          disabled: state.sending || state.sessionBusy,
          onclick: function () {
            state.networkError = "";
            if (state.verifyResult) state.phase = "verified";
            else if (state.classification) state.phase = state.classification.phase;
            else state.phase = "idle";
            render();
          },
          text: T.buttons.backToScan
        }) : null
      ];
    }

    function renderFinish() {
      ensureLookup();
      if (state.lookup && state.lookup.rejected) return renderRejection(state.lookup.rejected);
      var r = state.report || { usb: { vid: "0000", pid: "0000", name: "", eqControl: "HID" }, probe: { family: "none", frames: [] }, env: {} };
      var u = r.usb;
      var p = activeProbe(r);
      var verified = isVerifiedPass();
      var known = Boolean(p.family && p.family !== "none");
      var bandCount = bandsRead(p);

      var subtitle = known
        ? fmt(verified ? T.states.finish.subKnownVerified : T.states.finish.subKnownReadOnly, {
            family: p.family + (p.firmware ? (/^v/i.test(p.firmware) ? " " + p.firmware : " v" + p.firmware) : ""),
            bandCount: bandCount
          })
        : fmt(T.states.finish.subUnknown, { vid: u.vid, pid: u.pid, eqControl: u.eqControl || "HID" });
      subtitle = failedTestLabel() || subtitle;
      if (r.replug && !r.replug.after) subtitle = T.states.finish.unplugAfterNone;

      return [
        state.fromApp ? h("div", { className: "handoff-banner", id: "app-handoff-banner" }, [
          h("span", { className: "pill-badge accent", text: T.hero.appBannerBadge }),
          h("span", { text: T.hero.appBannerText })
        ]) : null,
        renderHead(
          verified ? T.states.finish.eyebrowVerified : T.states.finish.eyebrow,
          u.name || (u.vid + ":" + u.pid),
          subtitle,
          verified ? T.pills.verified : T.pills.ready,
          verified ? "live" : "accent"
        ),
        hasKnownLiveCurve() ? renderGraphBox(true) : null,
        known ? renderKnownFacts(r) : renderFactStrip([
          { k: T.rows.usbId, v: u.vid + ":" + u.pid },
          { k: T.rows.eq, v: u.eqControl || "HID" },
          { k: state.fromApp ? T.rows.contour : T.rows.browser, v: state.fromApp ? ((r.env && (r.env.ver || r.env.app)) || "App") : ((r.env && r.env.browser) || "Web") }
        ]),
        renderReplugVerdict(r),
        state.fromApp ? renderAnswerRows(r) : null,
        h("form", {
          id: "add-finish-form",
          className: "field-stack",
          autocomplete: "off",
          onsubmit: function (ev) {
            if (ev && typeof ev.preventDefault === "function") ev.preventDefault();
            handleSubmitReport();
          }
        }, [
          !state.fromApp ? h("div", { className: "field" }, [
            h("label", { htmlFor: "in-answer-model" }, [
              h("span", { text: T.states.finish.answerModelLabel }),
              h("span", { className: "field-badge", text: T.states.finish.answerModelBadge })
            ]),
            h("input", {
              type: "text",
              id: "in-answer-model",
              maxLength: 80,
              autocomplete: "off",
              placeholder: T.states.finish.answerModelPlaceholder,
              value: state.answerModel,
              oninput: function (ev) { state.answerModel = ev && ev.target ? ev.target.value : ""; }
            })
          ]) : null,
          !state.fromApp ? h("div", { className: "field" }, [
            h("label", { htmlFor: "in-answer-maker" }, [
              h("span", { text: T.states.finish.answerMakerLabel }),
              h("span", { className: "field-badge", text: T.states.finish.answerMakerBadge })
            ]),
            h("input", {
              type: "text",
              id: "in-answer-maker",
              maxLength: 80,
              autocomplete: "off",
              placeholder: T.states.finish.answerMakerPlaceholder,
              value: state.answerMaker,
              oninput: function (ev) { state.answerMaker = ev && ev.target ? ev.target.value : ""; }
            })
          ]) : null,
          renderNotReadVerdict(r),
          h("div", { className: "field" }, [
            h("label", { htmlFor: "in-credit" }, [
              h("span", { text: T.states.finish.creditLabel }),
              h("span", { className: "field-badge", text: T.states.finish.creditBadge })
            ]),
            h("input", {
              type: "text",
              id: "in-credit",
              maxLength: 40,
              autocomplete: "off",
              placeholder: T.states.finish.creditPlaceholder,
              value: state.credit,
              oninput: function (ev) { state.credit = ev && ev.target ? ev.target.value : ""; }
            }),
            h("div", { className: "field-hint", text: T.states.finish.creditHint })
          ]),
          h("div", { className: "field" }, [
            h("label", { htmlFor: "in-contact" }, [
              h("span", { text: T.states.finish.contactLabel }),
              h("span", { className: "field-badge priv", text: T.states.finish.contactBadge })
            ]),
            h("input", {
              type: "text",
              id: "in-contact",
              maxLength: 120,
              autocomplete: "off",
              placeholder: T.states.finish.contactPlaceholder,
              value: state.contact,
              oninput: function (ev) { state.contact = ev && ev.target ? ev.target.value : ""; }
            }),
            h("div", { className: "field-hint", text: T.states.finish.contactHint })
          ]),
          h("div", { className: "add-trap", "aria-hidden": "true" }, [
            h("label", null, [
              "Website",
              h("input", {
                type: "text",
                id: "in-website",
                name: "website",
                tabIndex: -1,
                autocomplete: "off",
                value: state.trap,
                oninput: function (ev) { state.trap = ev && ev.target ? ev.target.value : ""; }
              })
            ])
          ]),
          state.networkError ? h("div", { id: "send-error" }, [renderVerdict("warn", state.networkError, "", null, "alert")]) : null,
          renderTechDetails(r),
          h("div", { id: "report-notice" }, renderNoticeNodes()),
          h("div", { id: "report-actions", className: "action-stack" }, renderFinishActions())
        ])
      ];
    }

    function renderSent() {
      var res = state.sentResponse || {};
      var r = state.report || { usb: { vid: "0000", pid: "0000", name: "" } };
      var u = r.usb || { vid: "0000", pid: "0000", name: "" };

      if (res.test === true) {
        var previewNodes = [
          h("div", { className: "sent-top" }, [
            h("div", { className: "sent-check" }, [dom.iconCheck()]),
            renderPill(T.pills.sent, "accent")
          ]),
          h("div", null, [
            h("h1", { className: "inst-title", id: "add-title", tabIndex: -1, text: T.states.sent.head }),
            h("p", { className: "inst-sub", text: T.states.sent.testMode })
          ]),
          renderVerdict("warn", T.states.sent.testMode, T.states.sent.testModeContactNote),
          h("div", { className: "c-well test-preview", id: "test-mode-preview" }, [
            typeof res.title === "string" ? h("div", { className: "tech-kv" }, [
              h("span", { text: T.states.sent.testModeTitleLabel }),
              h("span", { text: res.title })
            ]) : null,
            typeof res.body === "string" ? h("pre", { className: "tech-pre", text: res.body }) : null,
            res.contactPreview && typeof res.contactPreview === "object" ? h("div", { className: "contact-preview" }, [
              h("div", { className: "tech-kv" }, [
                h("span", { text: "Private repo" }),
                h("span", { text: String(res.contactPreview.repo || "Chronosauros/contour-dev") })
              ]),
              typeof res.contactPreview.title === "string" ? h("div", { className: "tech-kv" }, [
                h("span", { text: T.states.sent.testModeTitleLabel }),
                h("span", { text: res.contactPreview.title })
              ]) : null,
              typeof res.contactPreview.body === "string" ? h("pre", { className: "tech-pre", text: res.contactPreview.body }) : null
            ]) : null
          ])
        ];
        if (hasWebHid()) {
          previewNodes.push(h("button", {
            type: "button",
            id: "btn-reset",
            className: "c-btn c-btn-secondary",
            disabled: state.sessionBusy || needsRestore(),
            onclick: resetToIdle,
            text: T.buttons.checkAnotherDac
          }));
        }
        return [h("div", { className: "sent-box" }, previewNodes)];
      }

      var issueUrl = isSafeGithubUrl(res.url) ? res.url : "";
      var displayUrl = issueUrl ? issueUrl.replace(/^https:\/\//, "") : "";
      var subMeta = u.vid + ":" + u.pid + (state.submittedCredit ? " · " + state.submittedCredit : "");

      var contactVerdict;
      if (state.submittedContact) {
        if (res.contactSaved === true) {
          contactVerdict = renderVerdict("ok", T.states.sent.contactSavedTrueTitle, T.states.sent.contactSavedTrueDesc);
        } else {
          contactVerdict = renderVerdict("warn", T.states.sent.contactSavedFalseWithContactTitle, T.states.sent.contactSavedFalseWithContactDesc);
        }
      } else {
        contactVerdict = renderVerdict("mute", T.states.sent.contactSavedFalseNoContactTitle, T.states.sent.contactSavedFalseNoContactDesc);
      }

      var children = [
        h("div", { className: "sent-top" }, [
          h("div", { className: "sent-check" }, [dom.iconCheck()]),
          renderPill(T.pills.sent, "live")
        ]),
        h("div", null, [
          h("h1", { className: "inst-title", id: "add-title", tabIndex: -1, text: T.states.sent.head }),
          h("p", { className: "inst-sub", text: failedTestLabel() || (isVerifiedPass() ? T.states.sent.subVerified : T.states.sent.subReadOnly) })
        ]),
        h("div", { className: "sent-issue-group" }, [
          h("div", { className: "sent-issue-lead", text: res.duplicate ? T.states.sent.duplicate : T.states.sent.yourReport }),
          issueUrl ? h("a", {
            className: "issue-link-card",
            id: "sent-issue-link",
            href: issueUrl,
            rel: "noopener",
            target: "_blank"
          }, [
            h("div", null, [
              h("strong", { text: displayUrl }),
              h("span", { text: subMeta + " · " + T.states.sent.replies })
            ]),
            dom.iconArrow()
          ]) : null
        ]),
        contactVerdict,
        h("div", { className: "sent-mail-line" }, [
          h("span", { text: T.states.sent.contactBefore }),
          h("a", { href: "mailto:chronosaur@soundblooms.com", text: "chronosaur@soundblooms.com" }),
          h("span", { text: T.states.sent.contactAfter })
        ])
      ];

      if (hasWebHid()) {
        children.push(h("button", {
          type: "button",
          id: "btn-reset",
          className: "c-btn c-btn-secondary",
          disabled: state.sessionBusy || needsRestore(),
          onclick: resetToIdle,
          text: T.buttons.checkAnotherDac
        }));
      }

      return [h("div", { className: "sent-box" }, children)];
    }

    var shownView = null;    // the step on screen
    var owedFocus = "";      // a control that was disabled while it had the focus

    function inUpload() {
      return state.phase === "upload" || (state.phase === "incomplete" && uploadMode());
    }

    /** One view = one step with one set of data. A new view gets the focus on its heading, a repeated one keeps what did not change. */
    function currentView() {
      if (inUpload()) return "upload";
      var rejected = state.phase === "finish" && state.lookup && state.lookup.rejected;
      return state.phase + (rejected ? " rejected " : " ") + reportGeneration;
    }

    /** What a screen reader hears after a step: the new status only, never the whole card. */
    function announce(text) {
      if (statusLine && statusLine.textContent !== text) statusLine.textContent = text;
    }

    function statusText() {
      if (state.phase === "idle") return state.idleNotice;
      if (state.phase === "reading") return T.states.reading.verdictTitle;
      if (state.phase === "verifying") return T.states.verifying.steps[state.verifyStep - 1] || "";
      if (state.phase === "replug") return T.states.replug.title;
      if (state.phase === "finish" && state.sending) return T.buttons.sending;
      if (state.phase === "finish" && state.networkError) return "";   // the error is an alert of its own
      return pillShown;
    }

    /** Replaces only what differs. Controls are replaced whole, because their handlers belong to the text on them. */
    function patchChildren(parent, next) {
      var old = Array.prototype.slice.call(parent.childNodes);
      var head = 0, tail = 0, i;
      while (head < old.length && head < next.length && old[head].isEqualNode(next[head])) head++;
      while (tail < old.length - head && tail < next.length - head &&
        old[old.length - 1 - tail].isEqualNode(next[next.length - 1 - tail])) tail++;
      var oldMid = old.slice(head, old.length - tail);
      var newMid = next.slice(head, next.length - tail);
      if (oldMid.length === newMid.length) {
        for (i = 0; i < newMid.length; i++) {
          var a = oldMid[i], b = newMid[i];
          if (a.isEqualNode(b)) continue;
          if (/^(DIV|FORM|DETAILS)$/.test(a.nodeName) && a.cloneNode(false).isEqualNode(b.cloneNode(false)))
            patchChildren(a, Array.prototype.slice.call(b.childNodes));
          else parent.replaceChild(b, a);
        }
        return;
      }
      oldMid.forEach(function (node) { parent.removeChild(node); });
      var before = tail ? old[old.length - tail] : null;
      newMid.forEach(function (node) { parent.insertBefore(node, before); });
    }

    function focusStep() {
      var target = doc.getElementById(state.phase === "replug" ? "btn-replug-now" : "add-title");
      if (target && !target.disabled && typeof target.focus === "function") target.focus({ preventScroll: true });
    }

    /** A new step starts in view: its heading, or the button the step waits for. */
    function scrollToStep() {
      var replug = state.phase === "replug";
      var target = doc.getElementById(replug ? "btn-replug-now" : "add-title");
      if (!target || typeof target.scrollIntoView !== "function") return;
      var box = target.getBoundingClientRect();
      if (box.top >= 0 && box.bottom <= win.innerHeight) return;
      (replug ? target : card).scrollIntoView({ block: replug ? "center" : "start", behavior: "instant" });
    }

    function render() {
      if (!card) return;
      var active = doc.activeElement;
      var inside = Boolean(active && typeof card.contains === "function" && card.contains(active));
      var nowhere = !active || active === doc.body;
      var focusId = inside ? active.id : nowhere ? owedFocus : "";
      owedFocus = "";
      pillShown = "";
      var nodes;
      if (inUpload()) nodes = renderUpload();
      else if (state.phase === "noWebHid") nodes = renderNoWebHid();
      else if (state.phase === "incomplete") nodes = renderIncomplete();
      else if (state.phase === "reading") nodes = renderReading();
      else if (state.phase === "alreadySupported") nodes = renderAlreadySupported();
      else if (state.phase === "blocked") nodes = renderBlocked();
      else if (state.phase === "plainAdapter") nodes = renderPlainAdapter();
      else if (state.phase === "unknownChip") nodes = renderUnknownChip();
      else if (state.phase === "noAnswer") nodes = renderNoAnswer();
      else if (state.phase === "error") nodes = renderError();
      else if (state.phase === "read") nodes = renderRead();
      else if (state.phase === "verifying" || state.phase === "replug") nodes = renderVerifyingOrReplug();
      else if (state.phase === "verified") nodes = renderVerified();
      else if (state.phase === "finish") nodes = renderFinish();
      else if (state.phase === "sent") nodes = renderSent();
      else nodes = renderIdle();

      if (needsRestore() && (state.phase === "finish" || state.phase === "sent")) nodes.unshift(renderEmergencyRestoreBox());
      nodes = nodes.filter(Boolean);

      var view = currentView();
      var first = shownView === null;
      var sameView = view === shownView;
      shownView = view;
      if (sameView && typeof card.isEqualNode === "function") patchChildren(card, nodes);
      else {
        clearNode(card);
        for (var i = 0; i < nodes.length; i++) card.appendChild(nodes[i]);
      }

      if (sameView) {
        if ((inside && doc.activeElement !== active) || (nowhere && focusId)) {
          var again = doc.getElementById(focusId || "add-title");
          if (again && again.disabled) owedFocus = focusId;
          else if (again && typeof again.focus === "function") again.focus({ preventScroll: true });
        }
      } else if (!first) {
        if (inside || nowhere) focusStep();
        scrollToStep();
      }
      var line = statusText();
      if (!first && !(sameView && line === pillShown)) announce(line);
      scheduleRedraw();
    }

    /* ---------- Async Action Handlers ---------- */

    var hashRequest = 0;
    var reportGeneration = 0;

    function needsRestore() {
      var session = state.verifySession;
      return Boolean(session && session.needsRestore());
    }

    function warnBeforeUnload(ev) {
      if (!needsRestore()) return;
      ev.preventDefault();
      ev.returnValue = true;
    }

    // Take the lock before the first await, including the chooser. Only recovery actions may
    // enter with a pending backup, and the result is published before the lock is released.
    function sessionOperation(action, recovery) {
      return async function () {
        if (state.sessionBusy || needsRestore() !== Boolean(recovery)) return;
        hashRequest++;
        state.sessionBusy = true;
        try {
          await action();
        } finally {
          state.sessionBusy = false;
          if (state.phase === "replug" || state.phase === "verified" || state.phase === "finish" || state.phase === "sent") render();
        }
      };
    }

    async function closeActiveSessionSafely() {
      if (needsRestore()) return;
      if (state.verifySession) {
        if (win && win.removeEventListener) win.removeEventListener("beforeunload", warnBeforeUnload);
        try {
          if (typeof state.verifySession.close === "function") await state.verifySession.close();
        } catch (e) { /* ignore */ }
        state.verifySession = null;
      }
    }

    function clearSubmission() {
      reportGeneration++;
      state.networkError = "";
      state.sending = false;
      state.sentResponse = null;
      state.lookup = null;
      state.copiedJson = false;
    }

    var resetToIdle = sessionOperation(async function () {
      await closeActiveSessionSafely();
      if (win && win.history && typeof win.history.replaceState === "function" && win.location && win.location.hash) {
        try { win.history.replaceState(null, "", win.location.pathname + win.location.search); } catch (e) { /* ignore */ }
      }
      state.fromApp = false;
      state.fromVersion = null;
      state.siblings = [];
      state.probeResult = null;
      state.classification = null;
      state.report = null;
      state.verifyResult = null;
      state.verifyStep = 0;
      state.testMix = 0;
      state.consentChecked = false;
      state.consentError = "";
      state.replugError = "";
      state.restoreNotice = "";
      state.idleNotice = "";
      clearSubmission();
      state.answerModel = "";
      state.answerMaker = "";
      state.techOpen = false;
      state.phase = hasWebHid() ? "idle" : "noWebHid";
      render();
    });

    function goToFinish() {
      if (state.sessionBusy) return;
      state.networkError = "";
      state.phase = "finish";
      render();
    }

    var handleCheckDac = sessionOperation(async function () {
      if (!hasWebHid() || !probeApi || typeof probeApi.probeDevice !== "function") {
        state.phase = "noWebHid";
        render();
        return;
      }
      if (catalogReady && !(await catalogReady)) {
        state.phase = "idle";
        state.idleNotice = T.states.idle.catalogError;
        render();
        return;
      }
      announce("");
      var picked = null;
      try {
        picked = await nav.hid.requestDevice({ filters: [] });
      } catch (e) { /* the same as nothing chosen */ }
      if (!picked || !picked.length) {
        // The prompt was closed: a finished scan stays on screen and can still be sent.
        if (state.phase === "idle") {
          state.idleNotice = T.states.idle.noneChosen;
          render();
        } else announce(T.states.idle.noneChosen);
        return;
      }
      await closeActiveSessionSafely();
      state.idleNotice = "";
      state.consentChecked = false;
      state.consentError = "";
      state.verifyResult = null;
      state.testMix = 0;

      var siblings = collectSiblingDevices(picked);
      state.siblings = siblings;
      var chosenPreview = (typeof probeApi.selectHidDevice === "function" ? probeApi.selectHidDevice(siblings) : siblings[0]) || siblings[0];
      if (!state.probeResult || state.probeResult.device !== chosenPreview) {
        state.answerModel = "";
        state.answerMaker = "";
      }
      state.report = null;
      state.probeResult = { usb: { name: String((chosenPreview && chosenPreview.productName) || "") } };
      state.phase = "reading";
      render();

      var browserStr = await detectBrowserEnvAsync(nav);
      state.browserStr = browserStr;

      var result;
      try {
        result = await probeApi.probeDevice(siblings);
      } catch (err) {
        result = {
          outcome: "error",
          reason: err && err.message ? String(err.message) : "error",
          usb: { vid: "0000", pid: "0000", name: String((chosenPreview && chosenPreview.productName) || "").slice(0, 64), eqControl: "HID" },
          probe: { family: "none", frames: [] },
          canVerifyWrite: false,
          verifyBlockedReason: "error"
        };
      }
      loadProbeResult(result);
    });

    function loadProbeResult(result) {
      if (needsRestore()) return;
      clearSubmission();
      state.fromApp = false;
      state.probeResult = result;
      state.verifyResult = null;
      state.testMix = 0;
      state.classification = classifyProbeState(result);
      if (result && result.outcome !== "alreadySupported") {
        state.report = buildSafeReportFromProbe(result, state.browserStr, null, probeApi);
      } else {
        state.report = null;
      }
      state.phase = state.classification.phase;
      render();
    }

    var handleStartVerify = sessionOperation(async function () {
      if (state.phase !== "read" || state.classification.step2Mode !== "ready") return;
      if (!state.consentChecked) {
        state.consentError = T.states.read.step2ConsentRequired;
        render();
        var box = doc.getElementById("in-consent");
        if (box && typeof box.focus === "function") box.focus();
        return;
      }
      if (!probeApi || typeof probeApi.createVerifySession !== "function" || !state.probeResult || !state.probeResult.canVerifyWrite) {
        return;
      }
      state.consentError = "";
      state.replugError = "";
      state.restoreNotice = "";
      var devicesInput = state.probeResult.device || state.siblings;
      var session;
      try {
        session = probeApi.createVerifySession(devicesInput, state.probeResult, { consent: true });
      } catch (e) {
        state.consentError = e && e.message ? String(e.message) : T.states.errors.genericError;
        render();
        return;
      }

      state.verifySession = session;
      state.phase = "verifying";
      state.verifyStep = 1;
      state.testMix = 0;
      render();

      try {
        var backup = await session.backup();
        if (session.backupProbe) {
          state.probeResult = Object.assign({}, state.probeResult, { probe: session.backupProbe, backupSnapshot: backup });
          state.report = buildSafeReportFromProbe(state.probeResult, state.browserStr, null, probeApi);
        }
        state.verifyStep = 2;
        state.testMix = 1;
        render();

        if (win && win.addEventListener) win.addEventListener("beforeunload", warnBeforeUnload);
        await session.writeTestBand();
        state.verifyStep = 3;
        render();

        if (!await session.readBack()) return finishRestoreAndVerify(session);
        state.phase = "replug";
        state.verifyStep = 4;
      } catch (err) {
        session.setError(err);
        if (err && err.code === "slot-drift" && !needsRestore()) state.replugError = SLOT_CHANGED + ".";
        await finishRestoreAndVerify(session);
      }
    });

    function publishVerification(session) {
      state.testMix = 0;
      state.verifyResult = session.result();
      state.report = buildSafeReportFromProbe(state.probeResult, state.browserStr, state.verifyResult, probeApi);
      if (state.phase === "replug" && needsRestore()) state.verifyStep = 4;
      else if (state.phase !== "finish" && state.phase !== "sent") state.phase = "verified";
    }

    async function finishRestoreAndVerify(session, emergency) {
      if (needsRestore()) {
        if (!emergency) state.phase = "verifying";
        state.verifyStep = 5;
        state.testMix = 0;
        render();
        try {
          var ok = emergency ? await session.restoreOriginalEq() : await session.restore();
          state.restoreNotice = ok ? (emergency ? T.states.verifying.restoreDone : "") : T.states.verifying.restoreFailed;
        } catch (e) {
          state.restoreNotice = e && e.code === "slot-drift" ? T.states.replug.slotChanged : T.states.verifying.restoreFailed;
        }
      }
      await closeActiveSessionSafely();
      publishVerification(session);
    }

    var handleSkipReplug = sessionOperation(async function () {
      var session = state.verifySession;
      if (state.phase !== "replug") return;
      state.replugError = "";
      session.skipReplug();
      await finishRestoreAndVerify(session);
    }, true);

    var handleReplugNow = sessionOperation(async function () {
      var session = state.verifySession;
      if (state.phase !== "replug" || !hasWebHid()) return;
      state.replugError = "";
      render();
      var filters = [];
      if (state.probeResult && state.probeResult.vid && state.probeResult.pid) {
        filters.push({ vendorId: state.probeResult.vid, productId: state.probeResult.pid });
      }
      var picked;
      try {
        picked = await nav.hid.requestDevice({ filters: filters });
      } catch (e) {
        return;
      }
      if (!picked || !picked.length) return;
      var replugSiblings = collectSiblingDevices(picked);

      try {
        await session.replug(function () { return replugSiblings; });
      } catch (err) {
        if (err && err.code === "replug-mismatch") {
          state.replugError = T.states.replug.wrongDevice;
          return;
        }
        if (err && err.code === "slot-drift") {
          state.replugError = T.states.replug.slotChanged;
          state.restoreNotice = state.replugError;
          state.phase = "verified";
          session.setError(err);
          publishVerification(session);
          return;
        }
        session.setError(err);
      }
      await finishRestoreAndVerify(session);
    }, true);

    var handleEmergencyRestore = sessionOperation(async function () {
      var session = state.verifySession;
      if (typeof session.restoreOriginalEq === "function") await finishRestoreAndVerify(session, true);
    }, true);

    /** The error stands above the buttons and can be off screen on a phone. */
    function showSendError() {
      render();
      var error = doc.getElementById("send-error");
      if (error && typeof error.scrollIntoView === "function") error.scrollIntoView({ block: "nearest", behavior: "instant" });
    }

    async function handleSubmitReport() {
      if (!state.report || state.sessionBusy || state.sending || !fetchFn || (state.lookup && state.lookup.rejected)) return;
      var submittedGeneration = reportGeneration;
      state.sending = true;
      state.networkError = "";
      render();
      var lookup = state.lookup;

      var cleanReport = probeApi && typeof probeApi.stripPii === "function"
        ? probeApi.stripPii(state.report)
        : JSON.parse(JSON.stringify(state.report));
      delete cleanReport.credit;
      delete cleanReport.contact;
      if (!state.fromApp) {
        var typed = { model: state.answerModel, makerApp: state.answerMaker };
        var answers = probeApi && typeof probeApi.cleanAnswers === "function" ? probeApi.cleanAnswers(typed) : undefined;
        if (answers) cleanReport.answers = answers;
        else delete cleanReport.answers;
      }

      var creditTrim = String(state.credit || "").trim().slice(0, 40);
      var contactTrim = String(state.contact || "").trim().slice(0, 120);
      var payload = {
        report: cleanReport,
        credit: creditTrim,
        contact: contactTrim,
        website: String(state.trap || "")
      };

      try {
        var post = {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(payload)
        };
        if (win && win.AbortSignal && win.AbortSignal.timeout) post.signal = win.AbortSignal.timeout(SEND_TIMEOUT_MS);
        var res = await fetchFn(API_ENDPOINT, post);
        var data = null;
        try { data = await res.json(); } catch (eJson) {
          if (eJson && eJson.name === "TimeoutError") throw eJson;
          data = null;
        }
        if (reportGeneration !== submittedGeneration) return;

        if (!res.ok || !data) {
          var errCode = data && typeof data.error === "string" ? data.error : "";
          if (res.status === 422 && errCode === "device_rejected") {
            if (state.lookup === lookup) {
              if (!lookup) state.lookup = { key: state.report.usb.vid + ":" + state.report.usb.pid + "|" + state.report.usb.name, status: "done", match: null };
              state.lookup.rejected = data;
            }
          } else if (res.status === 429 || errCode === "rate") state.networkError = T.states.networkErrors.rateLimited;
          else if (res.status === 413 || errCode === "too_large") state.networkError = T.states.networkErrors.payloadTooLarge;
          else if (errCode === "bad_credit") state.networkError = T.states.networkErrors.badCredit;
          else state.networkError = T.states.networkErrors.sendFailed;
          state.sending = false;
          showSendError();
          return;
        }

        if (data.test === true) {
          state.submittedCredit = creditTrim;
          state.submittedContact = contactTrim;
          state.sentResponse = data;
          state.sending = false;
          state.phase = "sent";
          render();
          return;
        }

        if (isSafeGithubUrl(data.url)) {
          state.submittedCredit = creditTrim;
          state.submittedContact = contactTrim;
          state.sentResponse = {
            url: data.url,
            duplicate: data.duplicate === true,
            contactSaved: data.contactSaved === true
          };
          state.sending = false;
          state.phase = "sent";
          render();
          return;
        }

        state.networkError = T.states.networkErrors.sendFailed;
        state.sending = false;
        showSendError();
      } catch (netErr) {
        if (reportGeneration !== submittedGeneration) return;
        state.networkError = netErr && netErr.name === "TimeoutError" ? T.states.networkErrors.timedOut : T.states.networkErrors.offline;
        state.sending = false;
        showSendError();
      }
    }

    /* ---------- Initialization & Hash Handoff ---------- */

    function uploadMode() {
      return !!(win && win.location && /(?:^\?|&)upload=1(?:&|$)/.test(win.location.search || ""));
    }

    async function loadReportFile(file) {
      if (state.sessionBusy || needsRestore()) return;
      var request = ++hashRequest;
      var checked;
      try {
        if (!file || !/^contour-report-[\w-]+(?: ?\((?:[1-9]|[12][0-9]|3[0-2])\))?\.json$/i.test(file.name) || file.size > 256 * 1024)
          throw new Error("Invalid report file");
        var text = await new Promise(function (resolve, reject) {
          var reader = new win.FileReader();
          reader.onerror = reader.onabort = reject;
          reader.onload = function () { resolve(reader.result); };
          reader.readAsText(file, "UTF-8");
        });
        var raw = probeApi.stripPii(JSON.parse(text));
        if (raw.src !== "app") throw new Error("Invalid report source");
        checked = probeApi.validateReport(raw);
      } catch (e) {
        checked = { ok: false };
      }
      state.wrongFile = !checked.ok;
      return showHandoff(request, checked);
    }

    function holdsFile(ev) {
      var types = ev.dataTransfer && ev.dataTransfer.types;
      return Boolean(types) && Array.prototype.indexOf.call(types, "Files") >= 0;
    }

    // A file dropped beside the small button would otherwise open in the browser instead of the page.
    function catchDrop(ev) {
      if (!inUpload() || !holdsFile(ev) || (ev.target && ev.target.id === "in-report-file")) return;
      ev.preventDefault();
      if (ev.type === "drop" && ev.dataTransfer.files[0]) loadReportFile(ev.dataTransfer.files[0]);
    }

    async function startFromHashOrBrowser(explicitHash) {
      if (state.sessionBusy || needsRestore()) return state;
      var request = ++hashRequest;
      syncThemeButton();
      var hash = explicitHash !== undefined ? String(explicitHash) : String((win && win.location && win.location.hash) || "");

      // The first screen does not need the device list; catalogSettled adds what depends on it.
      var decoded = hash.length >= 2 && probeApi && typeof probeApi.decodeFragment === "function"
        ? await probeApi.decodeFragment(hash) : null;
      if (request === hashRequest) state.wrongFile = false;
      showHandoff(request, decoded);
      if (catalogReady) await catalogReady;
      return state;
    }

    function showHandoff(request, decoded) {
      if (request !== hashRequest || state.sessionBusy || needsRestore()) return state;
      clearSubmission();
      state.report = null;
      state.verifyResult = null;
      state.probeResult = null;
      if (decoded === null) {
        state.phase = uploadMode() ? "upload" : hasWebHid() ? "idle" : "noWebHid";
      } else if (!decoded.ok || !decoded.report) {
        state.phase = "incomplete";
      } else {
        state.fromApp = true;
        state.fromVersion = decoded.fromVersion || 2;
        state.report = decoded.report;
        state.verifyResult = decoded.report.verify || null;
        if (decoded.credit && !state.credit) state.credit = String(decoded.credit).slice(0, 40);
        state.phase = "finish";
      }
      render();
      return state;
    }

    // site.js owns data-mode. Repaint the canvas without rebuilding the form or probe session, also when the system theme changes.
    if (win && win.MutationObserver) {
      new win.MutationObserver(scheduleRedraw).observe(doc.documentElement, { attributes: true, attributeFilter: ["data-mode"] });
    } else if (siteTheme) siteTheme.addEventListener("click", scheduleRedraw);
    if (doc.fonts && doc.fonts.ready) doc.fonts.ready.then(scheduleRedraw);   // the axis labels
    if (themeBtn) {
      themeBtn.addEventListener("click", toggleTheme);
      syncThemeButton();
    }
    if (win && typeof win.addEventListener === "function") {
      win.addEventListener("resize", scheduleRedraw);
      win.addEventListener("hashchange", function () {
        // An ordinary #anchor is not a report link and leaves the scan alone.
        if (/(^#|&)(v|d)=/.test(win.location.hash)) startFromHashOrBrowser();
      });
      win.addEventListener("dragover", catchDrop);
      win.addEventListener("drop", catchDrop);
    }

    var readyPromise = options.autoStart ? startFromHashOrBrowser() : Promise.resolve(state);

    return {
      state: state,
      ready: readyPromise,
      start: startFromHashOrBrowser,
      render: render,
      loadProbeResult: function (result) {
        if (state.sessionBusy || needsRestore()) return;
        hashRequest++;
        loadProbeResult(result);
      },
      checkDac: handleCheckDac,
      startVerify: handleStartVerify,
      replugNow: handleReplugNow,
      skipReplug: handleSkipReplug,
      emergencyRestore: handleEmergencyRestore,
      submitReport: handleSubmitReport,
      reset: resetToIdle,
      toggleTheme: toggleTheme
    };
  }

  return {
    I18N: I18N,
    fmt: fmt,
    isSafeGithubUrl: isSafeGithubUrl,
    safeDeviceHref: safeDeviceHref,
    formatSlotText: formatSlotText,
    formatReplugSummary: formatReplugSummary,
    notReadReason: notReadReason,
    notReadText: notReadText,
    chooseNotice: chooseNotice,
    formatHidSummary: formatHidSummary,
    collectSiblingDevices: collectSiblingDevices,
    classifyProbeState: classifyProbeState,
    bandResponseDb: bandResponseDb,
    totalResponseDb: totalResponseDb,
    drawEqGraph: drawEqGraph,
    createController: createController
  };
});
