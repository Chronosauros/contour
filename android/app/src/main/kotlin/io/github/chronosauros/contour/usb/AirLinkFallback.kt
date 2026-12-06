package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbDevice

/**
 * The FiiO Air Link whose first read of a connection failed (its HID descriptor was rejected, or it did not answer: an older firmware may have no PEQ) is not a record until it is detached: [DeviceIdentity]
 * answers null for it, so the app shows no error and the unknown-device card and the report path ([UnknownDac.of]) appear. Process memory only, keyed by the USB device (its path and ids), cleared when that device is
 * detached ([DeviceController]) and with the process. Only the Air Link's target ([io.github.chronosauros.contour.core.native.FiioAirLink.fallsBackToReport]) is ever put here.
 */
internal object AirLinkFallback {
    private val devices = HashSet<String>()

    /** Told when the set changed ([UnknownDacs] lists the bus again then); the card is only as current as the list. */
    @Volatile var onChange: (() -> Unit)? = null

    private fun key(device: UsbDevice) = "${device.deviceName}:${device.deviceId}:${device.vendorId}:${device.productId}"

    fun holds(device: UsbDevice): Boolean = synchronized(devices) { devices.isNotEmpty() && key(device) in devices }

    fun add(device: UsbDevice) {
        if (synchronized(devices) { devices.add(key(device)) }) onChange?.invoke()
    }

    /** Forgets every device that is not among [present] (the bus as Android lists it): a detach nobody heard. */
    fun prune(present: Collection<UsbDevice>) {
        val here = present.map { key(it) }.toSet()
        if (synchronized(devices) { devices.retainAll(here) }) onChange?.invoke()
    }

    /** The device was detached: it is a record again at its next attach. */
    fun clear(device: UsbDevice?) {
        device ?: return
        if (synchronized(devices) { devices.remove(key(device)) }) onChange?.invoke()
    }
}
