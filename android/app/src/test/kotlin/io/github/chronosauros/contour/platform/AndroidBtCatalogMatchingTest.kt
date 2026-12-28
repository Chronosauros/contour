@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.platform.bt.*
import io.github.chronosauros.contour.session.*
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

internal fun asset(path: String) = requireNotNull(DeviceCatalog::class.java.classLoader?.getResourceAsStream(path)) {
    "Missing compiled $path"
}.bufferedReader().use { it.readText() }

internal fun realCatalog() = DeviceCatalog(::asset)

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
    edit(Json.parseToJsonElement(asset(path))).toString()
}

class AndroidBtCatalogMatchingTest {
    private val nano = requireNotNull(realCatalog().entry("snowsky-retro-nano"))
    private val second = nano.copy(id = "test-dac", bluetoothName = "Second",
        bluetoothSdpUuid = "12345678-0000-1000-8000-00805f9b34fb", transports = listOf(
            TransportSpec(TransportKind.BT_RFCOMM, Stage.BETA, false, idleCloseMs = 321)))
    private val catalog = DeviceCatalog {
        if (it == "catalog/index.json") Json.encodeToString(CatalogIndex(2, realCatalog().entries + second))
        else asset(it)
    }

    private class Radio : BtRadio {
        var permitted = true
        var rows = listOf(BtOutput(1, "RETRO NANO", "paired"), BtOutput(2, "Second", "other"),
            BtOutput(3, "Unknown", "irrelevant"))
        val sockets = mutableListOf<Pair<String, TestSocket>>()
        override fun start(changed: () -> Unit) {}
        override fun stop() {}
        override fun needsPermission() = !permitted
        override fun outputs() = if (permitted) rows else rows.map { BtOutput(it.id, it.name, null) }
        override suspend fun connect(output: BtOutput, uuid: UUID, current: () -> Boolean,
                                     register: (() -> Unit) -> Unit): AndroidRfcommLink {
            assertTrue(current())
            val s = TestSocket()
            register { s.link.close() }
            sockets += uuid.toString() to s
            return s.link
        }
    }

    @Test fun catalogueControlsNamesUuidsIdleTimersAndForeground() = runTest {
        val radio = Radio()
        var rows = emptyList<AttachedEndpoint>()
        val host = AndroidBtHost(catalog, ReleaseChannel.BETA, backgroundScope, radio, { "digest" }) { rows = it }
        host.setForeground(true)
        host.start()
        assertEquals(listOf("RETRO NANO", "Second"), rows.map { it.name })
        assertTrue(rows.all { it.permitted })
        for ((i, wait) in listOf(1000L, 321L).withIndex()) {
            val opened = host.open(rows[i])
            val channel = (opened.link as DeviceLink.BtRfcomm).link
            assertEquals(i * 2, radio.sockets.size)
            assertNull(channel.read(0))
            val (uuid, socket) = radio.sockets.last()
            assertEquals(listOf(nano, second)[i].bluetoothSdpUuid, uuid)
            advanceTimeBy(wait * 2)
            assertEquals(1L, socket.closed.count)
            opened.onOperationFinished()
            advanceTimeBy(wait - 1)
            assertEquals(1L, socket.closed.count)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(0L, socket.closed.count)
            assertNull(channel.read(0))
            host.setForeground(false)
            assertEquals(0L, radio.sockets.last().second.closed.count)
            assertTrue(rows.isEmpty())
            assertFailsWith<LinkClosedException> { channel.read(0) }
            host.setForeground(true)
        }
        host.stop()
    }

    @Test fun permissionOnlyOnTapAndBetaRouteHiddenInRelease() = runTest {
        val radio = Radio().apply { permitted = false }
        var rows = emptyList<AttachedEndpoint>()
        val host = AndroidBtHost(catalog, ReleaseChannel.RELEASE, backgroundScope, radio, { "key" }) { rows = it }
        host.start()
        host.setForeground(true)
        val pending = rows.single()
        assertEquals(nano.bluetoothName, pending.name)
        assertFalse(pending.permitted)
        assertFailsWith<LinkClosedException> { host.open(pending) }
        val prompts = mutableListOf<String>()
        host.requestPermission(pending) { prompts += it }
        assertEquals(listOf("android.permission.BLUETOOTH_CONNECT"), prompts)
        radio.permitted = true
        host.refresh()
        assertTrue(rows.single().permitted)
        assertTrue(radio.sockets.isEmpty())
        assertFailsWith<LinkClosedException> { host.open(pending) }
        host.stop()
    }
}
