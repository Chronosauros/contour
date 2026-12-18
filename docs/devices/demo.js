/* Keep cues in sync with shared/home.js and the DS3 walkthrough. */
(() => {
  "use strict";
  const get = selector => document.querySelector(selector);
  const clip = get(".phone video");
  const play = get("#play");
  const step = get(".demo .step");
  // Cue points in profile-switch.mp4, in seconds.
  // Lead each gesture so a first-time viewer has time to read the instruction.
  const cues = [
    [0, "connect"], [1.95, "usb"], [5.75, "pick"], [12, "edit"],
    [16.75, "send"], [19.3, "verify"], [21.65, "saved"]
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

  const phone = get(".phone");
  phone.addEventListener("click", () => { if (!play.hidden) play.click(); });
  clip.addEventListener("playing", () => {
    const rect = phone.getBoundingClientRect();
    if (rect.bottom > innerHeight - 30 || rect.top < 40) {
      get(".stage").scrollIntoView({block: "center", behavior: matchMedia("(prefers-reduced-motion: reduce)").matches ? "instant" : "smooth"});
    }
  });
  clip.addEventListener("error", () => {
    play.hidden = clip.hidden = step.hidden = true;
    get("#clip-fallback").hidden = false;
  });
})();
