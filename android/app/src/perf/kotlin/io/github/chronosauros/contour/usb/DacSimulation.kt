package io.github.chronosauros.contour.usb

import android.os.SystemClock
import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.core.runtimeRecord
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.*
import io.github.chronosauros.contour.platform.storage.SessionStores
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.sim.SimC1
import io.github.chronosauros.contour.usb.sim.SimCayinRu3
import io.github.chronosauros.contour.usb.sim.SimDusk
import io.github.chronosauros.contour.usb.sim.SimFiio
import io.github.chronosauros.contour.usb.sim.SimFosi
import io.github.chronosauros.contour.usb.sim.SimFreeDspMini
import io.github.chronosauros.contour.usb.sim.SimIo
import io.github.chronosauros.contour.usb.sim.SimKtMicro
import io.github.chronosauros.contour.usb.sim.SimMoondrop
import io.github.chronosauros.contour.usb.sim.SimWalkPlay
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal object DacSimulation {
    private val units = HashMap<String, NativePort>()

    fun create(request: String, host: ContourAppContainer, root: File,
               clock: Clock = Clock { SystemClock.elapsedRealtime() },
               scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
               environment: () -> DeviceReport.Env = { DeviceReport.Env.current() }): Pair<ContourAppContainer, ReviewLink?> {
        val names = request.split(',').map { it.trim() }
        val link = names.firstNotNullOfOrNull { open(it, host.catalog, units) }
        val app = ContourAppContainer(host.catalog, host.channel, SessionStores(File(root, "review-session")),
            clock, opener = link ?: LinkOpener { error("No simulated DAC") }, scope = scope, quiet = MutableStateFlow(true))
        TestWatch.useMemory()
        val added = names.firstNotNullOfOrNull { added(it) }?.takeUnless { "keyx" in names }
        AddedDacs.set(listOfNotNull(added))
        app.replaceAdded(AddedDacs.list())
        if (added != null) {
            val dac = subject(added)
            val passed = UnknownTest.Outcome(UnknownTest.Status.PASSED, true, true, null, false)
            TestWatch.onAdded(null, added, DeviceReport.payloadJson(dac, environment(), null, passed))
        }
        return app to link
    }

    private fun added(name: String) = when (name) {
        "added-walkplay" -> AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4317, "Kart Aura Pro", 10)
        "added-kt" -> AddedDac(AddedDac.Kind.KT_MICRO, 0x31B2, 0x0117, "Allegro Nano", 5, 24000)
        "keyx" -> AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4321, "Truthear KEYX", 10)
        "added-ru3", "added-ru3-off" -> AddedDac(AddedDac.Kind.CAYIN_RU3, 0x2D87, 0x003B, "Cayin RU3 (U2)", 10)
        else -> null
    }

    private fun subject(a: AddedDac) = UnknownDacSimulation.open("keyx")!!.single().copy(
        key = "simulated:added-${a.pid}", vid = a.vid, pid = a.pid, name = a.name, maker = null)

    fun unknown(name: String) = added(name)?.let { listOf(subject(it)) }

    fun open(name: String, catalog: DeviceCatalog, units: MutableMap<String, NativePort> = mutableMapOf()): ReviewLink? {
        added(name)?.let { a ->
            // KEYX is visible on the bus before ADD, but has no matching session record yet.
            val channel = ReleaseChannel.REVIEW
            val record = requireNotNull(a.runtimeRecord(catalog.enabledFeatures(channel), nameDigest(a.name)))
            val device = RuntimeDeviceOverlay(catalog, channel, listOf(record)).bind(record.id, false)
            val port = synchronized(units) {
                units.getOrPut(name) {
                    when (a.kind) {
                        AddedDac.Kind.KT_MICRO -> SimKtMicro()
                        AddedDac.Kind.CAYIN_RU3 -> SimCayinRu3(mode = if (name.endsWith("-off")) 0 else 9)
                        else -> SimWalkPlay(device)
                    }
                }
            }
            return Bus(port) { requireNotNull(record.transports.single().usb) }
        }
        // Any record by its id, and "<id>-alt" for its other USB identity (UAC 1.0, or the Air Link's newer firmware).
        val alternate = name.endsWith("-alt")
        if (name == "ds3" || name == "ds3-uac1" || name.removeSuffix("-alt") == "fosi-audio-ds3") {
            val uac1 = alternate || name == "ds3-uac1"
            val dac = synchronized(units) { units.getOrPut(name) { SimFosi(uac1 = uac1) } }
            return Bus(dac) {
                (dac as SimFosi).endpoint
            }
        }
        if (name == "freedsp-replug") {
            (synchronized(units) { units["freedsp"] } as? SimFreeDspMini)?.replug()
            return open("freedsp", catalog, units)
        }
        if (name == "c1" || name == "fosi-audio-c1") {
            val dac = synchronized(units) { units.getOrPut(name) { SimC1() } }
            return Bus(dac) { (dac as SimC1).endpoint }
        }
        val id = when (name) {
            "micro" -> "crinear-protocol-micro"
            "max" -> "crinear-protocol-max"
            "trn" -> "trn-black-pearl"
            "ka15" -> "fiio-ka15"
            "k13" -> "fiio-k13-r2r"
            "melody" -> "snowsky-melody"
            "tinya" -> "snowsky-tiny-a"
            "dawn" -> "moondrop-dawn-pro-2"
            "freedsp", "freedsp-bass", "freedsp-odd", "freedsp-loud", "freedsp-shelf", "freedsp-drop" -> "moondrop-freedsp-mini"
            "jm12" -> "jcally-jm12"
            "allegro" -> "kiwi-ears-allegro-mini"
            "ad1pro" -> "kiwi-ears-ad1-pro"
            "airlink", "airlink-newfw", "airlink-stuck" -> "fiio-air-link"
            "dusk" -> "moondrop-dusk"
            "may" -> "moondrop-may"
            "echo" -> "moondrop-echo-a"
            "octave" -> "nicehck-octave"
            "melody-cold", "tinya-cold", "jiezi-cold" -> mapOf("melody" to "snowsky-melody", "tinya" to "snowsky-tiny-a", "jiezi" to "fiio-jiezi").getValue(name.removeSuffix("-cold"))
            "ember" -> "aful-ember-01"
            else -> name.removeSuffix("-alt").takeIf { catalog.entry(it) != null } ?: return null
        }
        val target = catalog.bind(id, ReleaseChannel.REVIEW)
        val preview = catalog.preview(id)
        val dac = synchronized(units) {
            units.getOrPut(name) {
                when {
                    // the Air Link on firmware 2.3.0 as the two readings of 09.12.2026 have it: on Pop, its user slots at 160-162 (slot 8 ignored), or ignoring every switch
                    name == "airlink-newfw" -> SimFiio(target, preview, startSlot = 1, reachable = (0..6).toSet() + setOf(160, 161, 162))
                    name == "airlink-stuck" -> SimFiio(target, preview, startSlot = 1, reachable = emptySet())
                    target.record.family == FamilyId.FIIO -> SimFiio(target, preview, staleSlot = name.endsWith("-cold"))
                    id == "moondrop-freedsp-mini" -> SimFreeDspMini(line = UsbLog::line, tx = UsbLog::tx, rx = UsbLog::rx, slot = if (name == "freedsp-bass") 1 else 7, variant = name.removePrefix("freedsp-").takeIf { it in setOf("odd", "loud", "shelf", "drop") }.orEmpty())
                    id == "moondrop-dawn-pro-2" -> SimMoondrop(staysOnIndex = name == id)
                    target.record.family == FamilyId.KTMICRO -> SimKtMicro(target)
                    target.record.family == FamilyId.MOONDROP_GEN1 -> SimDusk(target)
                    else -> SimWalkPlay(target)
                }
            }
        }
        val route = catalog.record(id).transports.single { it.kind == TransportKind.USB_HID }
        return Bus(dac) { if (alternate) route.altIds.single() else requireNotNull(route.usb) }
    }

    /** Closing after the terminal transfer emulates the firmware reboot. Always
     * submit absence and a fresh enumeration through the ordinary host FIFO. */
    private class Bus(val dac: NativePort, val identity: () -> UsbIdSpec) : ReviewLink {
        private lateinit var app: ContourAppContainer
        private var current: AttachedEndpoint? = null
        override fun attach(container: ContourAppContainer) {
            app = container
            val usb = identity()
            current = AttachedEndpoint(PhysicalEndpointId(UUID.randomUUID().toString()), TransportKind.USB_HID,
                true, usb.vid, usb.pid, usb.productName, localUnitKey = nameDigest("review-unit"), uac2Audio = true)
            app.simulate(TransportKind.USB_HID, listOfNotNull(current))
        }

        override suspend fun open(endpoint: AttachedEndpoint): OpenedLink {
            check(current == endpoint)
            return object : OpenedLink {
                private var closed = false
                override val link = DeviceLink.UsbHid(SimIo(dac) { check(!closed && endpoint == current) })
                override fun close() {
                    if (closed) return
                    closed = true
                    if (app.hub.state.value !is HubState.AwaitingReturn || endpoint != current) return
                    current = null
                    app.simulate(TransportKind.USB_HID, emptyList())
                    app.scope.launch {
                        delay(120)
                        if (current == null) attach(app)
                    }
                }
            }
        }
    }
}
