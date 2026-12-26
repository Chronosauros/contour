# Moondrop Dawn Pro 2 and FreeDSP Mini

Read the model record and research/protocol/PROTOCOL.md. MoondropBoundDevice
validates each variant. MoondropDeviceSession uses WriteGuard and delegates
to MoondropSuspendSession. The core/native catalogue implements
MoondropModelSpec for the synchronous facade. Echo-A belongs to WalkPlay.
DUSK-SP and MAY use gen 1.

- Both variants use HID 0x4B, 63 payload bytes. Dawn matches the literal
  DAWN PRO2 name. Mini matches by VID/PID alone. Keep the read lengths,
  write permissions and evidence separate in MoondropFrameAllowList.
- Dawn may ignore SELECT 7 and stay on bank 9. Echo the global gain,
  verify all eight bands and check the requested pre-gain. The standalone
  pre-gain setting uses tenths of a dB and never saves. No offset save.
- Dawn uses 96 kHz on the wire and measured 48 kHz register playback.
  Its shelf Q register carries intended Q times sqrt(2). Only Dawn has
  evidence for Q30 wrapping and the fallback for an undefined slope.
- MiniSession reads slot 7 from band replies. No slot or global gain
  command. Design from rounded registers, never send signed Q30 overflow:
  a boosted high shelf goes out as the low shelf of the same curve.
  The wire slope is known, acoustic execution is unknown.
- On Mini lower pre-gain first. Raise it only after checking bytes 7..35
  of all bands. Compare before saving and verify again after both saves.
  Issue #2 supplies real initial band reads only. Keep the synthetic
  write model separate from hardware captures.

Use only core-model and core-device. Use suspend links and link.pause for
all timing. No platform I/O, clocks, dispatchers or coroutine libraries.
Replay both dialects separately. Keep other families' plans.lock unchanged.
