package io.github.chronosauros.contour.core

/**
 * [bands] as they go out when some of their shelves are sent as the opposite ones, and the preamp that has to come back for it: [levelDb] above the profile's.
 * RBJ, in the slope and the Q form alike: a high shelf of +G is exactly the low shelf of -G at the same frequency and Q, G louder at every frequency, and the other way round. A shelf that only cuts
 * always fits signed Q30, where a boosted high shelf below about 7 kHz does not.
 */
class TurnedShelves(val bands: List<Band>, val levelDb: Double) {
    companion object {
        fun of(bands: List<Band>, turns: (Band) -> Boolean): TurnedShelves {
            val turned = bands.map { it.type.isShelf && turns(it) }
            if (true !in turned) return TurnedShelves(bands, 0.0)
            return TurnedShelves(
                bands.mapIndexed { i, b -> if (!turned[i]) b
                    else b.copy(type = if (b.type == FilterType.HIGH_SHELF) FilterType.LOW_SHELF else FilterType.HIGH_SHELF, gainDb = -b.gainDb) },
                bands.filterIndexed { i, b -> turned[i] && b.enabled }.sumOf { it.gainDb })
        }
    }
}
