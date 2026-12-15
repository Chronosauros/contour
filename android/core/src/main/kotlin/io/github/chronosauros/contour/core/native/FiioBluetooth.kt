package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.FilterType

/**
 * The optional `bluetooth` block of a FiiO-family record (devices/README.md): how the unit is reached over Bluetooth Classic instead of USB HID.
 * Only the SnowSky RETRO NANO has one. It speaks Qualcomm GAIA v1 frames over an RFCOMM (SPP) channel; [FiioGaiaSession] drives it and returns the
 * same states as the USB FiiO session. Plain data: the frames and the whitelist live in [GaiaCodec], the Android socket is the app's [GaiaPort].
 *
 * Whether a build offers the transport at all is [RetroNanoBluetooth.RETRO_NANO_BT_TESTER] (see [io.github.chronosauros.contour.core.DeviceTarget.bluetooth]);
 * this block only says how the unit would be spoken to.
 */
data class FiioBluetooth(
    /** "rfcomm": Bluetooth Classic serial channel found by [sdpUuid]. */
    val transport: String,
    /** The SDP service class the RFCOMM channel is looked up by (Serial Port Profile, 00001101-0000-1000-8000-00805f9b34fb). */
    val sdpUuid: String,
    /** The Bluetooth device name the unit advertises. */
    val name: String,
    /** "fiio-gaia-v1". */
    val protocol: String,
    /** The GAIA vendor id every frame carries (Qualcomm, 0x000A). */
    val vendor: Int,
    /** USB USER slot (160-162) -> the slot byte of the Bluetooth band and preamp commands (0-2). */
    val userSlotIndex: Map<Int, Int>,
    /** USB USER slot -> the preset id `04 13 04` selects and `04 03 04` answers (0xA0-0xA2). */
    val presetIds: Map<Int, Int>,
    /** Filter type -> the type byte of a band over Bluetooth. Every type here is also in the record's `peq.types` (the USB code); the two maps are joined by type, never by number. */
    val types: Map<FilterType, Int>,
    /** How long one request waits for its reply. The unit answers 30-450 ms after the request. */
    val ackTimeoutMs: Int,
)

/**
 * THE switch of the Bluetooth transport of the SnowSky RETRO NANO. false = nothing in the app changes: [io.github.chronosauros.contour.core.DeviceTarget.bluetooth] is null and no screen
 * offers the transport. true = the target exposes its [FiioBluetooth] block and the app may open the RFCOMM channel: the Beta since 1.9.8-test1, every build since 1.9.9
 * (verified on the owner's unit 11.12.2026, run 2026-12-11-snowsky-retro-nano-bt-ondemand).
 * [FiioGaiaSession] itself does not read it (the tests drive the session with the switch false).
 * The site's Bluetooth mark on contoureq.app follows this constant too (android/tools/site/devices/badges.py reads the line below): keep it a
 * single `const val` line whose value is the literal true or false.
 */
object RetroNanoBluetooth {
    const val RETRO_NANO_BT_TESTER = true
}
