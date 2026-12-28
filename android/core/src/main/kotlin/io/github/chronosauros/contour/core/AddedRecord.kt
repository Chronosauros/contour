package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.AddedDac.Kind.*
import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtRegisterMap
import kotlin.math.sqrt
import kotlinx.serialization.json.*

private fun <T> template(value: T) =
    SourcedLimit(value, LimitOrigin.UNVERIFIED_TEMPLATE, "User-added template after TEST EQ")

/** Translate a saved 1.9.9 choice. The saved design rate and today's right to write are independent. */
fun AddedDac.runtimeRecord(features: Set<String>, nameDigest: String): DeviceRecord? {
    if (vid !in 0..65535 || pid !in 0..65535 || name.isBlank()) return null
    if (kind == CAYIN_RU3) return ru3Record(features, nameDigest)
    val kt = kind == KT_MICRO
    val tiny = kind == FIIO_TINY
    val echo = kind == WALKPLAY_ECHO
    val walk = !kt && !tiny
    if (walk && vid != 0x3302) return null
    if (bands != when (kind) {
            KT_MICRO -> 5
            WALKPLAY_ECHO, WALKPLAY_SCHEME15 -> 8
            else -> 10
        }) return null
    val sLink = kt && vid == 0x31B2 && pid == 0x3016 && "kt3016" in features
    val readOnly = if (kt) {
        if (vid == 0x2B89 || designRateHz !in setOf(24000, 48000) ||
            UnknownTest.ktOtherLayout(pid) && !sLink) return null
        val rate = KtDesignRates.rateFor(vid, pid, name, emptyList(),
            "kt-rate" in features, "u3" in features, "kt3016" in features)
        if (vid == 0x0BDA && rate?.hz != designRateHz) return null
        rate == null
    } else false
    val scheme = when {
        echo -> 11
        kind == WALKPLAY_SCHEME15 -> 15
        pid in AddableDacs.SCHEME_18 || pid in InferredAddableDacs.SCHEME_18 -> 18
        else -> 16
    }
    val octave = kind == WALKPLAY_MAX && pid == AddedDacs.OCTAVE_PID && "octave-shelf" in features
    val rate = when {
        kt -> designRateHz
        tiny -> null
        echo -> 93750
        else -> 96000
    }
    val usb = UsbIdSpec(vid, pid, name, matchByName = true, readOnly = readOnly)
    val pre = when {
        kt -> null
        tiny -> RangeBounds(-12.0, 12.0, 1.0)
        else -> RangeBounds(-30.0, 0.0, 1.0)
    }
    val stored = PeqBounds(template(bands),
        template(RangeBounds(if (kt && rate == 24000) 40.0 else 20.0, 20000.0)),
        template(if (walk) RangeBounds(-10.0, 10.0) else RangeBounds(-12.0, 12.0)),
        template(when {
            kt -> RangeBounds(0.2, 10.0)
            tiny -> RangeBounds(0.25, 8.0)
            else -> RangeBounds(0.1, 10.0)
        }), template(offeredTypes(octave)),
        shelfGainDb = if (kt) template(RangeBounds(-6.0, 6.0)) else null,
        shelfQ = if (kt) template(RangeBounds(0.7, 1.0)) else null,
        preamp = pre?.let(::template), preampWholeDb = pre?.let { template(true) })
    val acoustic = AcousticModel(template(DspExecution.UNKNOWN), template(1.0),
        template(if (echo) ShelfForm.SLOPE else ShelfForm.Q), rate?.let { template(it.toDouble()) })
    val wire = WireEncodingSpec(when { kt -> "kt-registers"; tiny -> "fiio"; else -> "walkplay" },
        wrapQ30 = if (walk) template(false) else null,
        shelfQScale = template(if (echo || kt) 1.0 else sqrt(2.0)),
        shelfGainScale = template(if (octave) 0.5 else 1.0))
    val users = if (tiny) (160..162).toSet() else setOf(0)
    return DeviceRecord(
        id = "user-added:${kind.name}:${vid.toString(16)}:${pid.toString(16)}:${rate ?: 0}:$nameDigest",
        name = name, vendor = "User added", stage = Stage.REPORT,
        // Template revision date. The legacy file has no per-user timestamp.
        addedAt = "2026-12-15", tested = TestedEvidence(),
        family = when { kt -> FamilyId.KTMICRO; tiny -> FamilyId.FIIO; else -> FamilyId.WALKPLAY },
        variant = "kt3016".takeIf { sLink },
        transports = listOf(TransportSpec(TransportKind.USB_HID, Stage.REPORT, readOnly, usb)),
        peq = PeqModel(null, stored, acoustic, wire, emptyList(), emptySet()),
        slots = SlotSpec(users, emptySet(), if (tiny) setOf(240) else emptySet(),
            if (tiny) users.associateWith { "USER${it - 159}" } else emptyMap(), NamesMode.NONE),
        settings = emptyList(), ab = AbSpec(RamWriteStatus.UNKNOWN, AbMode.NONE),
        persistence = PersistenceSpec(if (kt) WriteMode.SAVE_DISCONNECTS else WriteMode.EXPLICIT_SAVE),
        timing = when { kt -> TimingSpec(0, 1000, 45000); tiny -> TimingSpec(0, 800, 0); else -> TimingSpec(20, 200, 0) },
        driver = buildJsonObject {
            put("userAdded", true)
            put("reportId", if (tiny) 7 else 0x4B)
            when {
                kt -> ktDriver(if (sLink) KtRegisterMap.kt3016 else KtRegisterMap.standard)
                tiny -> {
                    put("snowskyExchange", true)
                    put("saveCommand", 0x19)
                }
                else -> {
                    put("schemeNo", scheme)
                    put("designRateHz", requireNotNull(rate))
                    put("ab", false)
                    put("importMode", if (echo) "micro" else "strict")
                    put("strictParse", !echo)
                    put("bandLen", 24)
                    put("writeSequence", "devicepeq-v022")
                }
            }
        })
}

private fun JsonObjectBuilder.ktDriver(map: KtRegisterMap) {
    put("payloadBytes", 10)
    put("readOp", 0x52)
    put("writeOp", 0x57)
    put("writeAck", map.writeAck)
    put("saveCommand", 0x53)
    put("reconnectAfterSave", true)
    put("eqEnableRegister", map.enableRegister)
    put("eqEnableOn", 3)
    put("eqEnableOff", 2)
    put("eqSwitchBit", true)
    put("eqEnableStatusBytes", true)
    put("sendTurnsEqOn", true)
    put("digitalGainRegister", map.digitalGainRegister)
    if (map == KtRegisterMap.standard) put("globalGainRegister", 0x3B)
    putJsonObject("bandRegisters") {
        put("base", map.bands.first().gainFrequency)
        put("perBand", 2)
        putJsonArray("layout") { add("gainFrequency"); add("qType") }
    }
}
