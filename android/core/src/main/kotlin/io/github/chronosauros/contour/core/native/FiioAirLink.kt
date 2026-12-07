package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.devices.GeneratedDevices

/**
 * The FiiO Air Link (USB 2972:0158, USB name exactly "FIIO Air Link", https://github.com/Chronosauros/contour/issues/17): a record on the existing FiiO protocol that nobody at Contour has ever opened. Its record
 * (`devices/fiio-air-link.json`) holds the USB identity and the HID layout of two web reports and devicePEQ's entry for the name; no protocol frame of this unit was ever seen, so no [FiioConfig.hardwareVerified] says it writes.
 *
 * The unit declares Output 7 and NO Input 7 (its replies come on Input 8 or 9 of the same collection), which no other FiiO DAC does: [CONFIG] is the record with [FiioConfig.replyOnCollectionInputs], and only that flag
 * makes the transport open it and take its replies that way ([NativeHidReports.Shape.qualifyCollectionReplies]); every other record keeps the strict rule.
 *
 * The same record is also found as USB 2972:4033 (`usb.altIds`, the unit on firmware 2.3.0, https://github.com/Chronosauros/contour/issues/56): the same exact USB name, but a descriptor with Output 7 AND Input 7 (64 bytes each)
 * in one collection and no Input 8 or 9. The reply rule is the one descriptor-driven function for both identities, so nothing here names a report id: under 0x0158 it finds Input 8 and 9, under 0x4033 Input 7. No frame
 * beyond the ones this record already sends (the FiiO ones of devicePEQ's entry for the name) goes to either.
 */
object FiioAirLink {
    /**
     * THE write switch of the FiiO Air Link, and with it the record itself. true = the Beta builds with the record: the Air Link is recognised by VID 0x2972, PID 0x0158 or 0x4033 (firmware 2.3.0) and the exact USB name "FIIO Air Link", read, and its EQ is written to
     * USER2 and USER3 (slots 8 and 9) in every build, release and beta included ([testerWrite]); its DAC page shows the risk notice of an added DAC. The reporter of issue 17 confirms it from the Beta: the unit is ADDED and read, a PEAK send comes
     * back VERIFIED, and the EQ STAYED after a replug. false = the record is not in this build at all (no recognition, no target, no rule): an Air Link is what 1.9.2 made of it, an unknown device that can be reported. The release sets it
     * false unless the reporter confirmed it; once a unit has taken a send, the record's `hardwareVerified` becomes true and this switch decides nothing more (set it true then).
     */
    const val AIRLINK_TESTER = false

    private val RECORD: FiioConfig = GeneratedDevices.FIIO_AIR_LINK

    /** The config the app drives the Air Link with: the record's, with the replies taken from the Input reports of Output 7's collection. */
    val CONFIG: FiioConfig = RECORD.copy(replyOnCollectionInputs = true)

    /** True for the Air Link's record itself, the config [CONFIG] stands in for. */
    internal fun isRecord(c: FiioConfig): Boolean = c === RECORD

    /** The record of the Air Link (what [io.github.chronosauros.contour.core.native.FiioCatalog.rules] lists while the switch is on). */
    internal val record: FiioConfig get() = RECORD

    /** The write of the Air Link is open in every build: nobody has confirmed a send ([FiioConfig.hardwareVerified] false) and its testers may try one. Anything else follows [FiioConfig.hardwareVerified]. */
    internal fun testerWrite(c: FiioConfig): Boolean = isRecord(c) && !c.hardwareVerified

    /**
     * An Air Link whose first read fails (the HID descriptor is rejected, or the unit does not answer: an older firmware may have no PEQ) is not a record any longer: the app shows no error, treats it as an unrecognised device until it is
     * detached, and the unknown-device card and report appear. Only this target, and only its first read of a connection.
     */
    fun fallsBackToReport(target: DeviceTarget, firstRead: Boolean): Boolean = firstRead && isAirLink(target)

    /** [target] is the Air Link (the only config that takes its replies from the Input reports of a collection). */
    fun isAirLink(target: DeviceTarget): Boolean = target.fiio?.replyOnCollectionInputs == true
}
