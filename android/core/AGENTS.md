# DAC integration

`:core` adapts data between the editor and DACs, including devices under
test. Choose the source root by its consumers. Keep existing package names.

- `src/main/shared` is compiled in full by both JVM and Kotlin/JS. It holds
  EQ text import and export, fitting and their portable binary helpers.
  Fitting uses WalkPlay validation, so it sits above the family modules.
  Keep this directory platform independent. Never select files by name.
- `src/main/kotlin` is JVM-only. It connects the catalogue, HID reports and
  snapshots to NEW DAC discovery, recovery, local records and tester reports.
  The bench and parity tests also use the WalkPlay snapshot importer.
- `src/simulation` supplies fake ports for debug, perf and tests only.
  Keep replay fixtures and parity checks in `src/test`.

Put reusable profile maths in `:core-model`, device contracts and write
safety in `:core-device`, protocols in their families and session lifecycle
in `:core-session`. Keep UI, physical I/O and storage in platform adapters.
