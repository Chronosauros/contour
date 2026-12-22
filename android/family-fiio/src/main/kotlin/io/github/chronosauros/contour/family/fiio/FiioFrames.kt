package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Band

/** Logical HID payloads only: report ID, descriptor size and padding belong to transport.
 * Source: devicePEQ@0617f382e76629792a5933e6933e4b396a756a93,
 * devicePEQ/fiioUsbHidHandler.js L321-535; compensation.js L418-442.
 * Replies contain opaque sequence/checksum bytes and sometimes stale trailing report data.
 * Neither is a proven acknowledgement, checksum algorithm, or persistence guarantee.
 */
enum class FiioEffect { READ_ONLY, SELECT_ACTIVE_USER_BANK, SELECT_BYPASS_SLOT, WRITE_ACTIVE_BANK, SAVE_USER_BANK, RENAME_USER_BANK, WRITE_SETTING, FACTORY_RESET }
data class FiioFrame(val reportId: Int, val bytes: List<Int>, val effect: FiioEffect) {
    fun payload(): ByteArray = bytes.map { it.toByte() }.toByteArray()
}
data class FiioRegisters(val index: Int, val frequencyHz: Int, val gainTenths: Int, val qHundredths: Int, val typeCode: Int)
data class FiioSnapshot(val productName: String, val activeSlot: Int, val count: Int, val preampTenths: Int, val bands: List<FiioRegisters>)
data class FiioExactEq(val bands: List<Band>, val preampDb: Double)
enum class FiioSaveVerification { POST_SAVE_READ_REQUIRED, RECONNECT_AND_READ_REQUIRED }
/** The selection barrier MUST complete before writes: select -> query slot -> complete backup.
 * No mutation on connect, automatic pull, local picker change, or plan compilation.
 * Caller must correlate report ID, command AND index; sequential queries are recommended.
 * Abort on timeout, duplicate/conflicting response, slot drift, or incomplete read.
 */
data class FiioWritePlan(
    val productName: String,
    val targetSlot: Int,
    val expected: FiioSnapshot,
    val selection: FiioFrame,
    val selectionVerification: FiioFrame,
    val backupQueries: List<FiioFrame>,
    val writes: List<FiioFrame>,
    val save: FiioFrame,
    val verificationQueries: List<FiioFrame>,
    val saveVerification: FiioSaveVerification,
    val delayAfterCountMs: Int = 100,
    val delayBeforeSaveMs: Int = 100,
    // KA15 stops answering for a while after a bank switch and after a flash save (200 ms was too short).
    val delayAfterSelectMs: Int = 300,
    val delayAfterSaveMs: Int = 800,
)


/** CRC-8/MAXIM (poly 0x31 reflected, init 0), as the official web app computes it. */
internal fun crc8Maxim(bytes: List<Int>): Int {
    var crc = 0
    for (b in bytes) {
        crc = crc xor b
        repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8C else crc ushr 1 }
    }
    return crc
}
