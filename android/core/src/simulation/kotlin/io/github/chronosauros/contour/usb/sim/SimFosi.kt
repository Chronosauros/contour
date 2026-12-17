package io.github.chronosauros.contour.usb.sim

import io.github.chronosauros.contour.core.Discovery
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.family.fosi.FosiBoundDevice
import io.github.chronosauros.contour.family.fosi.FosiCodec
import io.github.chronosauros.contour.core.native.NativeHidReports
import io.github.chronosauros.contour.core.native.NativePort
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Review builds, `--es simulate ds3`. The user slots and settings start as in the read of 11.12.2026 (bench/fosi-ds3-read-20261211.log).
 * Factory replies from DacLab run 2026-12-12-fosi-audio-ds3-60-mac-preset-curves (read only, firmware 1.6.10, UAC 2.0).
 * A USB mode write changes the identity returned on the next open. Each mode keeps its own user slots. The active slot and EQ switch are shared.
 */
class SimFosi(private val rateHz: Int = 44100, uac1: Boolean = false) : NativePort {
    private val model = Discovery.catalog.bind("fosi-audio-ds3", ReleaseChannel.REVIEW) as FosiBoundDevice
    private val alternate = model.record.transports.single().altIds.single().let {
        model.forUsb(it.vid, it.pid, it.productName)
    }
    val endpoint get() = identity.usb
    override val deviceKey = "simulated:${model.usb.productName}"
    override fun guard() {}
    override fun pause(ms: Long) {}
    override fun payloadSize(id: Int, kind: NativeHidReports.Kind): Int {
        require(id == FosiCodec.REPORT_ID)
        return FosiCodec.PAYLOAD_BYTES
    }

    private var active = 0
    private var eq = 0
    private var usb = if (uac1) 1 else 0
    val identity get() = if (usb == 1) alternate else model
    private var volume = 30
    private var gain = 0
    private var filter = 0
    private var upsampling = 0
    private var led = 1
    private var game = 0
    private var mailbox = ByteArray(FosiCodec.PAYLOAD_BYTES)

    // Each preset starts with its 8B reply followed by eight 8E replies. Only trailing zero padding is implicit.
    private val presets = arrayOf(
        arrayOf( // JAZZ
            "778b00faffffff4a415a5a000000000000000000000000",
            "778e0000020000fa428fc2353f0000004200000000",
            "778e00010200007a438fc2353f0000804200008040",
            "778e0002020000fa438fc2353f0000803f00008040",
            "778e00030200007a448fc2353f0000803f00008040",
            "778e0004020000fa448fc2353f0000803f00000000",
            "778e00050200007a458fc2353f0000803f00000040",
            "778e0006020000fa458fc2353f0000803f00004040",
            "778e00070200007a468fc2353f0000803f00008040",
        ),
        arrayOf( // POP
            "778b01fdffffff504f5000000000000000000000000000",
            "778e010002000000428fc2353f0000004200004040",
            "778e010102000080428fc2353f000080420000803f",
            "778e01020200007a438fc2353f0000803f0000c0bf",
            "778e0103020000fa438fc2353f0000803f000060c0",
            "778e01040200007a448fc2353f0000803f00006040",
            "778e0105020000fa448fc2353f0000803f0000c03f",
            "778e0106020000fa458fc2353f0000803f0000803f",
            "778e01070200007a468fc2353f0000803f00000040",
        ),
        arrayOf( // ROCK
            "778b02fbffffff524f434b000000000000000000000000",
            "778e020002000000428fc2353f000000420000c03f",
            "778e0201020000fa428fc2353f0000804200000040",
            "778e02020200007a438fc2353f0000803f00008040",
            "778e0203020000fa438fc2353f0000803f0000c0bf",
            "778e02040200007a448fc2353f0000803f0000c03f",
            "778e02050200007a458fc2353f0000803f00000000",
            "778e0206020000fa458fc2353f0000803f00008040",
            "778e02070200007a468fc2353f0000803f00008040",
        ),
        arrayOf( // CLASIC
            "778b03f5ffffff434c4153494300000000000000000000",
            "778e030002000000428fc2353f0000803f00000000",
            "778e030102000080428fc2353f0000803f0000e040",
            "778e0302020000fa428fc2353f0000803f0000e040",
            "778e03030200007a438fc2353f0000803f00008040",
            "778e0304020000fa438fc2353f0000803f00000000",
            "778e03050200007a458fc2353f0000803f00000000",
            "778e0306020000fa458fc2353f0000803f00000040",
            "778e03070200007a468fc2353f0000803f000000c0",
        ),
        arrayOf( // R&B
            "778b04f6ffffff52264200000000000000000000000000",
            "778e040002000000428fc2353f0000803f33337340",
            "778e040102000080428fc2353f0000803f9a99c940",
            "778e0402020000fa428fc2353f0000803f9a999940",
            "778e0403020000fa438fc2353f0000803f9a99d93f",
            "778e04040200007a448fc2353f0000803fcdcc4c40",
            "778e0405020000fa448fc2353f0000803f66669640",
            "778e04060200007a458fc2353f0000803f9a998940",
            "778e0407020000fa458fc2353f0000803fcdcc4c40",
        ),
        arrayOf( // 3A Game
            "778b050000000033412047616d65000000000000000000",
            "778e050009000080429a99993f000054420000c040",
            "778e0501020000fa42000090400000d84100008040",
            "778e05020200007a433d0ad7400000144200000040",
            "778e05030200007a44ec51383f0080ad44000060c0",
            "778e0504020000fa440000204000004844000080bf",
            "778e05050200007a450000c03f00a0264500000040",
            "778e05060a0000fa453333933f0060d94500002041",
            "778e05070200007a466666e63e00e30a4700001041",
        ),
        arrayOf( // FPS
            "778b060000000046505300000000000000000000000000",
            "778e060002000000423333333f00003442000000c0",
            "778e0601020000fa428fc2353f00003043000080bf",
            "778e0602020000fa438fc2353f00c030440000803f",
            "778e06030200007a448fc2353f00c0b04400004040",
            "778e0604020000fa440000803f0000fa4400000000",
            "778e06050200007a458fc2353f0008b04500008040",
            "778e0606020000fa458fc2353f000c304600000040",
            "778e06070200007a468fc2353f000eb046000000c0",
        ),
    ).map { slot -> slot.map { it.hexToByteArray().copyOf(FosiCodec.PAYLOAD_BYTES) } }

    private val frequencies = intArrayOf(32, 64, 125, 250, 500, 1000, 2000, 4000)
    private val slots = Array(2) {
        Array(model.slotsTotal) { slot ->
            presets.getOrNull(slot)?.first() ?: FosiCodec.payload(FosiCodec.CMD_SLOT_INFO, slot).also { p ->
                val name = when (slot) {
                    7 -> "user 1"
                    8 -> "user 2"
                    else -> "user3"
                }
                name.encodeToByteArray().copyInto(p, 7)
            }
        }
    }
    private val bands = Array(2) { mode ->
        val count = if (mode == 1) alternate.bandCount else model.bandCount
        Array(model.slotsTotal) { slot ->
            presets.getOrNull(slot)?.drop(1)?.toTypedArray() ?: Array(count) { i ->
                val peak = i in frequencies.indices
                FosiCodec.payload(FosiCodec.CMD_BAND_READ, slot, i, if (peak) 2 else 0).also { p ->
                    ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN).apply {
                        putFloat(5, if (peak) frequencies[i].toFloat() else 1000f)
                        putFloat(9, if (peak) 0.71f else 0.707f)
                        putFloat(13, if (i == 7) 1414f else 1f)
                    }
                }
            }
        }
    }

    // A mode change can drop the USB connection before the host gets to ask for its reply.
    override fun send(id: Int, kind: NativeHidReports.Kind, payload: ByteArray) {
        require(kind == NativeHidReports.Kind.OUTPUT && id == FosiCodec.REPORT_ID)
        require(payload.size == FosiCodec.PAYLOAD_BYTES && payload[0].toInt() == FosiCodec.MAGIC)
        mailbox = answer(payload)
    }

    override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
        val previous = mailbox
        send(id, NativeHidReports.Kind.OUTPUT, payload)
        // The first GET_REPORT still sees the preceding answer. Like HidTransport, poll again if the session rejects it.
        if (matches(previous)) return previous.copyOf()
        if (!matches(mailbox)) throw IOException("Native request timed out or returned invalid state")
        return mailbox.copyOf()
    }

    private fun answer(p: ByteArray): ByteArray {
        val cmd = p[1].toInt() and 255
        val arg = p[2].toInt() and 255
        val index = p[3].toInt() and 255
        fun reply(vararg bytes: Int) = FosiCodec.payload(cmd, *bytes)
        return when (cmd) {
            FosiCodec.CMD_FIRMWARE -> reply(1, 6, 10)
            FosiCodec.CMD_LAYOUT -> reply(model.slotsTotal, model.slotsPredefined)
            FosiCodec.CMD_SLOT_INFO -> slots[usb][if (arg == FosiCodec.ACTIVE_SLOT) active else arg]
            FosiCodec.CMD_BAND_READ -> { require(index < identity.bandCount); bands[usb][arg][index] }
            FosiCodec.CMD_SWITCH_READ -> reply(eq, active)
            FosiCodec.CMD_USB_MODE -> reply(usb).also { "UAC${2 - usb}.0".encodeToByteArray().copyInto(it, 3) }
            FosiCodec.CMD_VOLUME -> reply(volume)
            FosiCodec.CMD_GAIN -> reply(gain)
            FosiCodec.CMD_FILTER_READ -> reply(filter)
            FosiCodec.CMD_UPSAMPLING -> reply(upsampling)
            FosiCodec.CMD_LED_READ -> reply(0, led)
            FosiCodec.CMD_LED_COLOUR -> reply(0, 255, if (usb == 1) 255 else 0, 0, led)
            FosiCodec.CMD_FORMAT -> reply().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(2, rateHz) } // PCM
            FosiCodec.CMD_GAME -> reply(game).also { require(usb == 1) }
            FosiCodec.CMD_BAND_WRITE -> {
                require(arg in model.userSlots)
                bands[usb][arg][index] = p.copyOf().also { it[1] = FosiCodec.CMD_BAND_READ.toByte() }
                p.copyOf()
            }
            FosiCodec.CMD_SLOT_WRITE -> {
                require(arg in model.userSlots)
                slots[usb][arg] = p.copyOf().also { it[1] = FosiCodec.CMD_SLOT_INFO.toByte() }
                p.copyOf()
            }
            FosiCodec.CMD_SELECT -> reply(0).also { require(arg in slots[usb].indices); active = arg }
            FosiCodec.CMD_SWITCH_WRITE -> reply(0, arg).also { eq = arg }
            FosiCodec.CMD_VOLUME_WRITE -> reply(arg).also { volume = arg }
            FosiCodec.CMD_GAIN_WRITE -> reply(arg).also { gain = arg }
            FosiCodec.CMD_FILTER_WRITE -> reply(arg).also { filter = arg }
            FosiCodec.CMD_LED_WRITE -> reply(0, index).also { led = index }
            FosiCodec.CMD_UPSAMPLING_WRITE -> reply(arg).also { upsampling = arg }
            FosiCodec.CMD_USB_MODE_WRITE -> reply(arg).also { usb = arg }
            FosiCodec.CMD_GAME_WRITE -> reply(arg).also { require(usb == 1); game = arg }
            else -> error("Unknown DS3 command $cmd")
        }
    }
}
