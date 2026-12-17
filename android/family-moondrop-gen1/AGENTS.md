# Moondrop FreeDSP-Studio gen 1

Use the DUSK-SP or MAY record and research/protocol/PROTOCOL.md.
Gen1Codec and Gen1SuspendSession own the wire protocol. Gen1BoundDevice
validates each model. The core/native catalogue implements Gen1ModelSpec
for the synchronous facade. Keep this dialect separate from Dawn.

- HID report 1 uses control SET_REPORT(Output) and GET_REPORT(Input).
  Preserve the 62-byte report layout and the adapter's ID convention.
  Require both 61-byte payloads and supportsGetInputReport for writes.
  The adapter handles the wait before GET_REPORT inside request.
- Custom at index 0 is the only writable content. Protect presets 1 to 5.
  Reading while a preset is active can still return Custom metadata.
- Preserve the nine bands, five coefficient rate sets and metadata rounding.
  This dialect has no preamp. Coefficients cannot be read back directly.
- A commit may restart the device on a preset. Verify both the active
  selection and the rounded metadata after reconnect. An ACK is insufficient.
  Once the hub matches the return, use the new WriteGuard.verifyAfterReturn
  with the previous guard and the original plan. It permits one RAM select
  of Custom and a fresh read. Never retry a commit.
- MAY has its own evidence and release stage. DUSK-SP hardware results
  cannot establish a MAY write limit or promote its write support.

Depend only on core-model and core-device. Stay sans-IO with suspend links
and link.pause. No clocks, threads, dispatchers or coroutine libraries.
Keep a variant here and in its own record. Replay the relevant fixture
and check that the other families' plans.lock files remain unchanged.
