# Session boundary

Share the Kotlin sources with the web build. No java.* or android.* imports.
Keep all family adapters in Families.kt. Register each FamilyId once.
DeviceCatalog loads checked records lazily. DeviceResolver matches channel,
transport and name. EndpointSelection prefers USB and preserves ambiguity.

SessionContracts.kt defines the platform boundary. The application supplies
an application-lived scope, complete ordered snapshots, a monotonic Clock,
a durable JournalStore and a LinkOpener. Use fresh physical IDs. Adapters
suspend for I/O, check the handle per transfer and close on cancellation.
Keep serials, local keys and handles out of diagnostics.

DeviceHub owns connections, permissions, epochs, cancellation and timeouts.
SessionRunner orders callbacks on one lane and holds the I/O mutex across
pauses and readback. Run commands against the epoch captured by the UI.
SessionLifecycle owns the phase and the published HubState. Opening reserves
a target, Linked binds it to a connection, Away keeps only the pending
return and Idle has neither. A temporary ambiguous preview stays in Opening.
A reset blocks the old handle until a full snapshot shows it absent, even
if the pending return has already expired.

ReadFlow preserves the exact driver state. SendFlow plans a frozen profile
or setting on an explicit gesture. Issue one token per action. Never send
from a slider. Only WriteGuard may opt into GuardedWrite. No opt-in here.
BackupFlow binds each reset step to its own approval and captured bytes.
Temporary RAM A/B requires proven support and never saves or reports Verified.

Register a planned departure before TX. PendingReturn.decide in
VerifyAfterReturnFlow.kt evaluates one snapshot and a monotonic time.
Keep the priority order there. Exclude existing Bluetooth handles from
selection and check physical absence against the complete snapshot.
Only DeviceHub records evidence and opens a link. If the device returns
inside TX, re-evaluate after retiring the writer. VerifyAfterReturnFlow
continues the same action with a fresh guard on a unique permitted match
of record, route, USB IDs and identity. The deadline is exclusive.
Finish through DeviceHub.settle, including a successful reset comparison
which keeps restore available without issuing a verification verdict.
PendingWriteJournal records the comparison target before mutation and
reconciles once on cold read. Never retry SAVE or guess between devices.

Use runTest, the virtual clock and the shared family test links. Cover
detach inside TX, stale queued actions, mismatches and process death.

Observe DeviceHub.uiState. Keep platform strings out of session failures.
Use the hub-owned settings queue, slots, ab, reset, probe and testerWatch.
Provide atomic BackupStore, LedgerStore and per-model AbOptInStore adapters
for persistence. Defaults are process-local. Never persist endpoint IDs.
SettingsQueue coalesces pending taps before taking the next I/O turn.
Scan reads the active slot unless the user approves safe USER visits.
A host that reports playback gets BackgroundReads: after the first EQ the
unknown USER banks, then the settings. On USB these play while they are read, so wait
for silence, stop between two exchanges for any gesture and release the I/O
mutex only with the DAC back on its bank. WireMode.BACKUP allows nothing but
reads and USER selections there. Never report these reads as user actions.
Stored ledger entries never grant permission to overwrite a slot.
RAM A/B excludes LP/HP unless the driver flattens them
(`BoundDevice.abFlattensPass`). While B is in RAM the hub refuses every
operation that may save. Until a read gives A again or an EQ is verified,
what was read is never sent for the person (settings, names, MAX VOLUME,
reset backup). A is kept by unit across connections and app starts
(`RamNotes`, written before the first B frame, cleared by a read of A, a way
back read band by band or a verified send). A DAC with `takesPreampIn` owes A
the same way from the first frame of a send until it verifies, is offered RAM
A/B only on the EQ of a verified send or of a plug-in the running app saw, and
is otherwise written an identical send. Slot A/B requires model support, opt-in and a
confirmed unused, freshly inspected neutral bank. Never reuse consent.
A reset comparison or tester check needs an observed physical absence.
Do not infer a replug from permission changes or a SAVE reboot.
Probe one candidate through WriteGuard.probe. Never sweep unknown USB IDs.
