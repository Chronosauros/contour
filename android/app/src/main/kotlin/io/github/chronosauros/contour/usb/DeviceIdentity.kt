package io.github.chronosauros.contour.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import io.github.chronosauros.contour.ContourApplication
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.session.*

/** Legacy NEW DAC discovery. The session catalogue has first claim on every known endpoint. */
internal object DeviceIdentity {
    val probeLock = kotlinx.coroutines.sync.Mutex()
    private const val AUDIO_STREAMING = 2

    fun interfacesOf(device: UsbDevice): List<UsbInterface> =
        device.takeIf { it.configurationCount > 0 }?.getConfiguration(0)?.let { c -> (0 until c.interfaceCount).map { c.getInterface(it) } }
            ?: (0 until device.interfaceCount).map { device.getInterface(it) }

    fun audioProtocols(interfaces: List<UsbInterface>) =
        interfaces.filter { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }.map { it.interfaceProtocol }

    /** The DAC has a microphone input: an audio streaming interface that only sends to the phone (the feedback of a playback one stands beside its OUT endpoint). */
    fun records(interfaces: List<UsbInterface>) = interfaces.any { i ->
        i.interfaceClass == UsbConstants.USB_CLASS_AUDIO && i.interfaceSubclass == AUDIO_STREAMING && i.endpointCount > 0 &&
            (0 until i.endpointCount).all { i.getEndpoint(it).direction == UsbConstants.USB_DIR_IN }
    }

    fun resolve(context: Context, device: UsbDevice): UsbResolution {
        val app = (context.applicationContext as ContourApplication).container
        return DeviceResolver(app.catalog).resolveUsb(device.vendorId, device.productId, device.productName, app.channel)
    }

    fun unknown(context: Context, device: UsbDevice): Boolean {
        val app = (context.applicationContext as ContourApplication).container
        if (device.productName.isNullOrBlank() && (app.hub.overlay.hasUsb(device.vendorId, device.productId) || app.visibleEntries.any { entry ->
                entry.transports.any { route -> (listOfNotNull(route.usb) + route.altIds).any {
                    it.vid == device.vendorId && it.pid == device.productId
                } }
            })) return false
        return resolve(context, device) == UsbResolution.NotFound &&
            AddedDacs.find(device.vendorId, device.productId, device.productName) == null
    }
}
