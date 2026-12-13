package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.native.FiioAirLink

/**
 * The one place the app turns a USB device into a [DeviceTarget]: the exact VID:PID of the Contour 1.5 DACs, and for the 1.6 families
 * (Moondrop Dawn Pro 2, Kiwi Ears Allegro Mini, Moondrop Echo-A) the USB product name as well. A device that is neither is not a DAC to Contour.
 * A FiiO Air Link whose first read failed ([AirLinkFallback]) is not one either, until it is detached.
 */
internal object DeviceIdentity {
    fun interfacesOf(device: UsbDevice): List<UsbInterface> =
        device.takeIf { it.configurationCount > 0 }?.getConfiguration(0)?.let { c -> (0 until c.interfaceCount).map { c.getInterface(it) } }
            ?: (0 until device.interfaceCount).map { device.getInterface(it) }

    fun audioProtocols(interfaces: List<UsbInterface>) =
        interfaces.filter { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }.map { it.interfaceProtocol }

    fun target(device: UsbDevice): DeviceTarget? =
        DeviceTarget.findDevice(device.vendorId, device.productId, device.productName)?.let {
            if (it.isTest) it.withUsbAudio(audioProtocols(interfacesOf(device))) else it
        }?.takeUnless { FiioAirLink.isAirLink(it) && AirLinkFallback.holds(device) }
}
