package io.github.chronosauros.contour.core.native

import kotlinx.serialization.json.*
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.walkplay.WalkPlaySuspendSession
import io.github.chronosauros.contour.family.walkplay.WalkPlaySnapshot as Snapshot

/**
 * A WalkPlay DAC a [WalkPlaySession] can drive. [protocol] is the code the app runs for it (planner, write sequence, parsers),
 * so the frames are the app's. [types] are the filter types the profile offers; [hardwareVerified] is false for a DAC no
 * write of Contour ever reached. The Moondrop Echo-A has no protocol of its own: it is a SchemeNo11 row of devicePEQ's catalog
 * (8 bands), driven by the Protocol Micro's code. [caps] are the limits the planner holds a band to: the protocol's own, or the
 * record's for the Echo-A (PK, LS, emulated HS, LP, HP; gain +-10 dB, Q 0.1-10). [preampMaxDb] is the top of the device preamp the planner takes:
 * the Micro's +6 dB does not enable [ProtocolMicro.echoAPositivePreampOn] for the Echo-A. Added profiles retain a ceiling of zero.
 *
 * [hardwareVerified] is the profile's own flag (what is proven); whether the app WRITES it is [writeOn] ([Proven.on]). [capsOverride] and [preampMaxOverride] replace the
 * protocol's current caps and preamp top (the bench and the tests widen a profile with them); null follows the protocol, which follows the gate at the time of the call.
 */
data class WalkPlayProfile(
    val id: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val protocol: WalkCase,
    val types: Set<FilterType>,
    val schemeNo: Int,
    val hardwareVerified: Boolean,
    /** The literal USB product string, where one was read; null = not recorded. */
    val usbName: String? = null,
    val capsOverride: DeviceCapabilities? = null,
    val preampMaxOverride: Int? = null,
) {
    /**
     * A DAC the person added (TEST, [TestDac.forAdded][io.github.chronosauros.contour.core.TestDac.forAdded]): its own write ([writeSequence]) and [WalkPlayGuard]'s allow-list of writes. The [id] says it
     * ([WalkPlayProfiles.ADDED_ID]): a record's profile has the same fields as before, so the catalog golden stays.
     */
    val added: Boolean get() = id.startsWith(WalkPlayProfiles.ADDED_ID)
    val bands: Int get() = protocol.caps.bands
    val caps: DeviceCapabilities get() = capsOverride ?: protocol.caps
    val preampMaxDb: Int get() = preampMaxOverride ?: if (protocol == WalkCase.MICRO && productId == WalkPlayProfiles.ECHO_A_PRODUCT_ID) ProtocolMicro.ECHO_A_PREAMP_MAX_EFFECTIVE_DB else protocol.preampMax
    /** The app writes this DAC: its flag is proven, or this is a review build. */
    val writeOn: Boolean get() = Proven.on(hardwareVerified) &&
        (protocol != WalkCase.EPZ_TP65 || WalkPlayProfiles.tp65WriteEnabled)
    /** The reports of one send: the protocol's ([WalkCase.writeSequence]), for an added DAC [WalkPlay.addedWriteSequence] whatever code plans it. */
    fun writeSequence(plan: DevicePlan.Ready, slot: Int, current: List<WalkPlay.Registers>? = null): List<WalkPlay.Step> =
        WalkPlay.convertOverflow {
            spec().writeSequence(plan.wire(), slot, current?.map { it.wire() }).map { WalkPlay.Step(it.report, it.delayAfterMs) }
        }
}

object WalkPlayProfiles {
    // Identity, name, filter types and SchemeNo of every profile are its record's (devices/*.json); what stays here is which protocol code drives it and
    // the historical verification flags used by the app.
    val ECHO_A_PRODUCT_ID = Discovery.usb("moondrop-echo-a").pid
    /** What the id of every added DAC's profile starts with ([WalkPlayProfile.added]); no record id does. */
    const val ADDED_ID = "added-"

    /**
     * THE verification flag of the Echo-A EQ write (PEAK, LOW SHELF and the emulated HIGH SHELF, LOW PASS, HIGH PASS, preamp -30..0). True since the desk measurement of 25.10.2026 at a
     * 48 kHz stream (run 2026-10-25-moondrop-echo-a-05-mac-eqtest-48k: PK, shelf mix with the emulated HS, preamp -6, LP and HP all PASS; the DSP is fixed and does not follow the stream).
     * False would keep the Echo-A read only, with the "not verified on hardware" label. Its reset and mic stay as they were (reset behind [WalkPlayReset.VERIFIED], mic read only), and a
     * positive preamp stays off ([ProtocolMicro.echoAPositivePreampStored]).
     */
    const val ECHO_A_HARDWARE_VERIFIED = true

    private fun stable(id: String, protocol: WalkCase, hardwareVerified: Boolean = true) = protocol.caps.let { c ->
        val scheme = protocol.case.bound.record.driver.getValue("schemeNo").jsonPrimitive.int
        WalkPlayProfile(id, c.name, c.vendorId, c.productId, protocol, c.types, scheme, hardwareVerified, protocol.case.bound.record.transports.single().usb!!.productName)
    }
    val micro = stable("micro", WalkCase.MICRO)
    val max = stable("max", WalkCase.MAX)
    val trn = stable("trn", WalkCase.TRN)
    /** The Tanchjim Space II: written and read back on a unit from the Mac (runs 2026-11-13-tanchjim-space-ii-01-mac to -04-mac-max) and from a phone (edge profile VERIFIED, a replug kept it, 13.11.2026), so it writes in every build. */
    val space2 = stable("space-2", WalkCase.SPACE_2)
    /**
     * THE write flag of the EPZ TP65 (supported since 1.8.2; tested by a TP65 owner, https://github.com/Chronosauros/contour/issues/6). True since 1.8.1-tp65test3: the read-only 1.8.0-tp65test2 passed on
     * the unit (issue comment of 26.11.2026: firmware 0.4, all ten bands and the preamp as on Windows, byte for byte, over a replug) and its owner asked for the TP65 write. The write is
     * the TP65's own ([WalkPlay.tp65WriteSequence]): only the band frames and the RAM apply `01 0A` its owner validated (Windows, 25.11.2026), the changed bands only, no preamp, `01 05`,
     * `01 17` or flash `01 01 01`, and [WalkPlayGuard] refuses every other frame for it. (1.8.0-tp65test1 had it true on the Space II's sequence, 1.8.0-tp65test2 false.) The tp65test3
     * PEAK sends passed on the unit (issue comment of 26.11.2026, five sends VERIFIED, byte for byte after a replug and on Windows); 1.8.1-tp65test4 added the two shelves on the same frames,
     * and they passed too (issue comment of 27.11.2026: LOW SHELF 100 Hz and HIGH SHELF 4000 Hz at -6 dB, then flat, each VERIFIED, the frames byte for byte as planned). 1.8.2 ships it unchanged.
     */
    val tp65WriteEnabled: Boolean get() = !WalkCase.EPZ_TP65.model.readOnly
    val tp65 = stable("epz-tp65", WalkCase.EPZ_TP65)
    /**
     * THE write flag of the AFUL EMBER-01. True since the phone check of 05.12.2026 (Pixel 9 Pro, run 2026-12-05-aful-ember-01-31-phone): six sends VERIFIED, ten bands with every type at the edges among them, and the EQ the same
     * after 29 s without power. False would show it read only in a release.
     */
    const val EMBER_01_VERIFIED = true
    val ember01 = stable("ember-01", WalkCase.EMBER_01, EMBER_01_VERIFIED)
    val echoA = CatalogCase.get("moondrop-echo-a").caps.let { c ->
        WalkPlayProfile("echo-a", c.name, c.vendorId, c.productId, WalkCase.MICRO, c.types, 11,
            ECHO_A_HARDWARE_VERIFIED, Discovery.usb("moondrop-echo-a").productName, c)
    }
    val keyx = stable("keyx", WalkCase.KEYX)
    val scheme15 = stable(ADDED_ID + "scheme-15", WalkCase.SCHEME_15)
    val scheme16 = stable(ADDED_ID + "scheme-16", WalkCase.SCHEME_16)
    val scheme18Shelves = stable(ADDED_ID + "scheme-18-shelves", WalkCase.SCHEME_18_SHELVES)
    val all = listOf(micro, max, trn, echoA, space2, tp65, ember01)

    fun find(vendorId: Int, productId: Int): WalkPlayProfile? = all.singleOrNull { it.vendorId == vendorId && it.productId == productId }

    /** The profile of a WalkPlay protocol the stable app drives (Micro, Max, TRN). */
    fun of(protocol: WalkCase): WalkPlayProfile = when (protocol) {
        WalkCase.MICRO -> micro
        WalkCase.MAX -> max
        WalkCase.TRN -> trn
        WalkCase.SPACE_2 -> space2
        WalkCase.EPZ_TP65 -> tp65
        WalkCase.EMBER_01 -> ember01
        WalkCase.KEYX -> keyx
        WalkCase.OCTAVE -> stable("nicehck-octave", WalkCase.OCTAVE)
        WalkCase.SCHEME_15 -> scheme15
        WalkCase.SCHEME_16 -> scheme16
        WalkCase.SCHEME_18_SHELVES -> scheme18Shelves
    }
}

/** What one read of a WalkPlay DAC returned (the app's DacSnapshot without the timing). */
data class WalkPlaySnapshot(val firmware: String, val slot: Int, val bands: List<WalkPlay.DeviceBand>, val preampDb: Int)

/** One settings row as the DAC reported it ([WalkPlaySession.readSettings]); [value] null = the DAC did not answer (or the bytes made no sense). */
data class WalkPlayReading(val id: String, val value: Int?)

internal fun WalkPlayProfile.spec() = protocol.spec(caps, preampMaxDb).copy(
    id = id, name = name, added = added, ram = id == "micro" && protocol == WalkCase.MICRO,
    readOnly = protocol == WalkCase.EPZ_TP65 && !WalkPlayProfiles.tp65WriteEnabled,
    verbose = Proven.channel == BuildChannel.PERF,
)

private fun Snapshot.legacy() = WalkPlaySnapshot(firmware, slot, bands.map { it.legacy() }, preampDb)
private fun WalkPlaySnapshot.wire() = Snapshot(firmware, slot, bands.map { it.wire() }, preampDb)

/** Synchronous compatibility for DacClient and the rig. All transfers run in the family. */
class WalkPlaySession(val profile: WalkPlayProfile, port: NativePort) {
    private val link = NativePortReportLink(port, { false }, controlInput = false,
        supportsUacClassRequest = profile.protocol == WalkCase.EMBER_01)
    private val session = WalkPlaySuspendSession(profile.spec(), link, link::guard, port::log)
    private val p get() = profile.protocol
    val lastPlan get() = session.lastPlan?.legacy() as? DevicePlan.Ready
    val lastSlot get() = session.lastSlot
    val lastSettingBefore get() = session.lastSettingBefore

    fun read() = runNative { session.read() }.legacy()

    /** What the app would write for [eq]: the protocol's plan (the Micro's planner holds a band to this profile's own [WalkPlayProfile.caps]), narrowed to the types this profile offers. */
    fun plan(eq: Profile): DevicePlan {
        if (p == WalkCase.MICRO) return ProtocolMicro.plan(eq, profile.caps, profile.preampMaxDb)
        val plan = p.plan(eq.bands, eq.preampDb, profile.caps)
        if (plan !is DevicePlan.Ready) return rename(plan as DevicePlan.Rejected)
        // A stock profile offers what its protocol offers now (the TRN's LOW PASS and HIGH PASS follow [io.github.chronosauros.contour.core.ProtocolTrn] and the gate); a widened one only its own types.
        val offered = if (profile.capsOverride == null) profile.types + p.caps.types else profile.types
        val refused = eq.bands.withIndex().filter { (_, b) -> b.enabled && b.type !in offered }
            .map { (i, b) -> "Band ${i + 1}: ${b.type} is not offered for ${profile.name} (${offered.sorted().joinToString()})" }
        return if (refused.isEmpty()) plan else DevicePlan.Rejected(refused)
    }

    private fun rename(r: DevicePlan.Rejected): DevicePlan.Rejected =
        if (profile.name == p.caps.name) r else DevicePlan.Rejected(r.issues.map { it.replace(p.caps.name, profile.name).replace(p.caps.name.removePrefix("CrinEar Protocol "), profile.name) })

    /** The EQ a read holds, as the app imports it (the EMBER-01: the registers as they stand, which is what the rig writes back); rejected when it cannot be re-encoded exactly. */
    fun importExact(s: WalkPlaySnapshot): DacImport =
        if (p == WalkCase.MICRO) ProtocolMicro.importExact(s.bands, s.preampDb, profile.caps, profile.preampMaxDb) else p.importExact(s.bands, s.preampDb, profile.caps, asHeld = true)

    /** Frames [writePlan] puts on the wire (requests and reports), for a progress bar: the read before (the whole state on Max and TRN,
     * version and slot on Micro), every report of the write sequence, the read-back. */
    fun plannedFrames(plan: DevicePlan.Ready): Int =
        (if (p.experimental) profile.bands + 3 else 2) + runCatching { profile.spec().writeSequence(plan.wire(), 0).sumOf { 1 + (if (it.preampReads != null || it.bandReads != null) 1 else 0) } }.getOrDefault(plan.bands.size + 8) + profile.bands + 3

    fun writeTemporary(bands: List<WalkPlay.BandWrite>, slot: Int, explicitHold: Boolean) =
        WalkPlay.convertOverflow { runNative { session.writeTemporary(bands.map { it.wire() }, slot, explicitHold) } }

    fun probeRequest(report: ByteArray, command: Int) = runNative { session.probeRequest(report, command) }

    fun write(eq: Profile, explicitHold: Boolean): WriteOutcome<WalkPlaySnapshot> {
        val plan = when (val r = plan(eq)) {
            is DevicePlan.Rejected -> throw java.io.IOException(r.issues.joinToString("; "))
            is DevicePlan.Ready -> r
        }
        return writePlan(plan, explicitHold)
    }

    fun writePlan(plan: DevicePlan.Ready, explicitHold: Boolean, slotByte: Int? = null): WriteOutcome<WalkPlaySnapshot> =
        runNative { session.writePlan(plan.wire(), explicitHold, slotByte) }.let {
            WriteOutcome(it.verified, it.pending, it.reason, it.readback?.legacy())
        }

    fun mismatches(plan: DevicePlan.Ready, back: WalkPlaySnapshot, slot: Int) =
        session.mismatches(plan.wire(), back.wire(), slot)

    fun readSettings(rows: List<DacSetting> = WalkPlaySettings.of(profile)) =
        runNative { session.readSettings(rows.map { it.wireRow() }) }.map { WalkPlayReading(it.id, it.value) }

    fun writeSetting(id: String, value: Int, explicitHold: Boolean, save: Boolean = false) =
        runNative { session.writeSetting(id, value, explicitHold, save) }.let {
            WriteOutcome(it.verified, it.pending, it.reason, it.readback)
        }

    fun captureForReset(explicitUserAction: Boolean, takenAtMs: Long) =
        runNative { session.captureForReset(explicitUserAction, takenAtMs) }.legacy()

    fun factoryReset(ticket: WalkPlayResetTicket, log: (String) -> Unit = {}) =
        runNative { session.factoryReset(ticket, log) }

    fun restoreAfterReset(backup: WalkPlayResetBackup, settingRows: List<DacSetting> = WalkPlaySettings.of(profile),
                          log: (String) -> Unit = {}) =
        runNative { session.restoreAfterReset(backup.wire(), settingRows.map { it.wireRow() }, log) }
}
