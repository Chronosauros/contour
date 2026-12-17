package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.fiio.FiioCaptureIdentity
import io.github.chronosauros.contour.core.*
import java.io.File
import kotlinx.serialization.json.*
import io.github.chronosauros.contour.family.ktmicro.KtModelSpec
import io.github.chronosauros.contour.family.fiio.addedTiny

typealias FiioConfig = io.github.chronosauros.contour.family.fiio.FiioConfig

fun AddedDacs.tinyConfig(a: AddedDac) = FiioFixtures.TINY_A.addedTiny(a.vid, a.pid, a.name, a.bands)

object FiioFixtures {
    const val PINNED_COMMIT = "0617f382e76629792a5933e6933e4b396a756a93"
    // Upstream capture constraints predate the app's measured extensions. Exercise both codecs.
    private fun upstream(id: String): FiioConfig {
        val raw = Json.parseToJsonElement(File(System.getProperty("contour.repoRoot"), "devices/$id.json").readText()).jsonObject
        val source = raw.getValue("upstream").jsonObject
        val usb = Discovery.usb(id)
        val capture = raw.getValue("driver").jsonObject["capture"] as? JsonObject
        val config = Discovery.fiio(id)
        return config.copy(
            vendorIds = source.getValue("vendorIds").jsonArray.map { it.jsonPrimitive.int }.toSet(),
            status = source.getValue("status").jsonPrimitive.content,
            sourceUrl = source.getValue("sourceUrl").jsonPrimitive.content,
            bestGuessProductName = source.getValue("bestGuessProductName").jsonPrimitive.boolean,
            capture = capture?.let { FiioCaptureIdentity(usb.vid, usb.pid, config.productName, it.getValue("fixturePath").jsonPrimitive.content) },
            typeCodes = if (capture == null) config.typeCodes else config.typeCodes.filterKeys { it.isShelf || it == FilterType.PEAK },
        )
    }
    val KA15 by lazy { upstream("fiio-ka15") }
    val K13 by lazy { upstream("fiio-k13-r2r") }
    val MELODY get() = TestDac.MELODY.fiio!!
    val TINY_A get() = TestDac.TINY_A.fiio!!
    val JA11 get() = TestDac.FIIO_JA11.fiio!!
    val RETRO_NANO get() = TestDac.RETRO_NANO.fiio!!
    val JIEZI get() = TestDac.FIIO_JIEZI.fiio!!
    val KA15_UAC1_PRODUCT_ID get() = usbCases.last { it.recordId == "fiio-ka15" }.productId
    val K13_R2R_PRODUCT_ID get() = Discovery.usb("fiio-k13-r2r").pid
    val MELODY_PRODUCT_ID get() = Discovery.usb("snowsky-melody").pid
    val TINY_A_PRODUCT_ID get() = Discovery.usb("snowsky-tiny-a").pid
    val rules get() = listOf(KA15, K13, MELODY, TINY_A, JA11, RETRO_NANO, JIEZI, FiioAirLink.CONFIG)
    fun capturedRoute(vendorId: Int, productId: Int, productName: String) =
        rules.singleOrNull {
            it.capture?.vendorId == vendorId && it.capture?.productName == productName && it.capture?.productId == productId && it.codecBlockers.isEmpty()
        }
}

object FiioAirLink {
    val CONFIG get() = requireNotNull(TestDac.FIIO_AIR_LINK).fiio!!
    val enabled get() = editorsFor().find("fiio-air-link") != null
    fun isAirLink(t: TestDac) = t.case.id == "fiio-air-link" && !t.isTest
    fun fallsBackToReport(t: TestDac, firstRead: Boolean) = firstRead && isAirLink(t)
    fun testerWrite(c: FiioConfig) = c == CONFIG && TestDac.FIIO_AIR_LINK?.underTest == true
}

object KtFixtures {
    val models get() = listOf(TestDac.ALLEGRO_MINI.ktMicro!!)
    val jm12Models get() = listOf(TestDac.JCALLY_JM12.ktMicro!!)
    val ad1Models get() = listOf(TestDac.KIWI_EARS_AD1.ktMicro!!)
    val ad1ProEnabled get() = editorsFor().find("kiwi-ears-ad1-pro") != null
    val ad1ProModels get() = listOfNotNull(TestDac.ofRecord("kiwi-ears-ad1-pro")?.ktMicro)
    val chu2Models get() = listOf(TestDac.MOONDROP_CHU_II_DSP.ktMicro!!)
    val allModels get() = models + jm12Models + ad1Models + ad1ProModels + chu2Models
    fun find(vid: Int, pid: Int, name: String?): KtModelSpec? = TestDac.findRecordUnfiltered(vid, pid, name)?.ktMicro
    fun isAdded(m: KtModelSpec) = m.added
}

object FosiFixtures {
    const val REPORT_BYTES = 64
    val ds3 get() = TestDac.FOSI_DS3.fosi!!
    val ds3Uac1 get() = TestDac.FOSI_DS3_UAC1.fosi!!
    fun find(vid: Int, pid: Int, name: String?) = CatalogCase.resolve(vid, pid, name)?.fosi
}

object Gen1Fixtures {
    const val REPORT_BYTES = 62
    val duskSp get() = TestDac.MOONDROP_DUSK.gen1!!
    val may get() = TestDac.MOONDROP_MAY.gen1!!
    val mayEnabled get() = editorsFor().find("moondrop-may") != null
    fun find(vid: Int, pid: Int, name: String?, mayOn: Boolean = mayEnabled) =
        CatalogCase.resolve(vid, pid, name)?.gen1?.takeUnless { !mayOn && it.record.id == "moondrop-may" }
}

object MoonFixtures {
    val dawnPro2 get() = TestDac.DAWN_PRO_2.moondrop!!
    val freedspMini get() = TestDac.FREEDSP_MINI.moondrop!!
    val miniWriteEnabled get() = !TestDac.FREEDSP_MINI.readOnly
    const val FREEDSP_MINI_READ_ONLY_TEXT = FreeDspMiniCodec.READ_ONLY_TEXT
    val FREEDSP_MINI_NOTICE get() = if (miniWriteEnabled) "Contour writes to Custom EQ (slot 7) only" else FREEDSP_MINI_READ_ONLY_TEXT
    val FREEDSP_MINI_OFFERED_TYPES get() = TestDac.FREEDSP_MINI.caps.types
    val FREEDSP_MINI_SHELVES get() = FilterType.HIGH_SHELF in FREEDSP_MINI_OFFERED_TYPES
    val SHELVES_VERIFIED get() = FilterType.HIGH_SHELF in TestDac.DAWN_PRO_2.caps.types
    val shelvesOn get() = SHELVES_VERIFIED
    val passFiltersStored get() = FilterType.LOW_PASS in TestDac.DAWN_PRO_2.caps.types
    val passFiltersOn get() = passFiltersStored
    fun find(vid: Int, pid: Int, name: String?) = CatalogCase.resolve(vid, pid, name)?.moondrop
}
