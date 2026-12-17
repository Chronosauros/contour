package io.github.chronosauros.contour.device

/** Local handle for one enumeration. Never include it in a report. */
data class PhysicalEndpointId(val raw: String)

data class UnitIdentity(val recordId: String, val routeId: String, val serial: String? = null) {
    fun sanitizedForReport(): UnitIdentity = copy(serial = null)
    override fun toString(): String = "UnitIdentity(recordId=$recordId, routeId=$routeId)"
}

/** The serialized session issues a fresh token only at the end of an explicit user gesture. */
data class ActionToken(val epoch: Long, val unit: UnitIdentity, val slot: Int?, val approvedFingerprint: String) {
    private var consumed = false

    internal fun consume() {
        if (consumed) throw WriteRefusedException(WriteRefusalCode.TOKEN_USED, "Action already attempted")
        consumed = true
    }
}

data class RouteMatcher(
    val recordId: String,
    val routeIds: Set<String>,
    val usbIds: Set<Pair<Int, Int>> = emptySet(),
)

data class ExpectedState(val slot: Int?, val fingerprint: String)

sealed interface Departure {
    data class Planned(val returnsAs: Set<RouteMatcher>, val withinMs: Int, val expected: ExpectedState) : Departure
    data object Unplanned : Departure
}
