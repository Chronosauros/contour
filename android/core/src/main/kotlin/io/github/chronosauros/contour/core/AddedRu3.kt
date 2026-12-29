package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import kotlinx.serialization.json.*

/**
 * The record of an added Cayin RU3 (issue #114). Contour has not measured one. The ranges stay inside what others wrote to
 * a unit or read from one, and none of them is a proven limit.
 */
internal fun AddedDac.ru3Record(features: Set<String>, nameDigest: String): DeviceRecord? {
    if ("cayin-ru3" !in features || vid != CayinRu3.VID || pid != CayinRu3.PID || name != CayinRu3.PRODUCT ||
        bands != CayinRu3.BANDS) return null
    fun <T> open(value: T, evidence: String) = SourcedLimit(value, LimitOrigin.UNVERIFIED_TEMPLATE, "Issue #114: $evidence")
    val stored = PeqBounds(
        bands = open(bands, "the maker's app writes ten bands to Custom PEQ"),
        freqHz = open(RangeBounds(30.0, 16000.0), "29 to 10000 Hz was read from a unit, the app's flat bank goes to 16000 Hz"),
        gainDb = open(RangeBounds(-6.0, 9.0), "-6.2 to +9.3 dB was read from a unit"),
        q = open(RangeBounds(0.35, 2.0), "0.34 to 2 was written to or read from a unit"),
        types = open(offeredTypes, "PEAK is the type the maker's app was seen to write"))
    val users = setOf(CayinRu3.CUSTOM_PEQ)
    return DeviceRecord(
        id = "user-added:${kind.name}:${vid.toString(16)}:${pid.toString(16)}:0:$nameDigest",
        name = name, vendor = "User added", stage = Stage.REPORT, addedAt = "2026-12-27", tested = TestedEvidence(),
        family = FamilyId.WALKPLAY, variant = CayinRu3.VARIANT,
        transports = listOf(TransportSpec(TransportKind.USB_HID, Stage.REPORT, false,
            UsbIdSpec(vid, pid, name, matchByName = true))),
        peq = PeqModel(null, stored, AcousticModel(open(DspExecution.UNKNOWN, "nobody has measured the output"),
            open(1.0, "Q field is Q x 256"), open(ShelfForm.Q, "shelves are not offered")),
            WireEncodingSpec(CayinRu3.VARIANT), emptyList(), emptySet()),
        slots = SlotSpec(users, (1..8).toSet(), setOf(0), CayinRu3.MODES, NamesMode.NONE),
        settings = emptyList(), ab = AbSpec(RamWriteStatus.UNKNOWN, AbMode.NONE),
        persistence = PersistenceSpec(WriteMode.EXPLICIT_SAVE), timing = TimingSpec(25, 300, 0),
        driver = buildJsonObject {
            put("userAdded", true)
            put("reportId", CayinRu3.REPORT_ID)
            put("firmware", CayinRu3.FIRMWARE)
        })
}
