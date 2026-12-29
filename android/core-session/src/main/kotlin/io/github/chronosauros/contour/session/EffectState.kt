package io.github.chronosauros.contour.session

enum class EffectIcon { STEPS, LIMITER }

/**
 * Something besides the EQ that changes what the DAC plays, for the graph to show. [id] is its toggle row on the DAC page, so
 * `writeSetting(id, 0 or 1)` turns it off or on. [label] is its short name on screen, [name] the one read aloud; neither is
 * translated. [on] is null where the DAC has not said. [detail] is its setting in a few characters, null where unknown.
 */
data class EffectState(val id: String, val label: String, val name: String, val icon: EffectIcon, val on: Boolean?, val detail: String? = null)
