package io.github.chronosauros.contour.family.fosi

/** DS3 page order and register metadata. The bound route decides which controls can be written. */
object FosiControls {
    enum class Kind { TOGGLE, CHOICE, LEVEL }

    data class Row(
        val id: String,
        val label: String,
        val group: Int,
        val read: Int,
        val write: Int? = null,
        val options: List<String> = emptyList(),
        val shortOptions: List<String> = emptyList(),
        val max: Int = 0,
        val unit: String = "",
        val reconnects: Boolean = false,
        val valueText: ((Int) -> String)? = null,
    ) {
        val kind get() = when (options) {
            toggle -> Kind.TOGGLE
            emptyList<String>() -> Kind.LEVEL
            else -> Kind.CHOICE
        }
    }

    private val toggle = listOf("OFF", "ON")
    private val fosiFilterNames = listOf("MINIMUM PHASE", "LINEAR PHASE APODIZING FAST ROLL-OFF", "LINEAR PHASE FAST ROLL-OFF", "LINEAR PHASE FAST ROLL-OFF LOW RIPPLE", "LINEAR PHASE SLOW ROLL-OFF",
        "MINIMUM PHASE FAST ROLL-OFF", "MINIMUM PHASE SLOW ROLL-OFF", "MINIMUM PHASE FAST ROLL-OFF LOW DISPERSION")
    private val fosiFilterShort = listOf("MIN", "LIN APOD", "LIN FAST", "LIN FAST LR", "LIN SLOW", "MIN FAST", "MIN SLOW", "MIN FAST LD")

    val rows = with(FosiCodec) {
        listOf(
            Row("eq-switch", "EQ", 0, CMD_SWITCH_READ, CMD_SWITCH_WRITE, toggle),
            Row("filter", "FILTER", 1, CMD_FILTER_READ, CMD_FILTER_WRITE, fosiFilterNames, fosiFilterShort),
            Row("light", "LIGHT", 1, CMD_LED_READ, CMD_LED_WRITE, toggle),
            Row("gain", "GAIN", 2, CMD_GAIN, CMD_GAIN_WRITE, listOf("LOW", "HIGH")),
            Row("volume", "VOLUME", 2, CMD_VOLUME, CMD_VOLUME_WRITE, max = VOLUME_MAX),
            Row("upsampling", "UPSAMPLING", 2, CMD_UPSAMPLING, CMD_UPSAMPLING_WRITE, toggle),
            Row("usb-mode", "USB MODE", 2, CMD_USB_MODE, CMD_USB_MODE_WRITE,
                listOf("UAC 2.0", "UAC 1.0"), reconnects = true),
            Row("game", "GAME EFFECT", 2, CMD_GAME, CMD_GAME_WRITE,
                listOf("NONE", "FPS", "VIRTUAL 7.1"), reconnects = true),
            Row(FosiSettings.LED_COLOUR, "LED COLOUR", 3, CMD_LED_COLOUR, max = 0xffffff,
                valueText = { "#" + it.toString(16).uppercase().padStart(6, '0') }),
            Row(FosiSettings.SAMPLE_FORMAT, "SAMPLE FORMAT", 3, CMD_FORMAT, max = 768000, unit = "Hz"),
        )
    }
}
