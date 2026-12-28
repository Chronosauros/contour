@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import androidx.compose.runtime.snapshots.Snapshot
import io.github.chronosauros.contour.BuildConfig
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.bt.AndroidBtHost
import io.github.chronosauros.contour.platform.storage.SessionStores
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.DacSimulation
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal abstract class AppSessionFixture {
    @get:Rule val folder = TemporaryFolder()
    protected val catalog = realCatalog()
    protected var link: ReviewLink? = null
    protected var opens = 0
    protected var tx = 0
    protected var sends = 0
    protected var noReturn = false
    protected var beforeSend: suspend () -> Unit = {}
    protected var onReply: (ByteArray) -> Unit = {}
    protected var beforeRead: suspend () -> Unit = {}
    protected var onRequest: (ByteArray) -> Unit = {}
    /** The simulated DAC answers at once. This gives a transfer its protocol pauses, in virtual time. */
    protected var onPause: suspend (Int) -> Unit = {}
    protected lateinit var store: ProfileStore
    protected lateinit var root: java.io.File
    protected lateinit var model: AppModel
    protected lateinit var app: ContourAppContainer
    protected lateinit var device: AppSession

    protected fun TestScope.flush() {
        repeat(3) { Snapshot.sendApplyNotifications(); runCurrent() }
    }

    /** Review by default, so a test reaches what is not released yet. */
    protected var channel = ReleaseChannel.REVIEW

    protected fun TestScope.start(name: String?, loaded: Boolean = true, backups: BackupStore? = null,
                                  bluetooth: AndroidBtHost? = null, cable: ReviewLink? = null,
                                  quiet: kotlinx.coroutines.flow.StateFlow<Boolean>? = null,
                                  /** The storage of an earlier start: the same installed app once more. */
                                  kept: java.io.File? = null,
                                  /** The DAC is attached before the app starts, so the app never sees it plugged in. */
                                  plugged: Boolean = false) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        root = kept ?: folder.newFolder()
        val fake = cable ?: name?.let { assertNotNull(DacSimulation.open(it, catalog), name) }
        link = fake
        val opener = LinkOpener { ep ->
            opens++
            val open = requireNotNull(fake).open(ep)
            val port = (open.link as DeviceLink.UsbHid).link
            object : OpenedLink by open {
                override fun close() {
                    if (noReturn && app.hub.state.value is HubState.AwaitingReturn)
                        app.simulate(TransportKind.USB_HID, emptyList())
                    else open.close()
                }
                override val link = DeviceLink.UsbHid(object : ReportLink by port {
                    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
                        sends++
                        tx++
                        beforeSend()
                        port.send(reportId, kind, payload)
                    }
                    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                                                 matches: (ByteArray) -> Boolean): ByteArray {
                        tx++
                        beforeRead()
                        onRequest(payload)
                        return port.request(reportId, payload, timeoutMs, matches).also(onReply)
                    }
                    override suspend fun pause(ms: Int) {
                        onPause(ms)
                        port.pause(ms)
                    }
                })
            }
        }
        val stores = SessionStores(root)
        app = ContourAppContainer(catalog, channel,
            if (backups == null) stores else SessionStores(stores.journal, stores.ledger, backups, stores.optIn, stores.ramNotes),
            Clock { testScheduler.currentTime }, bluetooth ?: opener, scope = scope, bluetooth = bluetooth, quiet = quiet)
        store = ProfileStore(root)
        model = AppModel(store, scope, ProfileNames(listOf("Low", "Mid", "Top"),
            { "Profile $it" }, "FROM DAC"), app.editors, dispatcher)
        device = AppSession(app, model, scope, isSimulated = true, planner = dispatcher)
        scope.launch {
            app.start { if (plugged) fake?.attach(app) }
            if (!plugged) fake?.attach(app)
        }
        if (loaded) model.load()
        flush()
        assertFalse(model.loadError)
    }

    protected fun wiring(test: suspend TestScope.() -> Unit) = runTest {
        org.junit.Assume.assumeTrue(BuildConfig.BUILD_TYPE in setOf("debug", "perf"))
        val channel = Proven.releaseChannel
        Proven.releaseChannel = ReleaseChannel.REVIEW
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { test() } finally {
            if (::app.isInitialized) app.dispose()
            Dispatchers.resetMain()
            Proven.releaseChannel = channel
        }
    }
}
