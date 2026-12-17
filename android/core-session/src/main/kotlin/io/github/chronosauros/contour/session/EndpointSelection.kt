package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*

internal data class Candidate(
    val endpoint: AttachedEndpoint,
    val entry: CatalogEntry,
    val route: TransportSpec,
    val usb: UsbIdSpec?,
) : Selection {
    fun bind(overlay: RuntimeDeviceOverlay) = Families.bindEndpoint(
        overlay.bind(entry.id, route.readOnly), this, endpoint.serial?.takeUnless { it.isBlank() })
}

internal sealed interface Selection {
    data object None : Selection
    data class Permission(val endpoint: AttachedEndpoint) : Selection
    data class Ambiguous(val endpoints: List<AttachedEndpoint>) : Selection
}

/** Resolve every eligible enumeration before choosing. Equal catalogue IDs do not merge units. */
internal class EndpointSelection(private val catalog: DeviceCatalog, private val channel: ReleaseChannel) {
    val overlay = kotlinx.coroutines.flow.MutableStateFlow(RuntimeDeviceOverlay(catalog, channel))
    private val resolver = DeviceResolver(catalog)

    fun choose(endpoints: List<AttachedEndpoint>): Selection {
        fun candidates(kind: TransportKind) = endpoints.filter { it.transport == kind }.mapNotNull { e ->
            val resolution = if (kind == TransportKind.USB_HID) resolveUsb(e) else resolveBt(e)
            resolution?.let { e to it }
        }
        val matches = candidates(TransportKind.USB_HID).ifEmpty { candidates(TransportKind.BT_RFCOMM) }
        return when (matches.size) {
            0 -> Selection.None
            1 -> matches.single().second
            else -> Selection.Ambiguous(matches.map { it.first })
        }
    }

    private fun resolveUsb(e: AttachedEndpoint): Selection? {
        val vid = requireNotNull(e.vid)
        val pid = requireNotNull(e.pid)
        // The system can withhold the descriptor until permission. Never open a generic
        // match while a more specific name on this VID:PID could still win.
        if (!e.permitted && e.productName.isNullOrBlank() && (overlay.value.hasUsb(vid, pid) || catalog.entries.any { entry ->
                ChannelPolicy.allows(entry.stage, channel) && entry.transports.any { route ->
                    ChannelPolicy.allows(route.stage, channel) && (listOfNotNull(route.usb) + route.altIds)
                        .any { it.vid == vid && it.pid == pid }
                }
            })) return Selection.Permission(e)
        return when (val found = overlay.value.resolveUsb(e)) {
            UsbResolution.NotFound -> null
            is UsbResolution.Ambiguous -> Selection.Ambiguous(listOf(e))
            is UsbResolution.Matched -> Candidate(e, found.entry, found.route, found.usbId)
        }
    }

    private fun resolveBt(e: AttachedEndpoint): Selection? =
        when (val found = resolver.resolveBluetooth(e.name, e.sdpUuid, channel)) {
            BtResolution.NotFound -> null
            is BtResolution.Ambiguous -> Selection.Ambiguous(listOf(e))
            is BtResolution.Matched -> Candidate(e, found.entry, found.route, null)
        }
}
