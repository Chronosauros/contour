/* DAC badges (contoureq.app): the mark button opens its card. Plain JS, no dependencies. Markup: android/tools/site/devices/badges.py,
   look: dac-badges.css, the marks: dac-marks.js (loaded before this file). Without JavaScript the marks are still there as pictures
   and each button's aria-label says all of it. */
(function () {
  "use strict";
  if (!window.HTMLElement || !HTMLElement.prototype.showPopover) return;
  var doc = document, root = doc.documentElement;
  var cur = null, curBtn = null, mode = "", tOpen = 0, tClose = 0, y0 = 0, raf = 0, lastScroll = 0, back = null, mx = -1, my = -1, lastEdit = 0, wait = null, vw0 = root.clientWidth;

  function cardOf(b) { return doc.getElementById(b.getAttribute("aria-controls")); }

  /* a long name shrinks to fit its line instead of breaking; one block = one size, so two names under each other stay equal */
  function fitNames(c) {
    [].forEach.call(c.querySelectorAll(".mc-t"), function (t) {
      var ns = t.querySelectorAll(".mc-n"), k = 1;
      [].forEach.call(ns, function (n) { n.style.fontSize = ""; });
      [].forEach.call(ns, function (n) { if (n.scrollWidth > n.clientWidth + 0.5) k = Math.min(k, n.clientWidth / n.scrollWidth); });
      for (var i = 0; i < 6 && k < 1; i++) {
        [].forEach.call(ns, function (n) { n.style.fontSize = Math.max(14, Math.floor(parseFloat(getComputedStyle(n).fontSize) * k * 10) / 10) + "px"; });
        k = 1;
        [].forEach.call(ns, function (n) { if (n.scrollWidth > n.clientWidth + 0.5) k = Math.min(k, 0.97 * n.clientWidth / n.scrollWidth); });
      }
    });
  }

  /* below the button, flipped above when there is no room, never closer than 12 px to a window edge */
  function place(c, b) {
    var vw = root.clientWidth, vh = window.innerHeight, m = 12;
    /* the card does not clip the marks; only a card taller than the window scrolls */
    c.style.overflow = c.scrollHeight > vh - 2 * m + 1 ? "auto" : "";
    var r = b.getBoundingClientRect(), w = c.offsetWidth, h = c.offsetHeight;
    var l = Math.max(m, Math.min(r.left + r.width / 2 - w / 2, vw - m - w));
    var below = r.bottom + 14, above = r.top - 14 - h, t;
    if (below + h <= vh - m) t = below;
    else if (above >= m) t = above;
    else t = (vh - r.bottom > r.top) ? Math.max(m, Math.min(below, vh - m - h)) : Math.max(m, above);
    c.style.left = l + "px";
    c.style.top = t + "px";
    c.style.transformOrigin = (r.left + r.width / 2 - l) + "px " + (r.top + r.height / 2 - t) + "px";
  }

  function open(b, how) {
    if (curBtn === b) { if (how === "pin") mode = "pin"; return; }
    close(false);
    var c = cardOf(b);
    if (!c) return;
    c.showPopover();
    c.style.inset = "auto"; c.style.margin = "0";   /* the stylesheet centres a card that has no script */
    b.setAttribute("aria-expanded", "true");
    fitNames(c);
    place(c, b);
    /* the marks in the card land like a coin */
    if (window.__dacMarks) [].forEach.call(c.querySelectorAll(".dmk"), function (el) { window.__dacMarks.land(el); });
    cur = c; curBtn = b; mode = how; y0 = window.scrollY;
    /* Android: Back closes the open card instead of leaving the page */
    if (how === "pin" && window.CloseWatcher) {
      try { back = new CloseWatcher(); back.onclose = function () { back = null; close(false); }; } catch (e) { back = null; }
    }
  }

  function close(focus) {
    clearTimeout(tOpen); clearTimeout(tClose);
    if (back) { var w = back; back = null; w.destroy(); }
    if (!cur) return;
    var b = curBtn;
    try { cur.hidePopover(); } catch (e) {}
    b.setAttribute("aria-expanded", "false");
    cur = curBtn = null; mode = "";
    if (focus) b.focus();
  }

  /* mouse: opens after a short delay, stays while the pointer is on the button or the card */
  function hover(b) {
    clearTimeout(tClose);
    if (curBtn === b) return;
    clearTimeout(tOpen);
    /* a row sliding under a still pointer while the page scrolls does not open a card */
    if (Date.now() - lastScroll < 150) return;
    tOpen = setTimeout(function () { if (Date.now() - lastScroll >= 150) open(b, "hover"); }, 80);
  }
  /* sorting and searching move the tiles under a resting pointer: the card waits until the pointer itself moves */
  function edited() { lastEdit = Date.now(); clearTimeout(tOpen); }
  doc.addEventListener("input", edited, true);
  doc.addEventListener("change", edited, true);
  doc.addEventListener("pointermove", function (e) {
    if (e.pointerType !== "mouse") return;
    var moved = e.clientX !== mx || e.clientY !== my, b = wait;
    mx = e.clientX; my = e.clientY;
    if (!b || !moved || Date.now() - lastEdit < 400) return;
    wait = null;
    if (e.target.closest && e.target.closest(".mkb") === b) hover(b);
  }, { passive: true });
  doc.addEventListener("pointerover", function (e) {
    if (e.pointerType !== "mouse" || !e.target.closest) return;
    var b = e.target.closest(".mkb");
    if (b) {
      if (curBtn !== b && (e.clientX === mx && e.clientY === my || Date.now() - lastEdit < 400)) wait = b; else hover(b);
      return;
    }
    wait = null;
    var c = e.target.closest(".mcard");
    if (c && c === cur) clearTimeout(tClose);
  });
  doc.addEventListener("pointerout", function (e) {
    if (e.pointerType !== "mouse" || !e.target.closest) return;
    var from = e.target.closest(".mkb") || e.target.closest(".mcard");
    if (!from) return;
    var to = e.relatedTarget;
    if (to && from.contains(to)) return;
    clearTimeout(tOpen);
    if (cur && mode === "hover") { clearTimeout(tClose); tClose = setTimeout(function () { close(false); }, 160); }
  });

  /* click, tap, Enter, Space (capture phase: the tile and row links around the button never see these clicks) */
  doc.addEventListener("click", function (e) {
    var t = e.target;
    if (!t.closest) return;
    var b = t.closest(".mkb");
    if (b) {
      e.preventDefault(); e.stopPropagation();
      clearTimeout(tOpen);
      if (curBtn === b) { if (mode === "hover") mode = "pin"; else close(false); }
      else open(b, "pin");
      return;
    }
    /* a click inside the card (the names are links to their own pages) is not a click on the row or tile that holds the card */
    if (t.closest(".mcard")) e.stopPropagation();
  }, true);

  doc.addEventListener("pointerdown", function (e) {
    if (!cur || !e.target.closest) return;
    if (e.target.closest(".mcard") || e.target.closest(".mkb") === curBtn) return;
    close(false);
  }, true);

  doc.addEventListener("keydown", function (e) {
    /* a card opened by the mouse does not take the focus from the field someone types in */
    if (e.key === "Escape" && cur) { var a = doc.activeElement, own = mode === "pin" || a === curBtn || cur.contains(a); if (own) e.preventDefault(); close(own); }
  });

  doc.addEventListener("focusout", function (e) {
    if (!cur) return;
    var to = e.relatedTarget;
    if (to && to.closest && !to.closest(".mcard") && to !== curBtn) close(false);
  });

  window.addEventListener("scroll", function () {
    lastScroll = Date.now();
    if (!cur) return;
    if (mode === "hover") { if (Math.abs(window.scrollY - y0) > 6) close(false); return; }
    cancelAnimationFrame(raf);
    raf = requestAnimationFrame(function () {
      if (!cur) return;
      var r = curBtn.getBoundingClientRect();
      if (r.bottom < 0 || r.top > window.innerHeight) close(false); else place(cur, curBtn);
    });
  }, { passive: true, capture: true });

  /* the tiles of the home page: a tile whose model and marks do not fit on one line puts the marks on the brand line */
  function fitTiles() {
    [].forEach.call(doc.querySelectorAll(".devs-list li"), function (li) {
      li.classList.remove("tight");
      var md = li.querySelector(".md"), b = li.querySelector(".mkb");
      if (!md || !b) return;
      var cs = getComputedStyle(li);
      var inner = li.clientWidth - parseFloat(cs.paddingLeft) - parseFloat(cs.paddingRight);
      /* with two or more marks the name is measured on one line: a name that would wrap beside them must not grow the tile
         (a tile with one mark keeps its wrapping name, as before 14.12.2026) */
      var ws = md.style.whiteSpace, many = b.children.length > 1;
      if (many) md.style.whiteSpace = "nowrap";
      var w = Math.max(md.offsetWidth, md.scrollWidth) + (many ? 4 : 0);   /* and 4 px of air, so the name never touches the first mark */
      md.style.whiteSpace = ws;
      if (w + b.offsetWidth + parseFloat(cs.columnGap || 6) > inner + 0.5) {
        li.classList.add("tight");
        /* tight puts the marks on the brand line: a brand too long for that (a Chinese name with its Latin one, on a narrow phone) keeps the normal layout */
        var mk = li.querySelector(".mk"), rg = mk && doc.createRange();
        if (rg) { rg.selectNodeContents(mk); if (rg.getBoundingClientRect().right > b.getBoundingClientRect().left - 4) li.classList.remove("tight"); }
      }
    });
  }

  function layout() { fitTiles(); if (cur) { fitNames(cur); place(cur, curBtn); } }
  /* the bars of a phone browser change only the height: the tiles stay as they are */
  window.addEventListener("resize", function () {
    if (root.clientWidth !== vw0) { vw0 = root.clientWidth; layout(); } else if (cur) place(cur, curBtn);
  });
  if (doc.readyState === "loading") doc.addEventListener("DOMContentLoaded", layout); else layout();
  window.addEventListener("load", layout);
  if (doc.fonts && doc.fonts.ready) doc.fonts.ready.then(layout);

})();
