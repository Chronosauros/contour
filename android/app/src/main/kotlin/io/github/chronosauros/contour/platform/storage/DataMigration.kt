package io.github.chronosauros.contour.platform.storage

import android.content.Context
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.device.DeviceRecord
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.model.ProfileHistory
import io.github.chronosauros.contour.model.ProfileStore
import io.github.chronosauros.contour.model.SavedState
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.usb.AddedStore
import java.io.File

/** Keep the 1.9.9 sources, including test-watch.json, intact for downgrade. The library,
 * added devices and volume trims still have their original formats and owners. */
internal class DataMigration(
    private val root: File,
    private val catalog: DeviceCatalog,
    private val channel: ReleaseChannel,
    private val ledger: LedgerStore,
) {
    class Validated(
        val state: SavedState?,
        val profiles: List<Profile>,
        val history: Map<String, ProfileHistory>,
        val added: AddedStore.Stored,
        val trims: Map<String, Int>,
    )

    fun validate(trims: Map<String, *>): Validated {
        val library = ProfileStore(root)
        return library.readLibrary { validateLibrary(library, trims) }
    }

    private fun validateLibrary(library: ProfileStore, trims: Map<String, *>): Validated {
        val state = library.loadState()
        val added = AddedStore.load(root.child("added-dacs.json"))
        val resolver = DeviceResolver(catalog)
        val keep = added.entries.filterNot {
            resolver.resolveUsb(it.vid, it.pid, it.name, channel) is UsbResolution.Matched
        }
        return Validated(state, library.loadProfiles(state?.deletedIds.orEmpty()), library.loadHistory(),
            AddedStore.Stored(keep, added.skipped), trims.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap())
    }

    /** Run at the handover, while the old controller is no longer writing slot_records.
     * The presence of a ledger (even with all names removed) seals that route. */
    fun migrateSlots(preferences: Map<String, *>) {
        val ds3 = catalog.record("fosi-audio-ds3")
        migrateLabels(ds3, preferences, "", "usb-hid", nameFirst = false)
        migrateLabels(ds3, preferences, "uac1:", "usb-hid-uac1", nameFirst = false)
        // 1.9.12 kept K13 names on the phone, in reverse order to the DS3 rows.
        // DeviceTarget.caps used the USB product spelling (FIIO, not the display brand).
        val k13 = catalog.entry("fiio-k13-r2r") ?: return
        val product = k13.transports.singleOrNull()?.usb?.productName ?: return
        if (preferences.keys.any { it.startsWith("$product:") })
            migrateLabels(catalog.record(k13.id), preferences, "", "usb-hid", nameFirst = true, product)
    }

    private fun migrateLabels(record: DeviceRecord, preferences: Map<String, *>, prefix: String,
                              route: String, nameFirst: Boolean, keyName: String = record.name) {
        if (ledger.read(record.id, route) != null) return
        val names = mutableMapOf<Int, String>()
        val registers = mutableMapOf<Int, String>()
        for (slot in record.slots.user) {
            val raw = preferences["$prefix$keyName:$slot"] as? String ?: continue
            val first = raw.substringBefore('\n')
            val second = raw.substringAfter('\n', "")
            val comparison = if (nameFirst) second else first
            val name = if (nameFirst) first else second
            if (name.isBlank() || comparison.substringBefore('|').toIntOrNull() == null ||
                comparison.substringAfter('|', "").isEmpty()) continue
            names[slot] = name
            // The old comparison is not a v2 fingerprint and must never confirm a write.
            registers[slot] = "v1:$comparison"
        }
        if (names.isNotEmpty()) ledger.write(SlotLedger(record.id, route, names, registers))
    }

    fun run(context: Context): Validated {
        fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE).all
        val data = validate(prefs("volume_trim"))
        migrateSlots(prefs("slot_records"))
        return data
    }
}
