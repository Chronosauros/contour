/* Sort switch of a DAC list (owner 13.12.2026): the home grid (en, zh) and the install table (/install/, /zh/devices/).
   The generators build the list newest first (the Contour version of "Supported since", gen_device_pages.py added_key);
   the switch puts the same items in brand or model order and back to the built order. Markup: an element with
   data-dac-sort="<id of the list>" holding buttons data-by="added|brand|model" with aria-pressed; every item of the list
   carries data-brand and data-model (Latin in both languages). A Chinese brand with data-full and data-short shows the
   full name ("飞傲（FiiO）") on the first item of its brand only, as the page is built. Without JavaScript the switch
   stays without the class "on" and its CSS shows the pressed option alone: the note "date added, newest first". */
(function () {
  "use strict";
  var KEYS = { brand: ["brand", "model"], model: ["model", "brand"] };

  function val(el, k) { return el.getAttribute("data-" + k) || ""; }

  [].forEach.call(document.querySelectorAll("[data-dac-sort]"), function (box) {
    var list = document.getElementById(box.getAttribute("data-dac-sort"));
    if (!list) return;
    var built = [].slice.call(list.children);
    var buttons = [].slice.call(box.querySelectorAll("button[data-by]"));

    function show(by) {
      var items = built.slice(), keys = KEYS[by];
      if (keys) items.sort(function (a, b) {
        return val(a, keys[0]).localeCompare(val(b, keys[0]), "en", { sensitivity: "base", numeric: true }) ||
          val(a, keys[1]).localeCompare(val(b, keys[1]), "en", { sensitivity: "base", numeric: true });
      });
      var seen = {};
      items.forEach(function (el) {
        list.appendChild(el);
        var brand = el.querySelector("[data-full]");
        if (brand) brand.textContent = seen[val(el, "brand")] ? brand.getAttribute("data-short") : brand.getAttribute("data-full");
        seen[val(el, "brand")] = 1;
      });
      buttons.forEach(function (b) { b.setAttribute("aria-pressed", b.getAttribute("data-by") === by ? "true" : "false"); });
    }

    buttons.forEach(function (b) {
      b.addEventListener("click", function () {
        if (b.getAttribute("aria-pressed") !== "true") show(b.getAttribute("data-by"));
      });
    });
    box.classList.add("on");
  });
})();
