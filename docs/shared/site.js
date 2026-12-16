/* Shared theme and language menu. */
(() => {
  "use strict";
  const get = selector => document.querySelector(selector);
  const theme = get("#theme");
  if (theme) {
    theme.hidden = false;
    theme.addEventListener("click", () => {
      const root = document.documentElement;
      const dark = root.dataset.mode !== "dark";
      root.dataset.mode = dark ? "dark" : "light";
      theme.querySelector("use").setAttribute("href", dark ? "#sun" : "#moon");
      theme.setAttribute("aria-label", dark ? theme.dataset.light : theme.dataset.dark);
    });
  }
  const languages = get(".lang");
  if (!languages) return;
  document.addEventListener("click", e => {
    if (!languages.contains(e.target)) languages.open = false;
  });
  document.addEventListener("keydown", e => {
    if (e.key === "Escape") languages.open = false;
  });
})();
