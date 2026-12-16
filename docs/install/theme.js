/* Carry the explicit site.js choice between the comparison and its device pages. */
(() => {
  const button = document.querySelector("#theme");
  const key = "contour-catalog-mode";
  const mode = () => document.documentElement.dataset.mode || "light";
  try {
    const restore = () => {
      const saved = sessionStorage.getItem(key);
      if ((saved === "dark" || saved === "light") && mode() !== saved) button.click();
    };
    restore();
    button.addEventListener("click", () => {
      try { sessionStorage.setItem(key, mode()); } catch { /* No storage space. */ }
    });
    window.addEventListener("pageshow", restore);
  } catch { /* Storage is optional. The shared toggle still works. */ }
})();
