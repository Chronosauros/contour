# Contour contributor guide

Contour is an Apache-2.0 parametric EQ editor and profile library for DACs.
Read `AGENTS.local.md` if present. It contains machine-specific instructions.

## Build boundaries

- `android/` is the Android Gradle root. Use Kotlin/JVM for the core and
  Kotlin with Jetpack Compose for the app. Keep the F-Droid build reproducible.
  No KMP plugin, Node, Yarn, NDK or web tasks in this build. No INTERNET permission.
  Generate the catalogue and USB filter offline in stable order without timestamps.
- `web/core-js/` is a separate Gradle root in the web tree.
  It uses Kotlin Multiplatform with a single Kotlin/JS target and ES modules.
  Both builds compile all of `src/main/kotlin` in `:core-model`, `:core-device`,
  `:core-session` and every `:family-*`, plus `android/core/src/main/shared`.
  Keep platform APIs, Java imports, shims and `expect/actual` out of these roots.
- `:core-model` owns profiles, DSP and codecs. It has no transport access.
  `:core-device` defines device records, link contracts and write safety.
  Each `:family-*` depends only on these two modules. Use suspend link calls.
  Keep I/O, clocks, dispatchers and kotlinx.coroutines out of family drivers.
- `:core-session` registers families and coordinates sessions. Both front ends
  reach drivers through the session API. Platform adapters own actual I/O.
- `:core` adapts DAC data for the editor and NEW DAC. Its `src/main/kotlin`
  and `src/simulation` trees are JVM-only. See `android/core/AGENTS.md`.

## Where to work

Start with the row for your change. Read the module's AGENTS.md when present.

| Change | Open and edit |
| --- | --- |
| A · Existing driver fits | Read `devices/schema/` and one close record. Change one `devices/<id>.json` only. No Kotlin. |
| B · Variant in a known family | Add the record and variant in one `android/family-<family>/` module. Leave other families, session and UI alone. |
| C · New protocol family | Implement the shared `FamilyDriver` and `DeviceSession` contracts in a new family module. Register it in `:core-session`. |
| Session, reconnect, WriteGuard, A/B | Start at `android/core-session/AGENTS.md` and the contracts in `android/core-device/`. |
| EQ import and fitting, NEW DAC and reports | Start at `android/core/AGENTS.md`. |
| Android UI | Work in `android/app/src/main/.../ui/`. Use capabilities. No `when (family)` or model names. |
| Web UI | Work in `web/app/` through `ContourApi` only. |

Do not open the entire `devices/` tree or raw recordings except to diagnose a
failure. Start with the failing device, operation and frame. Document each
family in its own short AGENTS.md with protocol, variants and known pitfalls.

## File responsibility reviews

Give each production file one responsibility. Line counts signal when to
review it. Never split a file, compress formatting or remove comments just
to meet a threshold.

| Lines | What to do |
| --- | --- |
| Up to 400 | No review required. |
| 401–500 | Expect a warning. Check that the file still has one responsibility. |
| 501–600 | Add an entry in `config/file-reviews.json` naming that responsibility and explaining the boundary. |
| Over 600 | Review the file and record a `keep` or `split` decision. Explain why the code belongs together or what to separate. |

Record the repository-relative `path`, physical `lines` on the review date,
`responsibility`, `reason` and `reviewedAt` (YYYY-MM-DD). The `decision` field
is optional through 600 lines. A `split` records planned work.
Review again when a file grows by more than 10% from its recorded size.
Update paths on rename and remove obsolete entries.

In the development tree, `G2.FILE_REVIEW` checks Android Kotlin in `main`,
`perf` and `release`, Kotlin under `web/core-js/src/*Main` and JavaScript
in `web/app`. It skips tests and generated files. File size in `android/tools`
only triggers warnings.

## Evidence and device safety

- Owner rule of 2026-12-14. Never transfer one DAC's limits to another without
  measuring that model. A shared chipset or family is insufficient evidence.
  Record each limit's evidence and explicit `origin` in the device record.
  Use `measured`, `readback`, `vendor`, `owner_policy` or `unverified_template`.
  Distinguish what the device stores from what its filters actually do.
- Preserve the original imported profile and the state read from the DAC.
  Apply write limits when planning the send.
- Write only on explicit user action. A slider move never sends. Tie each
  action to the connected unit, session and user slot. Route writes through
  WriteGuard. Leave factory and bypass slots untouched.
- Send only commands documented in `research/protocol/PROTOCOL.md`. Never
  experiment on hardware. Read back and compare every write, reconnecting
  first if required. Refuse a write that cannot be verified.
- The only exception is temporary RAM A/B with `ab.ramWrite == PROVEN`.
  It may skip readback. Never send SAVE or any persistent frame in this mode
  and never display VERIFIED for an unverified write.
- Review protocol, DSP, codecs, persistence, the send path and parity fixtures
  carefully. Change them only for a documented reason.

## Interaction and checks

- Keep two swipeable pages, Tune and Library. Send profiles only from Tune
  with HOLD TO SEND. Library chooses and manages profiles.
- Touch targets must be at least 48 dp. A button's label stands alone.
  No helper text or captions above or below buttons.
- In the development tree run `bash android/tools/gate.sh` from the repository
  root. Compile and run core parity tests with `cd android && ./gradlew :core:test --rerun`.
  Check visual changes on a real phone. No UI or screenshot tests, Robolectric
  or lint rule sets.
- `bash android/tools/gate.sh --g3` (also in `--all`) checks family registration,
  shared source roots and versions without Gradle. Use Python 3.11 or newer.
  Before committing changes under `android/core*`, `android/family-*`, `devices/`,
  `fixtures/` or `web/core-js/`, run `python3 -I android/tools/parity.py` from
  the repository root. The gate prints a reminder. The command reruns both
  oracle suites offline and compares actual plan locks and selected proven
  replay frames byte for byte. It needs the Android build environment, Node,
  npm and cached dependencies. It uses mac-build.sh when installed.
- Include one scope line in the commit message. Choose one value from
  `Scope: device-a | device-b:<family> | family:<family> | session | ui | web | tooling | release`.
  A family change must preserve every other family's `fixtures/<id>/plans.lock`.
- Use LF. Credit devicePEQ (0BSD) for the WalkPlay protocol and coefficient
  maths. Record new third-party code, fonts, icons and data in
  `THIRD_PARTY_NOTICES.md` and in `NOTICE` when attribution is required.
