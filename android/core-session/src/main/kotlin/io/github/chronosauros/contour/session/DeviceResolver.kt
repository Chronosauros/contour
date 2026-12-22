package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*

sealed interface UsbResolution {
    data class Matched(val entry: CatalogEntry, val route: TransportSpec, val usbId: UsbIdSpec) : UsbResolution {
        val readOnly: Boolean get() = route.readOnly || usbId.readOnly
    }
    data object NotFound : UsbResolution
    data class Ambiguous(val candidates: List<CatalogEntry>) : UsbResolution
}

sealed interface BtResolution {
    data class Matched(val entry: CatalogEntry, val route: TransportSpec) : BtResolution {
        val readOnly: Boolean get() = route.readOnly
    }
    data object NotFound : BtResolution
    data class Ambiguous(val candidates: List<CatalogEntry>) : BtResolution
}

class DeviceResolver(private val catalog: DeviceCatalog) {
    private inline fun routes(kind: TransportKind, channel: ReleaseChannel, visit: (CatalogEntry, TransportSpec) -> Unit) {
        for (entry in catalog.entries) {
            if (!ChannelPolicy.allows(entry.stage, channel)) continue
            for (route in entry.transports) {
                if (route.kind == kind && ChannelPolicy.allows(route.stage, channel)) visit(entry, route)
            }
        }
    }

    fun resolveUsb(vid: Int, pid: Int, productName: String?, channel: ReleaseChannel): UsbResolution {
        val matches = mutableListOf<UsbResolution.Matched>()
        routes(TransportKind.USB_HID, channel) { entry, route ->
            for (id in listOfNotNull(route.usb) + route.altIds) {
                if (vid != id.vid || pid != id.pid) continue
                if (id.matchByName && (productName == null ||
                        productName != id.productName && productName !in id.nameAliases)) continue
                matches += UsbResolution.Matched(entry, route, id)
            }
        }
        if (matches.isEmpty()) return UsbResolution.NotFound
        // A single exact name (including an alias) beats generic matches. Never break ties by list order.
        return matches.singleOrNull() ?: matches.singleOrNull { it.usbId.matchByName }
            ?: UsbResolution.Ambiguous(matches.map { it.entry })
    }

    fun resolveBluetooth(deviceName: String?, sdpUuid: String?, channel: ReleaseChannel): BtResolution {
        if (deviceName.isNullOrBlank()) return BtResolution.NotFound
        val matches = mutableListOf<BtResolution.Matched>()
        routes(TransportKind.BT_RFCOMM, channel) { entry, route ->
            if (entry.bluetoothName == deviceName && (sdpUuid == null || sdpUuid == entry.bluetoothSdpUuid)) {
                matches += BtResolution.Matched(entry, route)
            }
        }
        return when (matches.size) {
            0 -> BtResolution.NotFound
            1 -> matches.single()
            else -> BtResolution.Ambiguous(matches.map { it.entry })
        }
    }
}
