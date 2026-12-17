package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.core.native.NativeHidReports.Kind
import io.github.chronosauros.contour.core.native.NativeHidReports.Shape

// Transitional descriptor assertions for the v1 fixtures.
internal fun Shape.qualify(target: TestDac, id: Int) {
    for (kind in listOf(Kind.OUTPUT, Kind.INPUT)) {
        val have = rawSize(id, kind)
        val need = NativeHidReports.minimumRawBytes(target, kind)
        require(have >= need) { "${target.caps.name} ${kind.name.lowercase()} report 0x%02x is $have bytes with the ID; its protocol needs at least $need".format(id) }
    }
    requireSameOwner(id, Kind.INPUT, Kind.OUTPUT)
}

internal fun Shape.collectionInputs(target: TestDac, id: Int) =
    collectionInputs(id, NativeHidReports.minimumRawBytes(target, Kind.INPUT))

internal fun Shape.qualifyCollectionReplies(target: TestDac, id: Int) =
    qualifyCollectionReplies(id, NativeHidReports.minimumRawBytes(target, Kind.INPUT), target.caps.name)

internal fun NativeHidReports.minimumRawBytes(target: TestDac, kind: Kind): Int = when (target.family) {
    TestDac.Family.FIIO -> FIIO_MINIMUM_RAW_BYTES
    TestDac.Family.KT_MICRO -> 1 + KtMicroCodec.PAYLOAD_BYTES
    // the FreeDSP Mini: Input up to the slot byte of a band reply, Output the band write (37 payload bytes, as the Dawn Pro 2's)
    TestDac.Family.MOONDROP -> if (target.moondrop?.freedspMini == true) 1 + if (kind == Kind.INPUT) FreeDspMiniCodec.MINIMUM_BAND_PAYLOAD_BYTES else MoondropCodec.BAND_PAYLOAD_BYTES
        else 1 + if (kind == Kind.INPUT) MoondropCodec.MINIMUM_INPUT_PAYLOAD_BYTES else MoondropCodec.BAND_PAYLOAD_BYTES
    TestDac.Family.WALKPLAY_READ_ONLY -> WalkPlay.REPORT_SIZE
    TestDac.Family.MOONDROP_GEN1 -> Gen1Fixtures.REPORT_BYTES
    TestDac.Family.FOSI -> FosiFixtures.REPORT_BYTES
    TestDac.Family.WALKPLAY -> error("${target.caps.name} is not opened through its HID report descriptor")
}
