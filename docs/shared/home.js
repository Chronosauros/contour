/* The complete catalog, the corrected measurement and install links work without this script. */
(() => {
  "use strict";
  const get = selector => document.querySelector(selector);
  // Keep the reading and tab order in sync with the phone layout, including on rotation.
  const support = get("main > .kofi");
  if (support) {
    const why = get("#why");
    const phone = matchMedia("(max-width:680px)");
    const placeSupport = () => {
      if (phone.matches) why.after(support);
      else if (why.previousElementSibling !== support) why.before(support);
    };
    placeSupport();
    phone.addEventListener("change", placeSupport);
  }
  const query = get("#query");
  const sort = get("#sort");
  const list = get("#devs-list");
  const cards = Array.from(list.children);
  const count = get("#count");
  const all = count.textContent;
  const normalize = value => value.normalize("NFKC").toLowerCase().replace(/[^\p{L}\p{N}]+/gu, "");
  const terms = new Map(cards.map(card => {
    const {brand, model} = card.dataset;
    const label = card.querySelector(".mk");
    return [card, [brand + model, (label.dataset.short || brand) + model,
      card.querySelector(".mkb").dataset.id].map(normalize)];
  }));

  function filter() {
    const text = normalize(query.value);
    const words = query.value.trim().split(/\s+/u).map(normalize).filter(Boolean);
    let matches = 0;
    const seen = new Set();
    for (const card of list.children) {
      const name = card.dataset.brand;
      const hidden = !terms.get(card).some(t => t.includes(text) || words.every(word => t.includes(word)));
      card.hidden = hidden;
      if (hidden) continue;
      const label = card.querySelector("[data-full]");
      if (label) label.textContent = seen.has(name) ? label.dataset.short : label.dataset.full;
      seen.add(name);
      matches++;
    }
    count.textContent = text ? count.dataset.matches.replace("{n}", matches) : all;
    get("#none").hidden = matches !== 0;
  }

  function order() {
    const by = sort.value;
    const items = cards.slice();
    if (by !== "n") {
      const other = by === "brand" ? "model" : "brand";
      const collator = new Intl.Collator("en", {numeric: true, sensitivity: "base"});
      items.sort((a, b) => collator.compare(a.dataset[by], b.dataset[by]) ||
        collator.compare(a.dataset[other], b.dataset[other]));
    }
    for (const card of items) list.appendChild(card);
    filter();
  }
  query.addEventListener("input", filter);
  sort.addEventListener("change", order);
  get("#find")?.addEventListener("click", () => {
    // Following the link moves the focus to the section, so the field takes it a moment later. No keyboard pops up on a phone.
    setTimeout(() => {
      if (matchMedia("(min-width:681px) and (pointer:fine)").matches) query.focus({preventScroll: true});
    }, 60);
  });
  get("#reset").addEventListener("click", () => {
    query.value = "";
    filter();
    query.focus();
  });
  get(".filters").hidden = false;
  // A browser may refill the fields after a reload. A page restored with Back still has its order, its focus and its open card.
  window.addEventListener("pageshow", e => { if (!e.persisted) order(); });
})();
