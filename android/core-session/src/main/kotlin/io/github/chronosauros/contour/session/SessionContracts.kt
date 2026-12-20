package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*

/** One sighting. The host gives each enumeration a fresh handle, including after a reboot.
 * localUnitKey, when supplied, is an opaque installation-local digest, never the serial. */
data class AttachedEndpoint(
    val id: PhysicalEndpointId,
    val transport: TransportKind,
    val permitted: Boolean,
    val vid: Int? = null,
    val pid: Int? = null,
    val productName: String? = null,
    val serial: String? = null,
    val name: String? = null,
    val sdpUuid: String? = null,
    val localUnitKey: String? = null,
    val uac2Audio: Boolean? = null,
) {
    init {
        require(transport == TransportKind.BT_RFCOMM ||
            transport == TransportKind.USB_HID && vid != null && pid != null)
        require(localUnitKey == null || localUnitKey.isNotBlank() && localUnitKey != serial)
    }

    override fun toString() = "AttachedEndpoint($transport, permitted=$permitted)"
}

/** Hosts check the handle on each transfer, suspend for blocking work and close promptly
 * on cancellation (including during open). close releases this enumeration only. */
interface OpenedLink {
    val link: DeviceLink
    /** End of a serialized operation, including its pauses and readback. Release auxiliary
     * resources or start an idle timer here. Must not block, throw or send frames. */
    fun onOperationFinished() {}
    fun close()
}

fun interface LinkOpener {
    suspend fun open(endpoint: AttachedEndpoint): OpenedLink
}

/** Monotonic milliseconds in the same time base across process restarts. */
fun interface Clock {
    fun nowMs(): Long
}

sealed interface HubState {
    data object Disconnected : HubState
    data class NeedsPermission(val endpoint: AttachedEndpoint) : HubState
    data class Connecting(val epoch: Long, val unit: UnitIdentity) : HubState
    data class Connected(
        val epoch: Long,
        val unit: UnitIdentity,
        val dacState: DacState?,
        val reconciled: VerificationResult? = null,
    ) : HubState
    data class AwaitingReturn(
        val epoch: Long,
        val unit: UnitIdentity,
        val departure: Departure.Planned,
        val needsPermission: AttachedEndpoint? = null,
        val replug: PhysicalEndpointId? = null,
    ) : HubState
    data class Ambiguous(
        val epoch: Long,
        val endpoints: List<AttachedEndpoint>,
        val reconciled: VerificationResult? = null,
    ) : HubState
    data class Error(val epoch: Long) : HubState
}
