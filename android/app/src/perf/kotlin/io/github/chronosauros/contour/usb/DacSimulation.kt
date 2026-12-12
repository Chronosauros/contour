package io.github.chronosauros.contour.usb

import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.usb.sim.SimDusk
import io.github.chronosauros.contour.usb.sim.SimFiio
import io.github.chronosauros.contour.usb.sim.SimFosi
import io.github.chronosauros.contour.usb.sim.SimFreeDspMini
import io.github.chronosauros.contour.usb.sim.SimIo
import io.github.chronosauros.contour.usb.sim.SimKtMicro
import io.github.chronosauros.contour.usb.sim.SimMoondrop
import io.github.chronosauros.contour.usb.sim.SimWalkPlay

/**
 * The simulated DACs of the review builds (perf and debug; release and beta compile a stub of this object that makes none): `--es simulate <dac>` makes the app behave as if that DAC
 * were attached and connected, with no USB involved (see MainActivity and [DeviceController.simulate]). Each unit is a fake DAC speaking the real protocol, so the real sessions, the
 * real read and the real send run on it; its registers, slots and settings stay in memory for the process, so a read after a send shows what the send wrote, until the app is
 * force-stopped. Names: micro, max, trn, ka15, k13, melody, tinya, dawn, ds3, ds3-uac1, allegro, ad1pro (the Kiwi Ears AD1 Pro's record, while KtMicroCatalog.AD1PRO_TESTER; a fake KT unit with the Allegro Mini's registers), echo, ember, dusk, freedsp (the FreeDSP Mini tester entry on slot 7: it answers its three read frames, takes PEAK and shelf band writes with a commit and a save and the pre-gain with its own save into a RAM and a flash bank, and fails on any other frame), freedsp-bass (the same unit on slot 1, Bass Enhance), freedsp-odd (slot 7 with a LOW SHELF band, a band of unknown type code 9 and a PEAK at +15 dB), freedsp-loud (all PEAK, one at +15 dB), freedsp-shelf (slot 7 with a LOW SHELF 105 Hz +4.0 dB and a HIGH SHELF 8000 Hz -3.0 dB, pre-gain -4.0 dB), freedsp-drop (ignores band frame 0), freedsp-replug (replugs the freedsp unit: RAM back from flash).
 */
object DacSimulation {
    private val units = HashMap<String, NativePort>()

    /** The simulated DAC [name], or null for a name this build does not simulate. Opening it again gives the same DAC with what it holds now. */
    /** The simulated unit of an ADDED DAC [target] (the same fake DAC as its template speaks), keyed apart from the named ones; null when its template has no simulator. */
    fun openAdded(target: DeviceTarget): DacHandle? {
        val dac = synchronized(units) {
            units.getOrPut("added:${target.caps.name}") {
                when {
                    target.fiio != null -> SimFiio(target)
                    target.ktMicro != null -> SimKtMicro()
                    else -> SimWalkPlay(requireNotNull(target.walkplayProfile ?: return null), peakOnly = true)
                }
            }
        }
        return DacHandle(null, target, "simulated:added") { guard -> SimIo(target, dac, guard) }
    }

    private fun openFosi(dac: SimFosi): DacHandle {
        val m = dac.identity
        val target = requireNotNull(DeviceTarget.findRecordUnfiltered(m.vendorId, m.productId, m.productName))
        val key = "simulated:ds3:%04X:%04X".format(m.vendorId, m.productId)
        return DacHandle(null, target, key, reattach = { openFosi(dac) }) { guard -> SimIo(target, dac, guard) }
    }

    fun open(name: String): DacHandle? {
        if (name == "ds3" || name == "ds3-uac1") {
            val dac = synchronized(units) { units.getOrPut(name) { SimFosi(uac1 = name == "ds3-uac1") } }
            return openFosi(dac as SimFosi)
        }
        if (name == "freedsp-replug") { (synchronized(units) { units["freedsp"] } as? SimFreeDspMini)?.replug(); return open("freedsp") }
        val target = when (name) {
            "micro" -> DeviceTarget.MICRO
            "max" -> DeviceTarget.MAX
            "trn" -> DeviceTarget.TRN
            "ka15" -> DeviceTarget.KA15
            "k13" -> DeviceTarget.K13
            "melody" -> DeviceTarget.MELODY
            "tinya" -> DeviceTarget.TINY_A
            "dawn" -> DeviceTarget.DAWN_PRO_2
            "freedsp", "freedsp-bass", "freedsp-odd", "freedsp-loud", "freedsp-shelf", "freedsp-drop" -> DeviceTarget.FREEDSP_MINI
            "allegro" -> DeviceTarget.ALLEGRO_MINI
            "ad1pro" -> DeviceTarget.KIWI_EARS_AD1_PRO ?: return null
            "airlink", "airlink-newfw", "airlink-stuck" -> DeviceTarget.FIIO_AIR_LINK ?: return null
            "dusk" -> DeviceTarget.MOONDROP_DUSK
            "may" -> DeviceTarget.MOONDROP_MAY
            "echo" -> DeviceTarget.ECHO_A
            "ember" -> DeviceTarget.AFUL_EMBER_01
            else -> return null
        }
        val dac = synchronized(units) {
            units.getOrPut(name) {
                when {
                    // the Air Link on firmware 2.3.0 as the two readings of 09.12.2026 have it: on Pop, its user slots at 160-162 (slot 8 ignored), or ignoring every switch
                    name == "airlink-newfw" -> SimFiio(target, startSlot = 1, reachable = (0..6).toSet() + setOf(160, 161, 162))
                    name == "airlink-stuck" -> SimFiio(target, startSlot = 1, reachable = emptySet())
                    target.fiio != null -> SimFiio(target)
                    target.moondrop?.freedspMini == true -> SimFreeDspMini(slot = if (name == "freedsp-bass") 1 else 7, variant = name.removePrefix("freedsp-").takeIf { it in setOf("odd", "loud", "shelf", "drop") }.orEmpty())
                    target.moondrop != null -> SimMoondrop()
                    target.ktMicro != null -> SimKtMicro()
                    target.gen1 != null -> SimDusk(requireNotNull(target.gen1))
                    else -> SimWalkPlay(requireNotNull(target.walkplayProfile))
                }
            }
        }
        return DacHandle(null, target, "simulated:$name") { guard -> SimIo(target, dac, guard) }
    }
}
