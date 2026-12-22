package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One explicitly identified protocol candidate per attempt. No tokens or device session. */
class ProbeFlow internal constructor(
    private val hub: DeviceHub,
    private val catalog: DeviceCatalog,
    private val channel: ReleaseChannel,
    private val opener: LinkOpener,
) {
    private var probing: AttachedEndpoint? = null
    suspend fun currentEpoch() = hub.runner.observe { hub.runner.epoch }

    internal fun observe(snapshot: List<AttachedEndpoint>, selection: Selection) {
        if (probing?.let { it !in snapshot || selection !is Selection.None } == true) {
            probing = null
            hub.runner.retire(Departure.Unplanned)
        }
    }

    suspend fun probe(endpoint: AttachedEndpoint, candidateId: String,
                      expectedEpoch: Long? = null, explicitUserAction: Boolean = true): ProbeResult? {
        if (!explicitUserAction) refuse(WriteRefusalCode.PLATFORM_BLOCKED)
        require(endpoint.transport == TransportKind.USB_HID && endpoint.permitted)
        val epoch = expectedEpoch ?: hub.runner.observe { hub.runner.epoch }
        return hub.runner.run(epoch) {
            check(hub.state.value == HubState.Disconnected && hub.attached(endpoint))
            hub.ui.during(BusyKind.PROBE) {
                val device = catalog.bind(candidateId, channel)
                val driver = Families.probeDriver(device)
                val usb = device.record.transports.singleOrNull { it.kind == TransportKind.USB_HID &&
                    ChannelPolicy.allows(it.stage, channel) } ?: return@during null
                if (TransportKind.USB_HID !in driver.transports ||
                    (listOfNotNull(usb.usb) + usb.altIds).none { it.vid == endpoint.vid }) return@during null
                probing = endpoint
                try {
                    val link = hub.runner.open(opener, endpoint) as DeviceLink.UsbHid
                    val log = WireRingLog()
                    val match = WriteGuard.probe(driver, device, link.link, log)
                    currentCoroutineContext().ensureActive()
                    match?.copy(frames = log.snapshot())
                } catch (_: LinkTimeoutException) {
                    null
                } finally {
                    probing = null
                    if (epoch == hub.runner.epoch) hub.runner.release()
                }
            }
        }
    }
}
