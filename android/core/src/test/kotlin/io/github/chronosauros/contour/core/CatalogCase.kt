package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.family.fiio.forBluetooth
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import io.github.chronosauros.contour.family.fosi.C1BoundDevice
import io.github.chronosauros.contour.family.fosi.FosiBoundDevice
import io.github.chronosauros.contour.family.ktmicro.KtBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondropgen1.Gen1BoundDevice
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice

val catalog get() = testCatalog()
private val editors = ReleaseChannel.entries.associateWith { DeviceEditors(catalog, it) }
fun editorsFor(channel: ReleaseChannel = Proven.releaseChannel) = editors.getValue(channel)

data class UsbCase(val recordId: String, val route: TransportSpec, val usb: UsbIdSpec) {
    val vendorId get() = usb.vid
    val productId get() = usb.pid
    val productName get() = usb.productName
    val nameAliases get() = usb.nameAliases
    val matchByName get() = usb.matchByName
    fun visible(channel: ReleaseChannel) = ChannelPolicy.allows(catalog.record(recordId).stage, channel) &&
        ChannelPolicy.allows(route.stage, channel)
}

val usbCases = catalog.entries.flatMap { entry ->
    entry.transports.filter { it.kind == TransportKind.USB_HID }.flatMap { route ->
        (listOfNotNull(route.usb) + route.altIds).map { UsbCase(entry.id, route, it) }
    }
}

class CatalogCase private constructor(val id: String, channel: ReleaseChannel, val routeId: String, val readOnly: Boolean, record: DeviceRecord? = null) {
    private val overlay = record?.let { RuntimeDeviceOverlay(catalog, channel, listOf(it)) }
    val bound = overlay?.bind(id, readOnly) ?: catalog.bind(id, channel)
    val editor = overlay?.let { added -> requireNotNull(DeviceEditors(catalog, channel) { added }.find(id, routeId)) } ?: editorsFor(channel)[id, routeId]
    val caps get() = editor.caps
    val fiio = (bound as? FiioBoundDevice)?.config?.let { if (routeId == "bt-rfcomm") it.forBluetooth() else it }
    val ktMicro = bound as? KtBoundDevice
    val gen1 = bound as? Gen1BoundDevice
    val fosi = (bound as? FosiBoundDevice)?.let { base ->
        if (routeId != "usb-hid-uac1") base else base.record.transports.single().altIds.single().let {
            base.forUsb(it.vid, it.pid, it.productName)
        }
    }
    val c1 = bound as? C1BoundDevice
    val moondrop = bound as? MoondropBoundDevice
    val model = (bound as? WalkPlayBoundDevice)?.model
    val eqReadOnly = readOnly || fosi?.eqWrites == false
    val underTest get() = bound.requiresTesterWatch

    companion object {
        private val cases = mutableMapOf<List<Any>, CatalogCase>()
        private val templates = mutableMapOf<String, CatalogCase>()
        /** A case on a user-added [record], what ADD TO CONTOUR binds: for the fixtures of a template no record is left on. */
        fun added(record: DeviceRecord) = templates.getOrPut(record.id) {
            CatalogCase(record.id, Proven.releaseChannel, "usb-hid", false, record)
        }
        fun get(id: String, channel: ReleaseChannel = Proven.releaseChannel, routeId: String = "usb-hid",
                readOnly: Boolean = false) = cases.getOrPut(listOf(id, channel, routeId, readOnly)) {
            val kind = if (routeId == "bt-rfcomm") TransportKind.BT_RFCOMM else TransportKind.USB_HID
            val route = catalog.record(id).transports.single { it.kind == kind }
            CatalogCase(id, channel, routeId, readOnly || route.readOnly || route.usb?.readOnly == true)
        }

        fun resolve(vid: Int, pid: Int, name: String?): CatalogCase? {
            val match = DeviceResolver(catalog).resolveUsb(vid, pid, name, Proven.releaseChannel) as? UsbResolution.Matched ?: return null
            val uac1 = match.entry.family == FamilyId.FOSI && match.usbId in match.route.altIds
            return get(match.entry.id, routeId = if (uac1) "usb-hid-uac1" else "usb-hid", readOnly = match.readOnly)
        }
    }
}

val io.github.chronosauros.contour.family.ktmicro.KtModelSpec.sendEqEnabled get() = true.takeIf { sendTurnsEqOn }
