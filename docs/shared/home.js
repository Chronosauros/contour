/* The complete catalog, the corrected measurement and install links work without this script. */
(() => {
  "use strict";
  const get = selector => document.querySelector(selector);
  const maker = get("#maker");
  const query = get("#query");
  const sort = get("#sort");
  const list = get("#devs-list");
  const cards = Array.from(list.children);
  const count = get("#count");
  const all = count.textContent;
  const brandLinks = new Map(Array.from(document.querySelectorAll("#makers [data-maker]"),
    link => [link.dataset.maker, link]));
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
    const brand = maker.value;
    let matches = 0;
    const seen = new Set();
    for (const card of list.children) {
      const name = card.dataset.brand;
      const hidden = (brand && name !== brand) || !terms.get(card).some(t => t.includes(text) || words.every(word => t.includes(word)));
      card.hidden = hidden;
      if (hidden) continue;
      const label = card.querySelector("[data-full]");
      if (label) label.textContent = seen.has(name) ? label.dataset.short : label.dataset.full;
      seen.add(name);
      matches++;
    }
    count.textContent = text || brand ? count.dataset.matches.replace("{n}", matches) : all;
    if (brandLinks.has(brand)) count.append(" · ", brandLinks.get(brand).cloneNode(true));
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
  maker.addEventListener("change", filter);
  sort.addEventListener("change", order);
  get("#find")?.addEventListener("click", () => {
    // Following the link moves the focus to the section, so the field takes it a moment later. No keyboard pops up on a phone.
    setTimeout(() => {
      if (matchMedia("(min-width:681px) and (pointer:fine)").matches) query.focus({preventScroll: true});
    }, 60);
  });
  get("#reset").addEventListener("click", () => {
    query.value = maker.value = "";
    filter();
    query.focus();
  });
  get(".filters").hidden = get(".order").hidden = false;
  window.addEventListener("pageshow", order);

  const clip = get(".phone video");
  if (clip) {
    const play = get("#play");
    const step = get(".demo .step");
    // Cue points in melody-edit-2-devices.mp4, in seconds.
    // Lead each gesture so a first-time viewer has time to read the instruction.
    const cues = [
      [0, "pick"], [2.4, "edit"], [4.4, "auto"], [6, "undo"]
    ];
    function describeStep() {
      const cue = cues.filter(([time]) => time <= clip.currentTime).pop();
      const label = step.dataset[cue[1]];
      if (step.textContent !== label) step.textContent = label;
    }
    clip.addEventListener("timeupdate", describeStep);
    function sync() {
      const active = !clip.paused && !clip.ended;
      clip.hidden = !active;
      step.hidden = !active;
      if (active) describeStep();
      play.setAttribute("aria-pressed", String(active));
      play.querySelector("span").textContent = active ? play.dataset.stop : play.dataset.start;
      play.querySelector("path").setAttribute("d", active ? "M2 2H14V14H2Z" : "M3 1 15 8 3 15Z");
    }
    for (const event of ["ended", "pause", "playing"]) clip.addEventListener(event, sync);
    play.addEventListener("click", async () => {
      if (!clip.paused) {
        clip.pause();
        clip.currentTime = 0;
        return;
      }
      try {
        await clip.play();
      } catch (error) {
        if (error.name === "AbortError") return;
        play.hidden = true;
        get("#clip-fallback").hidden = false;
      }
    });
    play.hidden = false;
  }

  const comparison = get(".switch");
  const points = document.querySelectorAll("#plot circle");
  comparison.hidden = false;
  for (const button of comparison.children) {
    button.addEventListener("click", () => {
      for (const pt of points) pt.setAttribute("cy", pt.dataset[button.dataset.line]);
      for (const toggle of comparison.children) toggle.setAttribute("aria-pressed", String(toggle === button));
    });
  }
})();
