package io.github.chronosauros.contour.session

data class EditorInfo(val id: String, val format: (Int) -> String)

enum class EditorKind { TOGGLE, CHOICE, LEVEL, BALANCE }

/** Presentation only. No command, decoder or mutable setting state escapes a family. */
data class EditorSetting(
    val id: String,
    val label: String,
    val kind: EditorKind,
    val options: List<String> = emptyList(),
    val shortOptions: List<String> = emptyList(),
    val min: Int = 0,
    val max: Int = 0,
    val step: Int = 1,
    val unit: String = "",
    val group: Int = 0,
    val section: String? = null,
    val scale: Int = 1,
    val valueText: ((Int) -> String)? = null,
    val maxRule: MaxRule? = null,
    val inlineChoice: Boolean = false,
    val quietWrite: Boolean = false,
    val reconnectsAfterWrite: Boolean = false,
    val confirmRestart: Boolean = false,
    val readable: Boolean = true,
    val readOnly: Boolean = false,
    val writeVerified: Boolean = false,
    val writeEnabled: Boolean = false,
    val key: String = id,
    /** A text-only reading goes in the value column, leaving the read-only well intact. */
    val noteAsValue: Boolean = false,
) {
    data class MaxRule(val settingId: String, val maxima: List<Int>)
    val longChoice get() = kind == EditorKind.CHOICE && options.size > 3
    fun shortOption(i: Int) = shortOptions.getOrNull(i) ?: options.getOrElse(i) { "--" }
    fun maxFor(valueOf: (String) -> Int?) = maxRule?.let { r -> valueOf(r.settingId)?.let { r.maxima.getOrNull(it) } } ?: max

    companion object {
        const val TRIM = "max-volume"
        const val SAMPLE_FORMAT = "sample-format"
        const val UPSAMPLING = "upsampling"
        const val LED_COLOUR = "led-colour"
        const val EQ_SWITCH = "eq-switch"
        const val USB_MODE = "usb-mode"
        const val GAME = "game"
    }
}

fun DeviceEditorSpec.volumeRow() = EditorSetting(EditorSetting.TRIM, "MAX VOLUME", EditorKind.LEVEL,
    min = preampMin.toInt(), step = trimStep, unit = "dB",
    writeEnabled = true, writeVerified = true)
