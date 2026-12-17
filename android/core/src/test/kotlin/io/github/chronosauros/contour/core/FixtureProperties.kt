package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fosi.*
import io.github.chronosauros.contour.family.ktmicro.*
import io.github.chronosauros.contour.family.moondropgen1.*
import java.io.File
import kotlinx.serialization.json.*

val UsbCase.writes get() = !route.readOnly && !usb.readOnly
fun UsbCase.matches(vid: Int, pid: Int, name: String) = Discovery.resolve(vid, pid, name, ReleaseChannel.BETA)?.usbId == usb

val KtModelSpec.hardwareVerified get() = added || (this as? KtBoundDevice)?.record?.tested?.hardwareProofs?.isNotEmpty() == true
val KtModelSpec.testerWrite get() = isKt0231h && !added && editorsFor().find("jcally-pj3") != null
val KtModelSpec.writesInRelease get() = hardwareVerified || testerWrite
val KtModelSpec.readTypes get() = nativeTypes
val KtModelSpec.shelfLimits get() = if (hasShelfLimits) {
    val gain = gainRange(FilterType.LOW_SHELF)
    val q = qRange(FilterType.LOW_SHELF)
    ShelfLimits(gain.start, gain.endInclusive, q.start, q.endInclusive)
} else null

val FosiBoundDevice.hardwareVerified get() = record.driver.getValue("hardwareVerified").jsonPrimitive.boolean
val FosiBoundDevice.writesInRelease get() = !writesBlocked && hardwareVerified
val FosiBoundDevice.productIds get() = usbCases.filter { it.recordId == record.id }.map { it.productId }.toSet()
val FosiBoundDevice.heldProductIds get() = record.driver["heldAltIds"]?.jsonArray.orEmpty()
val FosiBoundDevice.heldTypeCodes get() = record.driver["heldTypes"]?.jsonObject.orEmpty()
val FosiBoundDevice.productName get() = requireNotNull(usb.productName)
val FosiBoundDevice.reportBytes get() = record.driver.getValue("reportBytes").jsonPrimitive.int
fun FosiBoundDevice.caps() = editorsFor()[record.id, if (uac1) "usb-hid-uac1" else "usb-hid"].caps
val FosiBoundDevice.shelfForm get() = caps().shelfForm
fun FosiBoundDevice.forBench(heldTypes: Boolean = true): FosiModelSpec = object : FosiModelSpec by this {
    init { if (heldTypes) require(heldTypeCodes.isEmpty()) }
    override val bench = true
    override fun canRename(slot: Int, simulated: Boolean) = super<FosiModelSpec>.canRename(slot, simulated)
    override fun allowsSetting(id: String) = super<FosiModelSpec>.allowsSetting(id)
}
fun FosiBoundDevice.withPeakAs(code: Int): FosiModelSpec {
    require(code in FosiModelSpec.PEAK_CODES)
    return object : FosiModelSpec by this {
        override val typeCodes = this@withPeakAs.typeCodes + (FilterType.PEAK to code)
    }
}

val Gen1BoundDevice.productName get() = requireNotNull(usb.productName)
val Gen1BoundDevice.hardwareVerified get() = record.driver.getValue("hardwareVerified").jsonPrimitive.boolean
val Gen1BoundDevice.testerWrite get() = requiresTesterWatch
val Gen1BoundDevice.writesInRelease get() = writeOn && hardwareVerified
val Gen1BoundDevice.reportBytes get() = record.driver.getValue("reportBytes").jsonPrimitive.int
val Gen1BoundDevice.stockPicker get() = record.slots.stock.isNotEmpty()
val Gen1BoundDevice.stockPickerInline get() = editorsFor()[record.id].settings.single { it.id == "preset" }.inlineChoice

// Playback tables and boot state from the two individual reads are outside the compiled session projection.
private val Gen1BoundDevice.slots get() = Json.parseToJsonElement(
    File(System.getProperty("contour.repoRoot"), "devices/" + record.id + ".json").readText()
).jsonObject.getValue("slots").jsonObject
val Gen1BoundDevice.powerUpPreset get() = slots["powerUpPreset"]?.jsonPrimitive?.intOrNull
fun Gen1BoundDevice.presetBands(index: Int) = (slots["presetBands"] as? JsonObject)?.get("bands")?.jsonObject
    ?.get(index.toString())?.jsonArray?.mapIndexed { i, b ->
        val (hz, gain, q) = b.jsonArray.map { it.jsonPrimitive.double }
        Band("preset-$i", FilterType.PEAK, hz, gain, q)
    }
