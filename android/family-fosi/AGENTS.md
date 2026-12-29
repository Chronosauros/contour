# Fosi Audio DS3

Start with devices/fosi-audio-ds3.json and research/protocol/PROTOCOL.md.
Use FosiFamilyDriver.bind(record).forUsb(...) for the attached identity.
FosiDeviceSession uses WriteGuard. FosiSuspendSession also backs the
synchronous FosiSession adapter in core/native and the direct bench replay.

- DS3 UAC 2.0 (152A:889B) has 32 bands. UAC 1.0 (20B1:80D5) has eight.
  Bind the actual route. Keep firmware and mode evidence separate.
- Use HID Output 1 and the Feature 1 mailbox. A previous reply can linger.
  Correlate command, slot and band before accepting it. Ask 8B FF twice.
  Require both 63-byte reports. Retry reads only. Check FosiFrameAllowList
  for every request and terminal send.
- Allow the boot interval before trusting the active state. For mode changes
  pass settingDeparture to WriteGuard before sending 9B or A4, then read
  the new route. A disconnect alone proves nothing.
- Require a supported layout, firmware and upsampling state. Only USER slots
  7 to 9 can take EQ writes. Protect factory slots 0 to 6.
- Check every band before gain, name and selection. Compare the entire
  state afterward. A name read immediately after a rename can be volatile.
- Preserve FosiPlay's distinction between held values and played filters.
  Keep shelf compensation and rounding specific to measured behavior.

Depend only on core-model and core-device. Use suspend links and link.pause.
No clocks, platform I/O, dispatchers or coroutine libraries.
Keep a variant change here and in the record. Replay both USB layouts
and keep every other family's plans.lock files unchanged.

## Fosi Audio C1

The second model of this family (devices/fosi-audio-c1.json, PROTOCOL.md "Fosi Audio C1"),
in the `C1*` files. `FosiFamilyDriver` picks by record id in the two-argument `bind` (the one
the catalogue uses); the one-argument `bind` is the DS3's and refuses the C1. The command numbers overlap, so
nothing of the DS3 (frames, filter laws, slots, settings) is shared except the report envelope.
`B9` writes the ACTIVE mode: check `B8` before the first band and after the last. Both
switches (`A5`, `B6` EQ) gate the EQ, and the 8-band EQ stays off. No write has been tried on
a unit: `C1Play` is the identity, `driver.modeSave` keeps `C8` closed, and `minFirmware`,
modes and identity come from the record. `C1TestLink` must stay portable (web tests use it).
