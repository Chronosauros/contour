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
