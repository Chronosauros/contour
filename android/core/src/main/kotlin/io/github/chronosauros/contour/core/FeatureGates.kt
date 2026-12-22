package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import io.github.chronosauros.contour.session.*

/** Android installs its asset catalogue before discovery. JVM callers use the same compiled resources. */
object Discovery {
    private val classpath by lazy {
        DeviceCatalog { path -> requireNotNull(Discovery::class.java.getResource("/$path")) { path }.readText() }
    }
    @Volatile private var assets: DeviceCatalog? = null
    fun install(catalog: DeviceCatalog) { assets = catalog }
    val catalog get() = assets ?: classpath
    internal fun usb(id: String) = requireNotNull(catalog.entry(id)!!.transports.single { it.kind == TransportKind.USB_HID }.usb)
    internal fun bands(id: String) = catalog.record(id).peq.stored.bands.value
    internal fun fiio(id: String) = (catalog.bind(id, Proven.releaseChannel) as FiioBoundDevice).config
    internal fun resolve(vid: Int, pid: Int, name: String?, channel: ReleaseChannel = Proven.releaseChannel) =
        DeviceResolver(catalog).resolveUsb(vid, pid, name, channel) as? UsbResolution.Matched
}

internal object FeatureGates {
    fun isEnabled(id: String): Boolean =
        FeatureRegistry.isEnabled(Discovery.catalog.features, id, Proven.releaseChannel)
}
