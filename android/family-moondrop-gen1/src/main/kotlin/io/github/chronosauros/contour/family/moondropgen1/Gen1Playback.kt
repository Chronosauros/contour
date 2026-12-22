package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.DeviceRecord
import io.github.chronosauros.contour.device.PlaybackEq
import kotlin.math.abs
import kotlinx.serialization.json.*

/** The record carries published PEAK triples [Hz, dB, Q]. GET always returns Custom. */
internal fun publishedPresets(record: DeviceRecord): Map<Int, List<Band>> {
    val table = record.driver["presetBands"]?.jsonObject ?: return emptyMap()
    return table.entries.associate { (index, rows) ->
        val bands = rows.jsonArray.mapIndexed { i, row ->
            val values = row.jsonArray
            require(values.size == 3)
            val (hz, gain, q) = values.map { it.jsonPrimitive.double }
            require(hz.isFinite() && hz > 0 && gain.isFinite() && q.isFinite() && q > 0)
            Band("dac$i", FilterType.PEAK, hz, gain, q)
        }
        require(bands.isNotEmpty())
        index.toInt() to bands
    }
}

/** Preserve every raw label. Only the editor omits an exact trailing run of factory fillers. */
internal fun Gen1BoundDevice.playback(read: Gen1Codec.Snapshot, custom: List<Band>): PlaybackEq? {
    if (!read.onCustom) return presets[read.activeIndex]?.let { PlaybackEq(it, 0.0) }
    if (custom.size != bandCount) return null
    val last = read.bands.indexOfLast { it.meta != Gen1Codec.meta(Gen1Codec.neutralBand(this, it.index - 1)) }
    return PlaybackEq(custom.take(maxOf(1, last + 1)), 0.0)
}

/** The cable exposes integer Hz, Q x 256, type and whole dB, never the coefficient words. */
internal fun Gen1BoundDevice.matchesCustom(active: List<Band>, read: List<Band>): Boolean {
    if (read.size != bandCount || active.size > bandCount) return false
    for (i in read.indices) {
        val band = active.getOrNull(i) ?: Gen1Codec.neutralBand(this, i)
        if (band.type !in types || Gen1Codec.meta(band) != Gen1Codec.meta(read[i])) return false
    }
    return Gen1Codec.issues(this, active).isEmpty()
}

/** Firmware tables describe audible filters, independent of order and neutral padding. */
internal fun matchesPreset(table: List<Band>, active: List<Band>): Boolean {
    val order = compareBy<Band>({ it.freqHz }, { it.gainDb }, { it.q })
    val audible = active.filter { it.type.isPass || it.gainDb != 0.0 }
    return table.size == audible.size && table.sortedWith(order).zip(audible.sortedWith(order)).all { (t, b) ->
        t.type == b.type && abs(t.freqHz - b.freqHz) <= 0.5 &&
            abs(t.gainDb - b.gainDb) <= 0.01 && abs(t.q - b.q) <= 0.01
    }
}
