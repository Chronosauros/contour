package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.devices.GeneratedDevices

/**
 * The FiiO Air Link (USB 2972:0158, USB name exactly "FIIO Air Link", https://github.com/Chronosauros/contour/issues/17): a record on the existing FiiO protocol that nobody at Contour has ever opened. Its record
 * (`devices/fiio-air-link.json`) holds the USB identity and the HID layout of two web reports and devicePEQ's entry for the name. Since 1.9.6-test7 its [FiioConfig.hardwareVerified] is true: on firmware 2.3.0 an owner's
 * unit took a 10-band send from the Beta 1.9.6-test6 to Custom2 (slot 161), kept it over an unplug (Contour's unplug check, issue 56, 09.12.2026) and played a PEAK at 1000 Hz by ear. Nothing of 0158 (firmware 1.4.0) was written.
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
     * 09.12.2026 (1.9.6-test7): `hardwareVerified` is true, so this switch only keeps the record in the build; the Air Link has no risk notice, no unplug check and no TEST mark, and writes the USER slot it is on ([CONFIG]).
     */
    const val AIRLINK_TESTER = true

    private val RECORD: FiioConfig = GeneratedDevices.FIIO_AIR_LINK

    /**
     * The USER slots of FiiO's newer firmware numbering (USER1-USER3 = 160-162, as the K13 R2R, JIEZI and SnowSky Tiny A use them). 09.12.2026, Beta 1.9.6-test4, the tester of issue 56 on firmware 2.3.0: a send
     * to slot 8 failed twice at the slot check ("The DAC switched to a different slot than expected"), before any band frame, while FiiO Control showed the unit on Custom2 - devicePEQ's USER2 is slot 8,
     * so on this firmware either Custom2 is another number or the slot reply comes late. Neither is known from a frame (the reports carry none), so [CONFIG] covers both and nothing here is measured.
     */
    internal val NEWER_USER_SLOTS: Map<Int, String> = mapOf(160 to "USER1", 161 to "USER2", 162 to "USER3")

    /**
     * The config the app drives the Air Link with: the record's, with the replies taken from the Input reports of Output 7's collection, and the slot rules of 09.12.2026:
     * - the USER slots are devicePEQ's 8 and 9 plus [NEWER_USER_SLOTS]; a send goes to the one the DAC is on ([FiioConfig.writesActiveUserSlot]), so a unit on Custom2 is written there with no preset
     *   switch whatever its number is; a unit on a factory preset is switched to slot 8 and, if it does not confirm, to 161 ([FiioConfig.fallbackDestination]; both are USER2 in their numbering);
     * - the slot is asked up to six times after a switch ([FiioConfig.slotConfirmQueries], about 2 s) before the send is refused; a refused send has written nothing.
     */
    val CONFIG: FiioConfig = RECORD.copy(
        replyOnCollectionInputs = true,
        userSlots = RECORD.userSlots + NEWER_USER_SLOTS.keys,
        declaredWritableSlots = RECORD.declaredWritableSlots + NEWER_USER_SLOTS.keys,
        slotLabels = RECORD.slotLabels + NEWER_USER_SLOTS,
        writesActiveUserSlot = true,
        slotConfirmQueries = 6,
        fallbackDestination = 161,
    )

    /** True for the Air Link's record itself, the config [CONFIG] stands in for. */
    internal fun isRecord(c: FiioConfig): Boolean = c === RECORD

    /** The record of the Air Link (what [io.github.chronosauros.contour.core.native.FiioCatalog.rules] lists while the switch is on). */
    internal val record: FiioConfig get() = RECORD

    /** The Air Link record while its [FiioConfig.hardwareVerified] is false (before 1.9.6-test7): the write was open in every build for its testers. Since 1.9.6-test7 false: the record is verified. Anything else follows [FiioConfig.hardwareVerified]. */
    internal fun testerWrite(c: FiioConfig): Boolean = isRecord(c) && !c.hardwareVerified

    /**
     * An Air Link whose first read fails (the HID descriptor is rejected, or the unit does not answer: an older firmware may have no PEQ) is not a record any longer: the app shows no error, treats it as an unrecognised device until it is
     * detached, and the unknown-device card and report appear. Only this target, and only its first read of a connection.
     */
    fun fallsBackToReport(target: DeviceTarget, firstRead: Boolean): Boolean = firstRead && isAirLink(target)

    /** [target] is the Air Link (the only config that takes its replies from the Input reports of a collection). */
    fun isAirLink(target: DeviceTarget): Boolean = target.fiio?.replyOnCollectionInputs == true
}
