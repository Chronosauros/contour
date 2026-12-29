# Contour device records

Use [record-v2.schema.json](record-v2.schema.json) (JSON Schema Draft 2020-12)
and run `RecordV2Validator.validate(record)` for the cross-field checks.
The [synthetic example](../../android/core-device/src/test/resources/example-v2.json)
shows the shape of the data. Its values are for tests only. Existing v1 records
still use the legacy generator during migration. Add `stage`, `addedAt`,
`transports`, `persistence`, `ab`, `timing`, `peqModel`, `settingsModel` and
`tested.hardwareProofs` alongside the original data. Use
`RecordV2Loader.load(text, expectedId)` to check a migrated file and
`RecordV2Loader.export(text)` to get the document covered by this schema.
The legacy USB product name `unknown` maps to an absent name for VID/PID matching.
A single named Custom bank maps to logical user slot 0. Unknown slot maps
grant no writable slots. An EQ switch does not create a bypass slot.

## Evidence for one model

Since 2026-12-14 a limit applies only to the model that supplied the evidence.
A shared chipset, family or protocol does not establish a limit. Give every
sourced value an `origin` and a non-blank `evidence` reference.

| Origin | Evidence to cite |
| --- | --- |
| `measured` | A measurement on this model, with the run and result |
| `readback` | A register dump or a write followed by a matching read |
| `vendor` | The manufacturer's specification or official tool version |
| `owner_policy` | A dated decision with its reason in `appPolicy` |
| `unverified_template` | The template and what still needs testing on this model |

Keep the six parts of `peq` separate.

- `vendorSpec` describes what the vendor exposes. Omit it if unknown.
- `stored` describes what the DAC keeps and returns, including shelf limits.
- `acoustic` describes how filters play. Establish `dspExecution` independently.
  `curveRateHz` (optional) is the rate the filters are computed at while a phone
  plays, measured on the model; Contour draws and computes AUTO at it, and at
  96 000 Hz without it. `designRateHz` is the rate the bytes are computed for.
  `blockTransform` (optional, `size` and `window: hann-hamming`) is for a DAC that
  filters in blocks of `size` samples with a step of half a block, measured: it
  holds one gain per bin, the magnitude of the whole EQ at `k x rate / size`,
  and a tone between the bins gets their mix through the window. The graph,
  AUTO and the fits then draw that, at `curveRateHz`.
  `preampInFront` (optional) is the part of the preamp that stands in front of the
  filters, measured; with 0.5 AUTO cuts twice the boost so that it cannot clip.
  With 0 none of it does: AUTO keeps the boost's own number and the room is made
  another way (`ownCut`).
  `ownCut` (optional) is the cut the DAC makes by itself in front of its filters,
  `db` dB once one gain register is above `aboveDb` dB, measured. With it the
  preamp register gives that level back, and a cut band makes the rest of the room.
- `wireEncoding` describes the bytes. A Q30 field alone cannot establish
  whether the DSP runs those coefficients or rebuilds a filter from registers.
- `appPolicy` records each deliberate override, its date and reason.
- `unknown` lists open questions. Omit optional unknown values instead of guessing.

For shelves, `wireEncoding.shelfQScale` and `shelfGainScale` multiply the
intended values before encoding the registers. A sourced `qShelfFallback`
permits Q coefficients for both shelves when the slope formula is undefined.
Use `qHighShelfFallback` for a high shelf alone. An absent flag grants no
exception. Give wrapping its own evidence in `wrapQ30`.

`wireEncoding.preampRegisterMax` is the highest preamp register the DAC plays
(absent: `stored.preamp.max`). `stored.preamp` stays what the DAC plays in all.

`wireEncoding.preampScale` is the preamp register over the preamp the DAC plays
(absent: 1). With it, `stored.preamp` and its `step` stay in played dB.

A setting may have a confirmed `storedWritable` while `acousticVerified` is false.
The optional `persist` flag describes a save request for a standalone setting.
A value of `false` means the operation sends no save. Omission leaves it unspecified.
Use finite ranges with `min <= max`. A fixed value can have equal bounds.
Review every path in `unverifiedFields` before promoting a record.

## Identity and safety

Use one file per model and an ISO date (`YYYY-MM-DD`) for `addedAt`.
Each transport has its own stage and read-only state. Put the primary numeric
VID and PID in `usb`, and list complete alternative identities in `altIds`.
Keep user, stock and bypass slot numbers disjoint. Only user slots may be written.
RAM A/B requires `ramWrite: proven` and a reference in `ab.evidence`.

Set `stage` on both the record and each transport. Review sees all stages,
Beta sees `beta` and `stable`, and Release sees only `stable`. Any stable stage
requires hardware evidence in `tested.hardwareProofs` and an exact entry
in `peq.unknown` for every unverified stored limit. For example, list
`stored.freqHz` for a template frequency range. G1 lists all templates,
including acoustic, vendor, encoding and setting fields, at every stage.

Keep model parameters in the record. When command order, encoding or
verification changes, implement a named `variant` in the family module.
Avoid JSON switches for new protocol branches. The family owns `driver`.

## Discovery features

[features.json](../../config/features.json) uses schema version 1 and the same
stages for shared probe and discovery switches. Keep entries sorted by unique
kebab-case `id`. Supply `area`, an English `description` and the exact Kotlin
`legacyFlag` during migration. Device and transport promotions belong in their
own records. The migration test compares Release with the legacy switches.
