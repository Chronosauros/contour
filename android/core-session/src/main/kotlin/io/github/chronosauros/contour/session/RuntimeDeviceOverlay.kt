package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.JsonPrimitive

/** One installation's explicit TEST EQ choices for a single catalogue and channel. */
class RuntimeDeviceOverlay(
    internal val catalog: DeviceCatalog,
    internal val channel: ReleaseChannel,
    records: List<DeviceRecord> = emptyList(),
    private val ignoreRecords: Boolean = false,
) {
    private val resolver = DeviceResolver(catalog)
    private val byId = records.associateBy { it.id }

    init {
        require(!ignoreRecords || channel == ReleaseChannel.REVIEW)
        require(byId.size == records.size)
        for (r in records) {
            require(r.id.startsWith("user-added:") && catalog.entry(r.id) == null)
            require(r.driver["userAdded"] == JsonPrimitive(true))
            require(r.stage == Stage.REPORT && r.tested.hardwareProofs.isEmpty())
            require(r.family in setOf(FamilyId.WALKPLAY, FamilyId.FIIO, FamilyId.KTMICRO))
            require(r.settings.isEmpty() && r.ab.mode == AbMode.NONE && r.ab.ramWrite == RamWriteStatus.UNKNOWN)
            val t = r.transports.single()
            val usb = requireNotNull(t.usb)
            require(t.kind == TransportKind.USB_HID && t.stage == Stage.REPORT && t.altIds.isEmpty())
            require(usb.matchByName && usb.productName == r.name && usb.readOnly == t.readOnly)
            require(RecordV2Validator.validate(r).isValid)
        }
    }

    fun hasUsb(vid: Int, pid: Int) = byId.values.any {
        val usb = it.transports.single().usb!!
        usb.vid == vid && usb.pid == pid
    }

    fun resolveUsb(e: AttachedEndpoint): UsbResolution {
        val vid = requireNotNull(e.vid)
        val pid = requireNotNull(e.pid)
        val known = resolver.resolveUsb(vid, pid, e.productName, channel)
        if (known is UsbResolution.Ambiguous || known is UsbResolution.Matched &&
            (!ignoreRecords || known.entry.id == "moondrop-freedsp-mini")) return known
        val matches = byId.values.filter {
            val usb = it.transports.single().usb!!
            usb.vid == vid && usb.pid == pid && usb.productName == e.productName
        }.map {
            val r = requireNotNull(record(it.id, e.uac2Audio != true))
            val route = r.transports.single()
            val entry = CatalogEntry(r.id, r.name, r.vendor, r.family, r.stage, r.addedAt, r.transports, variant = r.variant)
            UsbResolution.Matched(entry, route, requireNotNull(route.usb))
        }
        return when (matches.size) {
            0 -> UsbResolution.NotFound
            1 -> matches.single()
            else -> UsbResolution.Ambiguous(matches.map { it.entry })
        }
    }

    internal fun record(id: String, restrictAudio: Boolean): DeviceRecord? {
        val r = byId[id] ?: return null
        if (!restrictAudio || r.family != FamilyId.WALKPLAY) return r
        val route = r.transports.single()
        return r.copy(transports = listOf(route.copy(readOnly = true, usb = route.usb!!.copy(readOnly = true))))
    }

    fun bind(id: String, readOnly: Boolean): BoundDevice {
        val r = record(id, readOnly) ?: return catalog.bind(id, channel)
        return Families[r.family].bind(r, catalog.enabledFeatures(channel))
    }
}
