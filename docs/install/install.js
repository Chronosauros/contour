/* Filter the generated rows in place. dac-sort.js owns their order. */
(() => {
  "use strict";
  const get = selector => document.querySelector(selector);
  const input = get("#query");
  const type = get("#type");
  const normalize = s => s.normalize("NFKC").toLowerCase().replace(/[^\p{L}\p{N}]+/gu, "");
  const rows = Array.from(get("#dv-rows").children, row => {
    const brand = row.querySelector(".dv-brand,dd").firstChild.textContent;
    const model = row.dataset.model;
    const index = [row.dataset.brand + model, brand + model, row.querySelector(".mkb")?.dataset.id || ""];
    if (model.startsWith("JadeAudio ")) index.push(row.dataset.brand + model.slice(10));
    if (row.dataset.brand === "Moondrop") index.push("水月雨" + model);
    const filters = row.dataset.filters?.split(" ") || [];
    return {row, filters, text: index.map(normalize).join(" ")};
  });
  const result = get(".finder output");
  const empty = get(".empty-state");
  function filter() {
    const terms = input.value.trim().split(/\s+/).map(normalize).filter(Boolean);
    let count = 0;
    for (const {row, filters, text} of rows) {
      row.hidden = (type?.value && !filters.includes(type.value)) || !terms.every(term => text.includes(term));
      if (!row.hidden) count++;
    }
    empty.hidden = count > 0;
    result.textContent = terms.length || type?.value ? result.dataset.matches.replace("{n}", count) : "";
    get(".dv-well, .zh-list").hidden = !count;
  }
  input.addEventListener("input", filter);
  empty.querySelector("button").addEventListener("click", () => {
    input.value = "";
    if (type) type.value = "";
    filter();
    input.focus();
  });
  if (type) {
    type.hidden = false;
    type.addEventListener("change", filter);
  }
  get(".finder").hidden = false;
  filter();
  window.addEventListener("pageshow", filter);
})();

/* With touch, keyboard or no script, details expands in the row. A mouse can
   preview the same list without moving the next row under the pointer. */
(() => {
  const table = document.querySelector(".dv-table");
  if (!table) return;

  let current, pinned, timer;
  function close() {
    clearTimeout(timer);
    if (!current) return;
    current.open = false;
    current.classList.remove("floating", "above");
    current = null;
    pinned = false;
  }
  for (const box of table.querySelectorAll(".reveal")) {
    const trigger = box.querySelector("summary");
    const list = box.querySelector(".settings-list");
    trigger.addEventListener("pointerenter", event => {
      if (event.pointerType !== "mouse" || box.open) return;
      close();
      current = box;
      box.classList.add("floating");
      box.open = true;
      const cell = box.parentElement.getBoundingClientRect();
      const rect = trigger.getBoundingClientRect();
      const left = Math.max(0, rect.right - cell.left - list.offsetWidth);
      list.style.left = left + "px";
      list.style.maxHeight = "";
      const head = table.tHead.getBoundingClientRect();
      const available = cell.top - Math.max(0, head.bottom);
      if (cell.bottom + list.offsetHeight + 12 > innerHeight &&
          available > innerHeight - cell.bottom) {
        box.classList.add("above");
      }
      const room = box.classList.contains("above") ? available : innerHeight - cell.bottom;
      list.style.maxHeight = Math.max(64, room - 14) + "px";
    });
    box.addEventListener("pointerenter", () => {
      if (current === box) clearTimeout(timer);
    });
    box.addEventListener("pointerleave", () => {
      if (current === box && !pinned) timer = setTimeout(close, 200);
    });
    trigger.addEventListener("click", event => {
      if (current !== box) return;
      event.preventDefault();
      if (pinned) close();
      else {
        clearTimeout(timer);
        pinned = true;
      }
    });
  }
  function outside(event) {
    if (current && !current.contains(event.target)) close();
  }
  document.addEventListener("pointerdown", outside);
  document.addEventListener("focusin", outside);
  document.addEventListener("keydown", event => {
    if (event.key !== "Escape") return;
    if (current) close();
    else if (event.target.closest(".reveal")) event.target.closest(".reveal").open = false;
  });
  window.addEventListener("resize", close);
})();
