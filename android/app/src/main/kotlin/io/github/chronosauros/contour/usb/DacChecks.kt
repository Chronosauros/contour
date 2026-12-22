package io.github.chronosauros.contour.usb

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/** The backup of a write test in the app's private files (`files/dac-check/<key>.json`): written before the first write, deleted only after the restore is confirmed ([UnknownTest]). */
class FileBackupStore(context: Context) : UnknownTest.BackupStore {
    private val dir = File(context.applicationContext.filesDir, "dac-check")
    private fun file(key: String) = File(dir, key.filter { it.isLetterOrDigit() || it == '-' } + ".json")
    override fun save(key: String, json: String) {
        dir.mkdirs()
        val f = file(key)
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(json)
        // the backup is whole or not there: a half-written file would be the worst case on the day it is needed
        check(tmp.renameTo(f)) { "backup not saved" }
    }
    override fun load(key: String): String? = file(key).takeIf { it.isFile }?.readText()
    override fun delete(key: String) { file(key).delete() }
}

/**
 * The check of ONE DAC, as the ADD sheet shows it. It lives in the process ([DacChecks]), keyed by VID, PID and USB name, not in the composition: the work (a read, a write test and its restore) is started on
 * the app's own scope and runs to its end when the sheet is closed in the middle, and a sheet that is opened again finds it by that identity ([DacChecks.attach]).
 */
class DacCheck internal constructor(val id: String) {
    sealed interface State {
        /** Nothing started yet. */
        data object Idle : State
        /** The USB permission and the read (and a restore owed from an earlier test, first). */
        data object Reading : State
        /** The read is there ([restoreOwed]: an earlier test's backup could not be put back, nothing else is done). */
        data class Read(val outcome: UnknownProbe.Outcome, val restoreOwed: Boolean = false) : State
        /** The test runs; [done] are the steps that happened. */
        data class Testing(val outcome: UnknownProbe.Outcome, val done: Set<UnknownTest.Step>) : State
        /** The test ended. */
        data class Finished(val outcome: UnknownProbe.Outcome, val test: UnknownTest.Outcome) : State

        /** The person refused the USB permission: TRY AGAIN asks again. */
        data object Refused : State
        /** Nothing could be read at all (the device is gone, it could not be opened). */
        data class Failed(val checkMicAccess: Boolean = false) : State
    }

    var state: State by mutableStateOf(State.Idle)
        internal set
    var restoreOwed by mutableStateOf(false)
        internal set
    internal var sheetKey: String? = null
    internal var readPath: String? = null
    internal var job: Job? = null
}



object DacChecks {
    /**
     * A test that was interrupted leaves its band on the DAC (the band is NOT always RAM only: the Tiny A kept one written without SAVE over a power cycle once another slot was saved, and the Space II and the TP65 are
     * noted the same way) and the backup in the app's files until the sheet restores it. True when that backup is owed for [dac]: its Library card then says TEST DID NOT FINISH with RESTORE EQ.
     */
    fun restoreOwed(dac: UnknownDac): Boolean = !dac.passiveOnly && of(dac).restoreOwed

    private fun hasBackup(context: Context, dac: UnknownDac): Boolean =
        if (dac.key.startsWith("simulated:")) dac.key.endsWith("-owed")
        else UnknownTest.backupState(FileBackupStore(context), UnknownTest.keyOf(dac.vid, dac.pid, dac.name)) != UnknownTest.BackupState.Missing

    /** Load on attachment. A read or test that starts meanwhile owns the next update. */
    internal fun loadBackup(context: Context, dac: UnknownDac) {
        if (dac.passiveOnly) return
        val check = of(dac)
        val app = context.applicationContext
        val before = check.state
        if (before is DacCheck.State.Testing || before is DacCheck.State.Reading) return
        scope.launch(Dispatchers.IO) {
            val owed = hasBackup(app, dac)
            synchronized(check) { if (check.state === before) check.restoreOwed = owed }
        }
    }

    @Synchronized
    internal fun detached(path: String) {
        checks.values.forEach { check ->
            synchronized(check) {
                if (check.readPath == path) check.readPath = null
            }
        }
    }

    /** A detach during permission or the HID wait invalidates the tap even if Android reuses the path. */
    internal fun stillRead(dac: UnknownDac): Boolean {
        val check = of(dac)
        return synchronized(check) { check.readPath == dac.key && check.state is DacCheck.State.Testing }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val checks = HashMap<String, DacCheck>()

    /** The identity of a DAC: VID, PID and USB name, never the USB path. */
    fun idOf(d: UnknownDac): String = "%04x:%04x:%s".format(d.vid, d.pid, d.name.orEmpty())

    @Synchronized
    fun of(d: UnknownDac): DacCheck = checks.getOrPut(idOf(d)) {
        DacCheck(idOf(d)).also { it.restoreOwed = d.key.startsWith("simulated:") && d.key.endsWith("-owed") }
    }

    /**
     * The sheet opens (or is shown again): a test that runs and a restore that is owed are kept as they are; anything else starts a FRESH read, so an old result is never shown as current. Opening ADD asks for
     * the USB permission at once. Call it from an effect or a tap, never from a composition: it writes [DacCheck.state].
     */
    fun attach(context: Context, dac: UnknownDac): DacCheck {
        val check = of(dac)
        synchronized(check) {
            if (check.state is DacCheck.State.Testing || check.state is DacCheck.State.Reading) return check
            start(context, dac, check)
        }
        return check
    }

    /** TRY AGAIN: asks for the permission and reads again. */
    fun read(context: Context, dac: UnknownDac) {
        val check = of(dac)
        synchronized(check) { if (check.state !is DacCheck.State.Testing && check.state !is DacCheck.State.Reading) start(context, dac, check) }
    }

    private fun start(context: Context, dac: UnknownDac, check: DacCheck) {
        check.sheetKey = dac.key
        check.readPath = dac.key
        check.state = DacCheck.State.Reading
        val app = context.applicationContext
        check.job = scope.launch {
            val r = ChipCheck(app).run(dac, FileBackupStore(app))
            val owed = (r as? ChipResult.Done)?.restoreOwed ?: hasBackup(app, dac)
            synchronized(check) {
                check.restoreOwed = owed
                check.state = when (r) {
                    ChipResult.Refused -> DacCheck.State.Refused
                    ChipResult.Failed -> DacCheck.State.Failed()
                    ChipResult.CheckMicAccess -> DacCheck.State.Failed(checkMicAccess = true)
                    is ChipResult.Done -> {
                        if (check.readPath != null) check.readPath = r.readPath ?: dac.key
                        DacCheck.State.Read(r.outcome, r.restoreOwed)
                    }
                }
            }
        }
    }

    /**
     * TEST EQ: the tap is the consent to write.
 Only a state that shows a read can start it. The test runs on the app's scope, so it ends (restore included) even when the sheet is closed meanwhile; the sheet
     * finds it again by the identity of the DAC.
     */
    fun test(context: Context, dac: UnknownDac) {
        val check = of(dac)
        val outcome: UnknownProbe.Outcome
        val readDac: UnknownDac
        synchronized(check) {
            val s = check.state as? DacCheck.State.Read ?: return
            if (s.restoreOwed || UnknownTest.offer(s.outcome.read, s.outcome.plan, dac.name, dac.pid) != null) return
            val path = check.readPath
            if (path == null || check.sheetKey != dac.key) {
                check.state = DacCheck.State.Failed()
                return
            }
            readDac = dac.copy(key = path)
            outcome = s.outcome
            check.restoreOwed = false
            check.state = DacCheck.State.Testing(outcome, emptySet())
        }
        val consent = UnknownTest.Consent.fromTap()
        val app = context.applicationContext
        check.job = scope.launch {
            fun step(s: UnknownTest.Step) {
                val cur = check.state
                if (cur is DacCheck.State.Testing) check.state = cur.copy(done = cur.done + s)
            }
            val run = if (dac.key.startsWith("simulated:")) UnknownDacSimulation.test(consent, dac, ::step)?.let { TestRun.Done(it, outcome) } ?: TestRun.Failed
            else ChipCheck(app).test(consent, readDac, FileBackupStore(app), ::step)
            val owed = (run as? TestRun.Done)?.outcome?.backupKept == true || hasBackup(app, dac)
            synchronized(check) {
                check.state = when (run) {
                    TestRun.Refused -> DacCheck.State.Refused
                    TestRun.Failed -> DacCheck.State.Failed()
                    is TestRun.Done -> {
                        val fresh = run.fresh
                        val slot = run.outcome.foundSlot
                        val read = if (slot == null) fresh.read else fresh.read?.withSlot(slot)
                        DacCheck.State.Finished(UnknownProbe.Outcome(fresh.hids, fresh.plan, read), run.outcome)
                    }
                }
                check.restoreOwed = owed
            }

        }
    }

}
