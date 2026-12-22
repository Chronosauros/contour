# KT Micro registers

Read the model record and research/protocol/PROTOCOL.md. KtFamilyDriver binds
v2 records. KtSuspendSession owns all exchanges, including the bench-only
reset flow. The core/native catalogue supplies added models and channel
policy through KtModelSpec. Keep NativePort compatibility in core.

Replay the four captured models with :bench:test --tests '*KtReplayStepLinkTest'.
The logs are under android/core/src/test/resources/bench/proven/. Allegro
eq-full predates frequency scaling. Keep its original-input mismatch visible.

- Resolve the exact USB product name. Allegro Mini and JM12 share an ID,
  as do CHU II DSP and AD1 Pro. AD1 uses the JM12 register layout.
- Select the map before decoding the bands. On S-Link KT_3016L the old
  0x24 through 0x2F area holds text. EQ enable moves to 0x34 and the
  band registers have a different order. Unknown layouts stay read-only.
- KT0231H (PJ3, #96) needs the exact name and six plausible pairs at
  0x35–0x40. Chorus shares the PID. Switch 0x34 uses bit 0, ACK is 0x4F.
  Here 0x3B belongs to a band. Never send Global Gain or CLEAR to PJ3.
  After SAVE and a replug, one PJ3 retained one PEAK setting in
  1.9.9-test1-beta (#96). Automatic restart and the design rate remain unconfirmed.
- Separate register values from playback. A measured 24 kHz design rate
  on one model cannot establish another model's rate. Check its evidence.
- Leave digital gain 0x66 untouched. Keep analog Global Gain 0x3B separate
  from the EQ and preamp. Factory clear requires its own reset approval.
- A SAVE (0x53) can drop the link. Declare a planned departure first when
  the variant requires it. Confirm the saved registers on a fresh session.
  A silent return leaves verification pending or unconfirmed.

Only core-model and core-device are dependencies. Use suspend links and
link.pause. Keep clocks, I/O, dispatchers and coroutine libraries out.
Add a variant in this module and its record. Replay the affected map and
keep the other families' plans.lock files unchanged.
