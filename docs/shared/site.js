/* Shared theme and language menu. */
(() => {
  "use strict";
  const root = document.documentElement;
  const get = selector => document.querySelector(selector);
  root.classList.remove("hinted"); // the room kept for the language suggestion; the suggestion itself comes below, in the same task
  const theme = get("#theme");
  if (theme) {
    const key = "contour-catalog-mode";
    const system = window.matchMedia?.("(prefers-color-scheme: dark)");
    const colors = [...document.querySelectorAll('meta[name="theme-color"][media*="prefers-color-scheme"]')]
      .map(meta => [meta, meta.getAttribute("media")]);
    let choice;
    let unsaved = false;

    function apply(manual = false) {
      const mode = choice || (system?.matches ? "dark" : "light");
      const previous = root.dataset.mode;
      const dark = mode === "dark";
      root.dataset.mode = mode;
      theme.querySelector("use").setAttribute("href", dark ? "#sun" : "#moon");
      theme.setAttribute("aria-label", dark ? theme.dataset.light : theme.dataset.dark);
      // Keep the browser chrome in sync even when the OS prefers the other palette.
      for (const [meta, media] of colors) {
        meta.setAttribute("media", choice ? (media.includes(choice) ? "all" : "not all") : media);
      }
      // Add paints on startup and on clicks. Reuse its resize redraw for live
      // system changes and history restores without reinitializing the form.
      if (!manual && previous && previous !== mode && get("#add-canvas")) {
        window.dispatchEvent(new Event("resize"));
      }
    }

    function restore() {
      if (!unsaved) {
        try {
          const saved = sessionStorage.getItem(key);
          choice = saved === "light" || saved === "dark" ? saved : null;
        } catch { /* Keep this document's choice when storage is disabled. */ }
      }
      apply();
    }

    restore();
    theme.hidden = false;
    theme.addEventListener("click", () => {
      choice = root.dataset.mode === "dark" ? "light" : "dark";
      try {
        sessionStorage.setItem(key, choice);
        unsaved = false;
      } catch { unsaved = true; }
      apply(true);
    });
    const followSystem = () => { if (!choice) apply(); };
    if (system?.addEventListener) system.addEventListener("change", followSystem);
    else system?.addListener?.(followSystem);
    window.addEventListener("pageshow", e => { if (e.persisted) restore(); });
  }

  const languages = get(".lang");
  if (!languages) return;
  // The code alone ("EN") does not say what the button does. Its visible text stays at the start of the name.
  const summary = languages.querySelector("summary");
  summary.setAttribute("aria-label", summary.textContent.trim() +
    ({ja: "、言語を選択", "zh-CN": "，选择语言"}[root.lang] || ", change language"));
  const key = "contour-language";
  const valid = value => ["en", "ja", "zh-CN"].includes(value);
  let hint;

  function savedLanguage() {
    try {
      const session = sessionStorage.getItem(key);
      if (valid(session)) return session;
    } catch {}
    try {
      const saved = localStorage.getItem(key);
      if (valid(saved)) return saved;
    } catch {}
  }

  function remember(language) {
    if (!valid(language)) return;
    try {
      localStorage.setItem(key, language);
      try { sessionStorage.removeItem(key); } catch {}
    } catch {
      try { sessionStorage.setItem(key, language); } catch { /* The link still works. */ }
    }
    hint?.remove();
  }

  // Capture: the badge buttons keep their clicks to themselves. A choice closes the menu too, so Back does not show it open.
  window.addEventListener("click", e => {
    const inside = languages.contains(e.target);
    const link = inside && e.target.closest("a[hreflang]");
    if (link) remember(link.hreflang);
    if (link || !inside) languages.open = false;
  }, true);
  languages.addEventListener("focusout", e => {
    if (e.relatedTarget && !languages.contains(e.relatedTarget)) languages.open = false;
  });
  document.addEventListener("keydown", e => {
    if (e.key !== "Escape" || !languages.open) return;
    if (languages.contains(document.activeElement)) summary.focus();
    languages.open = false;
  });

  if (root.lang !== "en") return;

  // A menu link can lead to the whole catalogue. Only offer the exact page.
  function translation(lang) {
    if (lang !== "ja" && lang !== "zh-CN") return;
    const alternate = get('link[rel="alternate"][hreflang="' + lang + '"]');
    if (!alternate) return;
    const target = new URL(alternate.href);
    const expected = "/" + lang.split("-")[0] + location.pathname;
    if (target.origin === "https://contoureq.app" && target.pathname === expected) return expected;
  }

  const links = [...languages.querySelectorAll("a[hreflang]")];
  function syncMenu() {
    const saved = savedLanguage();
    if (saved) hint?.remove();
    const previous = languages.querySelector(".lang-preferred");
    if (previous) {
      previous.classList.remove("lang-preferred");
      previous.removeAttribute("title");
      previous.parentElement.append(...links);
    }
    const path = translation(saved);
    const match = path && links.find(a => a.hreflang === saved && a.getAttribute("href") === path);
    if (match) {
      match.classList.add("lang-preferred");
      match.title = saved === "ja" ? "保存した言語" : "已保存的语言";
      match.parentElement.prepend(match);
    }
    return saved;
  }
  window.addEventListener("pageshow", e => { if (e.persisted) syncMenu(); });
  if (syncMenu()) return;
  const preferred = (navigator.languages?.[0] || navigator.language || "").split("-")[0].toLowerCase();
  if (preferred !== "ja" && preferred !== "zh") return;
  const japanese = preferred === "ja";
  const lang = japanese ? "ja" : "zh-CN";
  const target = translation(lang);
  if (!target) return;

  // If ignored, suggest only once during this tab's visit.
  const seen = key + "-offered";
  try {
    if (sessionStorage.getItem(seen) === lang) return;
    sessionStorage.setItem(seen, lang);
  } catch { /* Optional, like the persistent preference. */ }

  hint = document.createElement("div");
  hint.className = "lang-hint";
  hint.lang = lang;
  const link = document.createElement("a");
  link.href = target;
  link.hreflang = lang;
  link.rel = "noreferrer";
  link.textContent = japanese ? "日本語で見る" : "查看中文版";
  link.addEventListener("click", () => remember(lang));
  const stay = document.createElement("button");
  stay.type = "button";
  stay.textContent = japanese ? "英語のまま" : "继续使用英文";
  stay.addEventListener("click", () => {
    remember("en");
    summary.focus({preventScroll: true});
  });
  hint.append(link, stay);

  const bar = languages.closest(".bar");
  const wide = matchMedia("(min-width: 1260px)");
  function place() {
    if (wide.matches) languages.before(hint);
    else bar.after(hint);
  }
  place();
  const reposition = () => { if (hint.isConnected) place(); };
  if (wide.addEventListener) wide.addEventListener("change", reposition);
  else wide.addListener(reposition);
})();

/* Buttons: on hover and keyboard focus a flat line turns into an EQ curve under the label.
   Neighbours get different curves. The mouse then bends the curve like a dragged band: the peak
   follows it sideways and turns into a dip near the lower edge. When the
   mouse leaves, the curve fades like a sound turned down. Nothing is added to the page before the first hover. */
(() => {
  "use strict";
  const BUTTONS = ".btn:not(.kofi .coffee), .c-btn-primary:not(:disabled)";
  const NS = "http://www.w3.org/2000/svg";
  const TRAILS = 7;
  const still = matchMedia("(prefers-reduced-motion: reduce)");
  // x runs 0..1 across the button, gain about -1..1.
  const low = (x, at, gain) => gain / (1 + Math.exp((x - at) * 16));
  const high = (x, at, gain) => gain / (1 + Math.exp((at - x) * 16));
  const peak = (x, at, gain, width) => gain * Math.exp(-(((x - at) / width) ** 2));
  const CURVES = [
    x => low(x, .24, 1) + peak(x, .5, -.7, .12) + peak(x, .8, .6, .09),
    x => peak(x, .3, .8, .13) + peak(x, .68, -1, .1) + high(x, .88, .7),
    x => low(x, .2, .8) + peak(x, .46, -1, .16) + high(x, .76, 1),
    x => peak(x, .2, -.8, .1) + peak(x, .52, .5, .1) + high(x, .74, 1),
    x => low(x, .36, .9) + peak(x, .62, -1, .1) + peak(x, .87, .5, .07),
    x => peak(x, .2, -.8, .1) + peak(x, .54, 1, .13) + peak(x, .84, -.7, .08),
  ];
  const states = new WeakMap();
  let active = null;

  function create(button) {
    const svg = document.createElementNS(NS, "svg");
    svg.setAttribute("class", "eqline");
    svg.setAttribute("aria-hidden", "true");
    const paths = Array.from({length: TRAILS + 1}, (_, i) => {
      const path = document.createElementNS(NS, "path");
      path.setAttribute("stroke-width", i === TRAILS ? 2.25 : 1);
      svg.append(path);
      return path;
    });
    const all = [...document.querySelectorAll(".btn, .c-btn-primary")];
    return {button, svg, paths, curve: CURVES[Math.max(0, all.indexOf(button)) % CURVES.length], on: false, t: 0, volume: 1, frame: 0, last: 0,
      // The bend: place (0..1), height (0..1) and strength, each with its speed and goal.
      place: {v: .5, d: 0, to: .5}, height: {v: 1, d: 0, to: 1}, force: {v: 0, d: 0, to: 0}};
  }

  // The curve stays between the label with its icon and the lower edge.
  function measure(s) {
    const {button, svg} = s;
    if (!svg.isConnected) button.append(svg);
    const box = button.getBoundingClientRect();
    const scale = box.width / button.offsetWidth || 1;
    s.w = button.offsetWidth;
    s.h = button.offsetHeight;
    const range = document.createRange();
    let bottom = 0;
    const walker = document.createTreeWalker(button, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      if (!walker.currentNode.data.trim()) continue;
      range.selectNodeContents(walker.currentNode);
      for (const r of range.getClientRects()) bottom = Math.max(bottom, (r.bottom - box.top) / scale);
    }
    for (const icon of button.querySelectorAll("svg:not(.eqline)")) {
      const r = icon.getBoundingClientRect();
      if (r.width) bottom = Math.max(bottom, (r.bottom - box.top) / scale);
    }
    s.floor = s.h - 4.5;
    s.top = Math.min(s.floor - 4, (bottom || s.h * .66) + 1);
    // Fit this curve to the room, whatever its own range is.
    s.y = Array.from({length: 61}, (_, i) => s.curve(i / 60));
    const max = Math.max(...s.y), min = Math.min(...s.y);
    s.y = s.y.map(v => (v - min) / (max - min));
    s.flat = -min / (max - min);
    const edge = button.clientLeft;
    svg.setAttribute("viewBox", `0 0 ${s.w} ${s.h}`);
    svg.style.cssText = `width:${s.w}px;height:${s.h}px;margin:${-edge}px 0 0 ${-edge}px`;
  }

  function draw(s) {
    const {paths, w, h, floor, top, y, flat, t} = s;
    const room = floor - top;
    const bend = Math.min(1, Math.max(0, s.force.v));
    const goal = Math.min(1, Math.max(0, s.height.v));
    const width = Math.min(30, w * .16);
    const loud = s.volume * s.volume * (3 - 2 * s.volume);
    const base = y.map((v, i) => {
      // The change runs from left to right.
      const u = Math.min(1, Math.max(0, t * 1.55 - i / 60 * .55));
      // The bend needs room to stand out, so the rest of the curve calms down.
      const own = flat + (v - flat) * (1 - (1 - u) ** 3);
      return own + (.22 - own) * bend * .62;
    });
    paths.forEach((path, j) => {
      const depth = (TRAILS - j) / (TRAILS + 1);
      // The lower lines trail behind a moving mouse.
      const at = (s.place.v - s.place.d * depth * .07) * w;
      path.setAttribute("d", base.map((own, i) => {
        const x = i / 60 * w;
        const bent = own + (goal - own) * bend * Math.exp(-(((x - at) / width) ** 2));
        const v = floor - (flat + (bent - flat) * loud) * room;
        return `${i ? "L" : "M"}${x.toFixed(1)} ${(v + (h + 1 - v) * depth).toFixed(2)}`;
      }).join(""));
      path.style.opacity = (j === TRAILS ? 1 : .5 * (1 - depth)) * Math.min(1, t * 5) * loud;
    });
  }

  // Off the page and ready for the next visit.
  function rest(s) {
    s.svg.remove();
    s.t = s.force.v = s.force.d = s.force.to = 0;
    s.volume = 1;
  }

  // Returns true while the value is still moving.
  function spring(p, stiffness, damping, dt) {
    for (let i = 0; i < 4; i++) {
      p.d += ((p.to - p.v) * stiffness - p.d * damping) * dt / 4;
      p.v += p.d * dt / 4;
    }
    if (Math.abs(p.to - p.v) > .002 || Math.abs(p.d) > .02) return true;
    p.v = p.to;
    p.d = 0;
    return false;
  }

  function step(s, now) {
    const dt = Math.min(.034, Math.max(.001, (now - s.last) / 1000));
    s.last = now;
    if (s.on) s.t = Math.min(1, s.t + dt / .7);
    s.volume = Math.min(1, Math.max(0, s.volume + (s.on ? dt / .25 : -dt / .8)));
    const moving = [spring(s.place, 300, 24, dt), spring(s.height, 260, 26, dt), spring(s.force, 120, 22, dt)].includes(true);
    draw(s);
    if (s.on ? s.t < 1 || s.volume < 1 || moving : s.volume > 0) s.frame = requestAnimationFrame(n => step(s, n));
    else {
      s.frame = 0;
      if (!s.on) rest(s);
    }
  }

  function run(s) {
    if (still.matches) {
      cancelAnimationFrame(s.frame);
      s.frame = 0;
      s.t = s.volume = 1;
      if (s.on) draw(s);
      else rest(s);
    } else if (!s.frame) {
      s.last = performance.now();
      s.frame = requestAnimationFrame(n => step(s, n));
    }
  }

  function show(button) {
    if (active === button) return;
    hide();
    active = button;
    let s = states.get(button);
    if (!s) states.set(button, s = create(button));
    s.on = true;
    measure(s);
    run(s);
  }

  function hide() {
    const s = active && states.get(active);
    active = null;
    if (!s) return;
    s.on = false;
    run(s);
  }

  function follow(e) {
    const s = active && states.get(active);
    if (!s || e.pointerType === "touch" || still.matches || !active.contains(e.target)) return;
    const box = active.getBoundingClientRect();
    s.place.to = Math.min(1, Math.max(0, (e.clientX - box.left) / box.width));
    // A peak over most of the button, a dip towards the lower edge.
    const low = Math.min(1, Math.max(0, ((e.clientY - box.top) / box.height - .55) / .35));
    s.height.to = 1 - low * low * (3 - 2 * low);
    if (s.force.v < .02) { // a new visit starts under the mouse
      s.place.v = s.place.to;
      s.height.v = s.height.to;
      s.place.d = s.height.d = 0;
    }
    s.force.to = 1;
    run(s);
  }

  const focused = () => {
    const button = document.activeElement?.closest?.(BUTTONS);
    return button?.matches(":focus-visible") ? button : null;
  };
  const update = button => button ? show(button) : hide();
  document.addEventListener("pointerover", e => {
    if (e.pointerType !== "touch") update(e.target.closest?.(BUTTONS) || focused());
  });
  document.addEventListener("pointermove", follow, {passive: true});
  document.documentElement.addEventListener("pointerleave", () => update(focused()));
  document.addEventListener("focusin", () => { const b = focused(); if (b) show(b); });
  document.addEventListener("focusout", e => { if (active && active === e.target && !active.matches(":hover")) hide(); });
  window.addEventListener("pagehide", hide);
})();

/* Clicks on the way to Discord, counted in Vercel like the download clicks (/privacy/). On /add/ only the visit counts. */
(() => {
  "use strict";
  if (/^\/(?:(?:ja|zh)\/)?add\//.test(location.pathname)) return;
  const count = event => {
    const link = event.target.closest?.('a[href^="https://discord.gg/"]');
    if (link) window.va?.("event", {name: "discord_click", data: {place: link.closest("footer") ? "footer" : "page"}});
  };
  document.addEventListener("click", count, true);
  document.addEventListener("auxclick", event => { if (event.button === 1) count(event); }, true);
})();

/* Loaded here, so every page has it: what people open and in which order (shared/paths.js). */
(() => {
  "use strict";
  const script = document.createElement("script");
  script.src = "/shared/paths.js";
  script.async = true;
  document.head.append(script);
})();
