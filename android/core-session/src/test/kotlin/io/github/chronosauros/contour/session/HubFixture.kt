@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.FiioBoundDevice
import io.github.chronosauros.contour.family.fiio.FiioTestLink
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.*

/** The catalogue with one record put back in the Beta with no hardware proof: a DAC still under test. */
internal fun betaCatalog(id: String = "jcally-pj3") = DeviceCatalog { path ->
    val beta = JsonPrimitive("beta")
    fun edit(node: JsonElement): JsonElement = when {
        node is JsonArray -> JsonArray(node.map(::edit))
        node !is JsonObject -> node
        node["id"] != JsonPrimitive(id) -> JsonObject(node.mapValues { edit(it.value) })
        else -> JsonObject(node + buildMap {
            put("stage", beta)
            put("transports", JsonArray(node.getValue("transports").jsonArray.map { JsonObject(it.jsonObject + ("stage" to beta)) }))
            node["tested"]?.let { put("tested", JsonObject(it.jsonObject + ("hardwareProofs" to JsonArray(emptyList())))) }
        })
    }
    edit(Json.parseToJsonElement(resourceText(path))).toString()
}

internal val curve = Profile("p", "EQ", bands = listOf(Band("peak", FilterType.PEAK, 1000.0, -3.0, 1.0)),
    preampDb = 0.0, createdAt = 0, updatedAt = 0)

internal class MemoryStore : JournalStore {
    var json: String? = null
    var writes = 0
    var clears = 0
    var full = false
    override fun read(): PendingWriteRecord? = json?.let { Json.decodeFromString(it) }
    override fun write(record: PendingWriteRecord) {
        check(!full)
        writes++
        json = Json.encodeToString(record)
    }
    override fun clear() {
        clears++
        json = null
    }
}

internal class HubFixture(
    val scope: TestScope,
    val store: MemoryStore = MemoryStore(),
    val catalog: DeviceCatalog = DeviceCatalog(::resourceText),
    channel: ReleaseChannel = ReleaseChannel.BETA,
    processScope: CoroutineScope = scope.backgroundScope,
    val backups: BackupStore = MemoryBackupStore(),
    val ledger: LedgerStore = MemoryLedgerStore(),
    journalStore: JournalStore = store,
    /** Null as on a host without background reads. */
    quiet: kotlinx.coroutines.flow.StateFlow<Boolean>? = null,
) : LinkOpener {
    private val links = mutableMapOf<PhysicalEndpointId, DeviceLink>()
    val opens = mutableListOf<PhysicalEndpointId>()
    val closes = mutableListOf<PhysicalEndpointId>()
    var beforeOpen: suspend () -> Unit = {}
    val clock = Clock { scope.testScheduler.currentTime }
    val hub = DeviceHub(catalog, channel, "android", this, clock, journalStore, processScope, ledger, backups, quiet = quiet)
    val send = SendFlow(hub)
    val state get() = hub.state.value
    val connected get() = assertIs<HubState.Connected>(state)
    val read get() = assertNotNull(connected.dacState)
    val slot get() = assertNotNull(read.activeSlot)
    val epoch get() = connected.epoch

    override suspend fun open(endpoint: AttachedEndpoint): OpenedLink {
        check(endpoint.permitted)
        opens += endpoint.id
        beforeOpen()
        return object : OpenedLink {
            override val link = links.getValue(endpoint.id)
            override fun close() { closes += endpoint.id }
        }
    }

    fun usb(id: String, handle: String = id, alternate: Boolean = false): AttachedEndpoint {
        val route = catalog.record(id).transports.single { it.kind == TransportKind.USB_HID }
        val usb = if (alternate) route.altIds.single() else requireNotNull(route.usb)
        return AttachedEndpoint(PhysicalEndpointId(handle), route.kind, true, usb.vid, usb.pid, usb.productName)
    }

    fun fiio(id: String = "fiio-ka15") = FiioTestLink(catalog.bind(id, ReleaseChannel.BETA) as FiioBoundDevice)

    fun map(e: AttachedEndpoint, link: DeviceLink) { links[e.id] = link }

    suspend fun show(vararg endpoints: AttachedEndpoint) {
        hub.onEndpointsChanged(endpoints.toList())
        scope.runCurrent()
    }

    suspend fun attach(endpoint: AttachedEndpoint, link: ReportLink) {
        map(endpoint, DeviceLink.UsbHid(link))
        show(endpoint)
    }

    suspend fun setting(id: String = "uac", value: Int = 1): SendResult.AwaitingReturn =
        assertIs(send.writeSetting(id, value, epoch, explicitUserAction = true))

    suspend fun save(to: SlotRef = slot): SendResult.AwaitingReturn =
        assertIs(send.send(curve, to, epoch, explicitUserAction = true))
}

internal fun pj3() = KtTestLink().apply {
    ack = 0x4f
    regs.clear()
    regs[1] = byteArrayOf(0, 3, 0, 0)
    regs[0x66] = ByteArray(4)
    regs[0x24] = "2024".encodeToByteArray()
    regs[0x34] = byteArrayOf(1, 0, 0, 0)
    listOf(61, 122, 184, 248, 316, 392).forEachIndexed { index, hz ->
        regs[0x35 + 2 * index] = byteArrayOf(0, 0, hz.toByte(), (hz shr 8).toByte())
        regs[0x36 + 2 * index] = byteArrayOf(0xbc.toByte(), 2, 0, 0)
    }
}
