# FiiO and SnowSky

Start with the model's record and research/protocol/PROTOCOL.md. During
migration use FiioCatalog, FiioCodec, NativeSession, FiioGaiaSession and
GaiaCodec under core/native as references.

- USB HID and GAIA v1 over RFCOMM share band encoding. Keep their envelopes,
  reply correlation, connection handling and readback rules separate.
- KA15 can return on another USB ID after a UAC change. JA11 can leave on
  SAVE. Declare the expected return before sending the command.
- K13 R2R, Melody and Tiny A have distinct capability records. On SnowSky
  preserve the quiet-input interval and treat stale 7–9 as unnumbered USER
  unless the known bank still matches after a setting or exactly one bank
  matches a complete USER history on connection, for indication only.
- JA11 uses this protocol despite its KT chip. Keep JIEZI read-only routes
  read-only. Check Air Link descriptor and firmware before choosing slots.
- Complete the slot query and backup before mutation. Match report, command
  and index. Read the resulting state back even after a positive ACK.
- RETRO NANO GAIA allows one outstanding request. Ignore unrelated events.
  Treat EOF as a closed link. Never replay a write on reconnect.

Use only core-model and core-device. Stay sans-IO with suspend links and
link.pause. No clocks, threads, dispatchers or coroutine libraries.
Keep variants here. Compare USB and GAIA replay independently and leave
other families' plans.lock files untouched.
