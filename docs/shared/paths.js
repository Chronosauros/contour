/* The steps people take on this site, counted by PostHog in the EU without cookies. Nothing is stored in the browser.
   /privacy/ describes it. Off while KEY is empty. The PostHog project needs "Enable cookieless tracking". */
(() => {
  "use strict";
  const KEY = "phc_rjrJ9B2iHTEzqUqZZrJZgVhMXpDTYpUp7EpWr6FTTzpV";
  if (!KEY || navigator.doNotTrack === "1" || !/(^|\.)contoureq\.app$/.test(location.hostname)) return;

  // The owner's own browsers and Claude's built-in browser are not visitors: opening any page once with ?own=1 marks this
  // browser, ?own=0 takes the mark off. The mark stays in the browser and is never sent; nobody gets it without that address.
  const own = (() => {
    try {
      const asked = new URLSearchParams(location.search).get("own");
      if (asked === "1") localStorage.setItem("sb-own", "1");
      if (asked === "0") localStorage.removeItem("sb-own");
      const marked = localStorage.getItem("sb-own") === "1";
      if (asked === "1" || asked === "0") alert(marked ? "This browser is no longer counted on contoureq.app." : "This browser is counted on contoureq.app again.");
      return marked;
    } catch { return false; }
  })();
  if (own || /\bClaude\//.test(navigator.userAgent)) return;

  const HOST = "/sb-paths";
  // /add/ reads a DAC and opens report links, so only its page views are counted, never what is clicked there.
  const reads = /^\/add\//.test(location.pathname);
  const AD_IDS = ["_kx", "bfcid", "dclid", "epik", "fbclid", "gad_source", "gbraid", "gclid", "gclsrc", "igshid", "irclid",
    "li_fat_id", "mc_cid", "msclkid", "oppref", "qclid", "rdt_cid", "sccid", "ttclid", "twclid", "wbraid", "ph_keyword"];

  // Addresses leave without their query and hash.
  const cut = value => value.replace(/[?#].*$/, "");
  const clean = event => {
    if (!event) return event;
    for (const bag of [event.properties, event.$set, event.$set_once]) {
      for (const [name, value] of Object.entries(bag || {})) {
        if (typeof value === "string" && /^[a-z][a-z0-9+.-]*:\/\//i.test(value)) bag[name] = cut(value);
      }
    }
    for (const element of event.properties.$elements || []) {
      if (typeof element.attr__href === "string") element.attr__href = cut(element.attr__href);
    }
    return event;
  };

  const start = () => {
    const script = document.createElement("script");
    script.src = `${HOST}/static/array.js`;
    script.async = true;
    script.onload = () => {
      const posthog = window.posthog;
      if (!posthog?.init) return;
      posthog.init(KEY, {
        api_host: HOST,
        ui_host: "https://eu.posthog.com",
        defaults: "2026-01-30",
        cookieless_mode: "always",
        person_profiles: "never",
        property_denylist: AD_IDS,
        capture_pageview: true,
        capture_pageleave: true,
        autocapture: reads ? false : {dom_event_allowlist: ["click"], element_allowlist: ["a", "button"]},
        rageclick: false,
        capture_dead_clicks: false,
        capture_performance: false,
        capture_exceptions: false,
        capture_heatmaps: false,
        disable_session_recording: true,
        disable_surveys: true,
        disable_web_experiments: true,
        disable_product_tours: true,
        disable_conversations: true,
        disable_external_dependency_loading: true,
        advanced_disable_flags: true,
        internal_or_test_user_hostname: null,
        before_send: clean
      });
      // The named events the pages already send to Vercel, such as contour_download_click.
      const va = window.va;
      if (va) window.va = function (type, event) {
        if (type === "event" && event?.name) posthog.capture(event.name, event.data);
        return va.apply(this, arguments);
      };
    };
    document.head.append(script);
  };
  const idle = () => window.requestIdleCallback ? requestIdleCallback(start, {timeout: 3000}) : setTimeout(start, 1500);
  if (document.readyState === "complete") idle();
  else window.addEventListener("load", idle, {once: true});
})();
