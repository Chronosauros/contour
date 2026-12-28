package io.github.chronosauros.contour.family.ktmicro

import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.core.isShelf
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.*

/** A v2 record describes intended Hz. Only the wire codec converts them to register Hz. */
class KtBoundDevice internal constructor(
    override val record: DeviceRecord,
    val unit: UnitIdentity = UnitIdentity(record.id, "usb-hid"),
    private val type8: Boolean = false,
) : BoundDevice, KtModelSpec {
    private val stored = record.peq.stored
    private val acoustic = record.peq.acoustic
    private val driver = record.driver
    private val route = requireNotNull(record.transports.singleOrNull())
    internal val usb = requireNotNull(route.usb)
    override val name = record.name
    override val productName = requireNotNull(usb.productName)
    override val nativeTypes = stored.types.value
    override val minFrequencyHz = stored.freqHz.value.min
    override val maxFrequencyHz = stored.freqHz.value.max
    override val minGainDb = stored.gainDb.value.min
    override val maxGainDb = stored.gainDb.value.max
    override val minQ = stored.q.value.min
    override val maxQ = stored.q.value.max
    override val designRateHz = requireNotNull(acoustic.designRateHz).value
    override val assumedStreamHz = 48000.0
    override val shelfForm = acoustic.shelfForm?.value ?: ShelfForm.SLOPE
    override val curveRateHz = acoustic.curveRateHz?.value ?: Dsp.FS
    override val shelfQScale = record.peq.wireEncoding.shelfQScale?.value ?: 1.0
    override val hasShelfLimits = stored.shelfGainDb != null || stored.shelfQ != null
    override val added = record.id.startsWith("user-added:")
    override val registers = when (record.variant) {
        null -> KtRegisterMap.standard
        "kt3016" -> KtRegisterMap.kt3016.also { require(added && usb.vid == 0x31B2 && usb.pid == 0x3016) }
        "kt0231h" -> KtRegisterMap.kt0231h
        else -> throw IllegalArgumentException("Unknown KT variant")
    }
    override val requiresTesterWatch = added || isKt0231h && record.stage != Stage.STABLE && record.tested.hardwareProofs.isEmpty()
    override val digitalGainAsFound get() = added || isKt0231h
    override val type8ReadEnabled get() = (added || isKt0231h) && type8
    override val reconnectAfterSave = record.persistence.writeMode == WriteMode.SAVE_DISCONNECTS
    override val eqSwitchBit = driver.flag("eqSwitchBit")
    override val eqSwitchLooseVerify = added || isKt0231h || record.id == "kiwi-ears-ad1-pro"
    override val eqEnableStatusBytes = driver.flag("eqEnableStatusBytes")
    override val sendTurnsEqOn = driver.flag("sendTurnsEqOn")
    override val resetOffered = driver.containsKey("clearCommand")
    override val qualified = !route.readOnly && !usb.readOnly
    override val globalGainUserSteps = if (writable("global-gain")) {
        KtCodec.GLOBAL_GAIN_STEP_MIN..KtCodec.GLOBAL_GAIN_STEP_MAX
    } else null

    internal fun writable(id: String) = record.settings.singleOrNull { it.id == id }?.storedWritable?.value == true

    private fun JsonObject.flag(key: String) = get(key)?.let {
        require(!it.jsonPrimitive.isString)
        it.jsonPrimitive.boolean
    } ?: false

    private fun JsonObject.checkByte(key: String, expected: Int) {
        val value = requireNotNull(get(key)) { "Missing KT $key" }.jsonPrimitive.content
        require((if (value.startsWith("0x")) value.drop(2).toInt(16) else value.toInt()) == expected) {
            "Unexpected KT $key"
        }
    }

    init {
        require(record.family == FamilyId.KTMICRO)
        require(unit.recordId == record.id && unit.routeId.isNotBlank())
        require(route.kind == TransportKind.USB_HID && route.altIds.isEmpty())
        require(usb.matchByName && productName.isNotBlank())
        require(stored.bands.value == bandCount && stored.preamp == null)
        require(FilterType.PEAK in nativeTypes && nativeTypes.all {
            it == FilterType.PEAK || it == FilterType.LOW_SHELF || it == FilterType.HIGH_SHELF
        })
        require(designRateHz == 24000.0 || designRateHz == 48000.0)
        require(shelfQScale.isFinite() && shelfQScale > 0 && eqSwitchBit)
        require(reconnectAfterSave || (isKt0231h && record.persistence.writeMode == WriteMode.RAM_ONLY))
        require(!sendTurnsEqOn || added || writable("eq-switch"))
        require(record.settings.all { !it.storedWritable.value || it.reconnectsAfterWrite == reconnectAfterSave })
        require(record.slots.user.isEmpty() || record.slots.user == setOf(0))
        driver.checkByte("reportId", KtCodec.REPORT_ID)
        driver.checkByte("payloadBytes", KtCodec.PAYLOAD_BYTES)
        driver.checkByte("readOp", KtCodec.READ)
        if (driver["writeOp"] == JsonPrimitive("unknown")) require(record.id == "kiwi-ears-allegro-mini")
        else driver.checkByte("writeOp", KtCodec.WRITE)
        driver.checkByte("writeAck", registers.writeAck)
        driver.checkByte("saveCommand", KtCodec.SAVE)
        if (resetOffered) {
            require(record.id == "kiwi-ears-allegro-mini")
            driver.checkByte("clearCommand", KtReset.COMMAND)
        }
        if (driver["reconnectAfterSave"] == JsonPrimitive("unknown")) require(record.id == "kiwi-ears-allegro-mini")
        else require(driver.flag("reconnectAfterSave") == reconnectAfterSave)
        driver.checkByte("eqEnableRegister", registers.enableRegister)
        driver.checkByte("eqEnableOn", KtCodec.EQ_ON)
        driver.checkByte("eqEnableOff", KtCodec.EQ_OFF)
        driver.checkByte("digitalGainRegister", registers.digitalGainRegister)
        if (isKt0231h || registers == KtRegisterMap.kt3016) {
            require(usb.nameAliases.isEmpty())
            require(!resetOffered && "globalGainRegister" !in driver && record.settings.all { it.id == "eq-switch" })
        } else driver.checkByte("globalGainRegister", KtCodec.GLOBAL_GAIN_REGISTER)
        val pairs = requireNotNull(driver["bandRegisters"]).jsonObject
        pairs.checkByte("base", registers.bands.first().gainFrequency)
        pairs.checkByte("perBand", 2)
        require(requireNotNull(pairs["layout"]).jsonArray.map { it.jsonPrimitive.content } == listOf("gainFrequency", "qType"))
    }

    fun forUnit(identity: UnitIdentity) = KtBoundDevice(record, identity, type8)

    override fun gainRange(type: FilterType) = narrow(minGainDb, maxGainDb, stored.shelfGainDb?.value.takeIf { type.isShelf })
    override fun qRange(type: FilterType): ClosedFloatingPointRange<Double> {
        val scale = if (type.isShelf) shelfQScale else 1.0
        return narrow(minQ / scale, maxQ / scale, stored.shelfQ?.value.takeIf { type.isShelf })
    }

    private fun narrow(min: Double, max: Double, limit: RangeBounds?) =
        if (limit == null) min..max else maxOf(min, limit.min)..minOf(max, limit.max)
}
