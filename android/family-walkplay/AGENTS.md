# WalkPlay USB HID

Start with the model's record and its section in research/protocol/PROTOCOL.md.
WalkPlayBoundDevice validates the per-model identity and evidence. WalkPlayWire
uses Q30Biquad in core-model. WalkPlaySuspendSession owns pacing and retries.
WalkPlayDeviceSession binds plans and reset tickets to the guarded enumeration.
Keep core/native as a synchronous adapter until its callers migrate.
Credit devicePEQ (0BSD) for the protocol and coefficient maths.

- Report 0x4B carries a 63-byte payload. Keep the ID separate at the link.
  Preserve little-endian fields and ignore unrelated consumer reports.
- Micro and Echo-A use SchemeNo11. Keep their design rates and shelf handling
  in their own records. Discovery templates alone never authorize writes.
- Max, Black Pearl, SPACE II and TP65 use SchemeNo16. Their commit sequences
  differ. TP65 uses changed bands and apply, without generic flash frames.
  An apply command alone tells us nothing about persistence.
- EMBER-01 uses SchemeNo18. Its filter change needs quiet audio. Honor the
  platform block when that protection is unavailable. Only EMBER-01 uses UAC
  volume, entity 0x0A, channels 1 and 2. Compare both raw channel values.
- RAM A/B is the record's word: `ab.mode: ram` with `ab.ramWrite: proven`
  (Micro and KEYX). `ab.latch` says whether `01 0A` follows the bands: the
  Micro's does, the KEYX is never sent it in RAM. The KEYX's bands are read back
  and resent, and its B writes a LOW or HIGH PASS as PEAK 0 dB. Without the
  latch the boosted bands go first towards B and last back to A. A band 1
  write takes the preamp register into the KEYX's filters, so A/B waits until
  both are known alike (core-session `RamNotes`).
- The KEYX's send runs muted (`keyxWriteSequence`): register -40, stand-in,
  bands 2-8, the register, the real band 1, all read back. Cut off anywhere
  it must not be saved by anything else (`takesPreampIn` in the write guard).
  Only Micro, Echo-A and TRN have reset
  sequences. Back up all ten TRN bands even though reset covers eight.
- A boosted high shelf that overflows Q30 goes out as the low shelf of the
  same curve plus preamp (WalkPlayModelSpec.outgoing), unless the DAC was
  measured to play its registers. The PREAMP row and AUTO follow it.
  The TP65 turns the largest boosted shelves too, as its preamp stays at 0.
- Added templates have no settings, reset or RAM support. Their shorter commit
  omits 01 05 and 01 17. Never infer EMBER-01 features from SchemeNo18.
- Bind and classify per variant. Keep reset, settings and EQ commands separate.
  Permit temporary A/B only with proven RAM support. Never SAVE during A/B.

Depend only on core-model and core-device. Use suspend links and link.pause.
No I/O, clocks, threads, dispatchers or coroutine libraries in this module.
Keep a variant change here and in one record. Compare that model's TX bytes
and verify all other families' plans.lock files remain unchanged.
