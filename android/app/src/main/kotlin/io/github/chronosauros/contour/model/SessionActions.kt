package io.github.chronosauros.contour.model

import android.content.Context
import androidx.compose.runtime.*
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.device.VerificationResult
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.text
import io.github.chronosauros.contour.usb.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

internal class SessionActions(private val d: AppSession, private val context: Context?) {
    var active by mutableStateOf(false)
        private set
    fun run(block: suspend () -> Unit) {
        if (active) return
        active = true
        d.scope.launch {
            try {
                block()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                d.model.notice = Notice((d.hub.uiState.value.failure ?: SessionFailure.from(e)).text(d.abDeviceName))
            } finally {
                active = false
                d.present()
            }
        }
    }

    fun probe(label: String) {
        if (d.sender.busy || d.abBypassed) return
        if (d.connected != null) {
            val epoch = d.connectionEpoch
            run {
                ReadFlow(d.hub).read(epoch)
                UsbLog.line("PROBE $label read")
            }
            return
        }
        val endpoint = d.app.usb?.endpoints?.singleOrNull { it.permitted } ?: return
        val candidate = d.app.visibleEntries.singleOrNull { it.id == label || it.name == label } ?: return
        run {
            val epoch = d.hub.probe.currentEpoch()
            val found = DeviceIdentity.probeLock.withLock {
                d.hub.probe.probe(endpoint, candidate.id, expectedEpoch = epoch, explicitUserAction = true)
            }
            UsbLog.line("PROBE $label match=${found != null}")
        }
    }

    private var who: TestWatch.Id? = null
    private var observed: TesterWatchState = TesterWatchState.Idle
    private var baseline: DacRead? = null
    /** The report store retains answers across rotations. Only the hub judges a physical replug. */
    fun watch(next: SessionUiState) {
        val ctx = context
        if (ctx != null && !ctx.resources.getBoolean(R.bool.device_report)) return
        if (ctx == null && !d.isSimulated) return
        val usb = d.app.usb?.currentDevice
        val watch = next.testerWatch
        if (watch == TesterWatchState.Cancelled && observed != watch)
            who?.let { TestWatch.onSendUnverified(ctx, it, d.app.unitKey(it.vid, it.pid, it.name)) }
        val added = d.addedDac
        if (d.requiresWatch && added != null && d.connected != null) {
            val id = TestWatch.Id(added.vid, added.pid, added.name)
            who = id
            // A process restart can retain a witnessed unplug but lose the live hub watch.
            if (watch == TesterWatchState.Idle && baseline !== d.snapshot) {
                val s = d.snapshot ?: return
                TestWatch.pendingReference(id)?.let { saved ->
                    val epoch = d.connectionEpoch
                    d.scope.launch {
                        val kept = runCatching { d.hub.matches(s.raw, listOf(saved), epoch).single() }
                            .getOrNull() ?: return@launch
                        if (d.snapshot === s && d.connectionEpoch == epoch)
                            TestWatch.onConnectRead(ctx, id, s, kept)
                    }
                }
            }
        } else if (d.requiresWatch && usb != null && d.connected != null && ctx != null && !d.isSimulated) {
            val endpoint = d.app.usb.endpoints.singleOrNull { it.vid == usb.vendorId && it.pid == usb.productId }
                ?: return
            if (d.entry(endpoint)?.id != d.connected?.unit?.recordId) return
            val id = TestWatch.Id(usb.vendorId, usb.productId, endpoint.productName ?: return)
            if (who != id) {
                who = id
                TestWatch.onSeen(ctx, id) {
                    runCatching { UnknownDac.of(ctx, usb, includeSupported = true)?.let {
                        DeviceReport.payloadJson(it, DeviceReport.Env.current(), null, null)
                    } }.getOrNull()
                }
            }
        }
        if (d.connected != null && !d.requiresWatch) who = null
        val id = who ?: return
        fun unitKey() = d.app.unitKey(id.vid, id.pid, id.name)
        fun detached() = TestWatch.onDetached(ctx, id.vid, id.pid, id.name)
        when (watch) {
            is TesterWatchState.AwaitingReplugCheck -> if (watch.detached) {
                if (observed != watch) detached()
            } else {
                val s = d.snapshot ?: return
                if (observed != watch || baseline !== s &&
                    (next.verification as? VerificationResult.Verified)?.state == s.raw) {
                    TestWatch.onVerifiedSend(ctx, id, "session-${d.connectionEpoch}", s, next.testerFrames, unitKey())
                    baseline = s
                }
            }
            TesterWatchState.ConfirmedAfterReplug, TesterWatchState.MismatchAfterReplug -> {
                if (watch == observed) return
                val s = d.snapshot ?: return
                detached()
                TestWatch.onConnectRead(ctx, id, s, watch == TesterWatchState.ConfirmedAfterReplug, unitKey())
            }
            TesterWatchState.Cancelled, TesterWatchState.Idle -> Unit
        }
        observed = watch
    }
}
