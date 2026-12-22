package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.FilterType

internal object FosiSettings {
    const val EQ_SWITCH = "eq-switch"
    const val FILTER = "filter"
    const val LIGHT = "light"
    const val GAIN = "gain"
    const val VOLUME = "volume"
    const val UPSAMPLING = "upsampling"
    const val USB_MODE = "usb-mode"
    const val GAME = "game"
    const val LED_COLOUR = "led-colour"
    const val SAMPLE_FORMAT = "sample-format"
}

/** One USB bank. Both the generated catalogue and a bound v2 record supply this view. */
interface FosiModelSpec {
    val name: String
    val uac1: Boolean
    val bench: Boolean get() = false
    val writesBlocked: Boolean
    val eqWrites: Boolean
    val verifiedSettings: Set<String>
    val bandCount: Int
    val minFrequencyHz: Double
    val maxFrequencyHz: Double
    val minGainDb: Double
    val maxGainDb: Double
    val minQ: Double
    val maxQ: Double
    val preampMinDb: Int
    val preampMaxDb: Int
    val slotsTotal: Int
    val slotsPredefined: Int
    val userSlots: List<Int>
    val defaultUserSlot: Int
    val slotLabels: Map<Int, String>
    val presetsVerified: Boolean
    val renameVerified: Boolean
    val minFirmware: List<Int>
    val bandwidth: Double
    val shelfNativeQ: Double
    val shelfWantedQ: Double
    val unusedQ: Double
    val flatFrequenciesHz: List<Double>
    val nameBytes: Int
    val replyAttempts: Int
    val writeGapMs: Long
    val afterSelectMs: Long
    val afterGainMs: Long
    val afterSwitchMs: Long
    val typeCodes: Map<FilterType, Int>
    val types get() = typeCodes.keys

    fun typeOf(code: Int): FilterType? = typeCodes.entries.firstOrNull { it.value == code }?.key
        ?: FilterType.PEAK.takeIf { code in PEAK_CODES }

    fun slotName(slot: Int): String = slotLabels[slot] ?: "slot $slot"
    fun pickerSlots(simulated: Boolean) = if (simulated || presetsVerified) (0 until slotsTotal).toList() else userSlots
    fun canRename(slot: Int, simulated: Boolean) =
        !uac1 && slot in userSlots && (bench || simulated || renameVerified)

    fun switchesOff(id: String, value: Int): String? = if (uac1 || value != 1) null else when (id) {
        FosiSettings.EQ_SWITCH -> FosiSettings.UPSAMPLING
        FosiSettings.UPSAMPLING -> FosiSettings.EQ_SWITCH
        else -> null
    }

    fun allowsSetting(id: String): Boolean = when {
        uac1 -> id in verifiedSettings && id in setOf(FosiSettings.USB_MODE, FosiSettings.GAME, FosiSettings.EQ_SWITCH)
        bench -> true // The rig checks 9C before a game write.
        else -> id in verifiedSettings && id != FosiSettings.GAME
    }

    companion object {
        val PEAK_CODES = setOf(2, 8)
        const val READ_ONLY_TEXT = "Fosi Audio DS3 is read only: Contour sends nothing to it in this build"
    }
}
