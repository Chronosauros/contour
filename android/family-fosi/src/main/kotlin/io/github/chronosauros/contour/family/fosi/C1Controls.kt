package io.github.chronosauros.contour.family.fosi

/** The DAC page rows of the C1, in page order, and the effects its graph has to show. */
object C1Controls {
    const val EQ_SWITCH = "eq-switch"
    const val GAIN = "gain"
    const val VOLUME = "volume"
    const val MIC = "mic"
    const val STEPSENSE = "stepsense"
    const val GAME = "stepsense-game"
    const val STEP_LEVEL = "stepsense-level"
    const val LIMITER = "blast-limiter"
    const val LIMITER_LEVEL = "limiter-level"

    private val toggle = listOf("OFF", "ON")
    private val levels = listOf("20%", "40%", "60%", "80%", "100%")

    /** A row with options is a toggle or a choice (its value the option's index); a level runs from 0 to [max]. */
    data class Row(val id: String, val label: String, val group: Int, val options: List<String> = emptyList(),
                   val shortOptions: List<String> = emptyList(), val max: ((C1BoundDevice) -> Int)? = null) {
        val isToggle get() = options == toggle
        val isLevel get() = options.isEmpty()
    }

    val rows = listOf(
        Row(EQ_SWITCH, "EQ", 0, toggle),
        Row(GAIN, "GAIN", 1, listOf("LOW", "HIGH")),
        Row(VOLUME, "VOLUME", 1, max = { it.volumeMax }),
        Row(MIC, "MIC GAIN", 1, max = { it.micMax }),
        Row(STEPSENSE, "STEPSENSE", 2, toggle),
        Row(GAME, "GAME", 2, listOf("CS2", "PUBG", "DELTA FORCE", "VALORANT", "APEX"), listOf("CS2", "PUBG", "DELTA", "VAL", "APEX")),
        Row(STEP_LEVEL, "STEPSENSE LEVEL", 2, levels),
        Row(LIMITER, "BLAST LIMITER", 3, toggle),
        Row(LIMITER_LEVEL, "LIMITER LEVEL", 3, levels),
    )

    /** The two things besides the EQ that change the sound, by their toggle row. [steps]: StepSense, else the limiter. [details]: the rows that say how it is set. */
    data class Effect(val id: String, val label: String, val name: String, val steps: Boolean, val details: List<String>)

    val effects = listOf(
        Effect(STEPSENSE, "STEPSENSE", "StepSense", true, listOf(GAME, STEP_LEVEL)),
        Effect(LIMITER, "LIMITER", "Blast limiter", false, listOf(LIMITER_LEVEL)),
    )
}
