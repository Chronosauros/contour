package io.github.chronosauros.contour.family.fiio

/**
 * What a DAC Settings write may be, decided before any frame exists. [FiioCodec.setSetting] is the only place that builds a settings SET and
 * it asks [check] first, so a refused command cannot be turned into bytes at all (there is no second builder).
 *
 * Refused, with an [IllegalArgumentException] that says why:
 *  - a setting that has no write command, or whose command is not in the connected model's own list (a reply is not capability, and neither
 *    is a write: Melody's list has no screen items, the KA15's no gain);
 *  - USB AUDIO (0x20): switching UAC re-enumerates the DAC, so a read-back cannot close the loop; it stays read-only, except on a model whose
 *    record says the row re-enumerates (`reconnectsAfterWrite`) and lists the other mode's USB identity (`usb.altIds`, checked by the generator):
 *    the FiiO KA15 comes back as 2972:0103 in UAC 1.0 and 2972:0104 in UAC 2.0, and the value counts after a read once it is back;
 *  - anything on the never-send list ([FiioProbe.FIIO_FORBIDDEN]: 0x00, 0x19-0x1C, 0x21, 0x30, 0x4F). The K13 R2R has no settings list (its
 *    commands are another protocol), so every setting is refused for it by the first rule.
 * and a value outside the setting's options or range.
 */
object DacWrite {
    /** Commands that are never sent, whatever a list says. */
    val NEVER_SEND: Set<Int> = FiioProbe.FIIO_FORBIDDEN

    /** Settings that are read-only on purpose: USB AUDIO, unless the model's row re-enumerates under a known identity ([DacSetting.reconnectsAfterWrite]). */
    val READ_ONLY: Set<Int> = setOf(0x20)

    /** [s] (with [cmd]) is read-only on purpose: a [READ_ONLY] command on a row that does not come back under a known identity. */
    fun readOnly(s: DacSetting, cmd: Int?): Boolean = cmd != null && cmd in READ_ONLY && !s.reconnectsAfterWrite

    /** The command of [s] on [config], or the reason it may not be written; the value is not looked at. */
    fun checkSetting(config: FiioConfig, s: DacSetting): Int {
        val cmd = requireNotNull(s.writeCommand) { "${s.label} has no write command" }
        require(cmd in 0..255) { "${s.label}: bad command $cmd" }
        require(cmd !in NEVER_SEND) { "0x${cmd.toString(16).padStart(2, '0')} is on the never-send list" }
        val own = requireNotNull(config.settings.firstOrNull { it.id == s.id && it.writeCommand == cmd }) { "${s.label} (0x${cmd.toString(16).padStart(2, '0')}) is not in the ${config.productName} list" }
        // the model's own row decides (the record's settings placement), not a row handed in from elsewhere
        require(!readOnly(own, cmd)) { "${s.label} (0x${cmd.toString(16).padStart(2, '0')}) is read-only: switching it re-enumerates the DAC" }
        return cmd
    }

    /** The highest value a LEVEL accepts at all (the volume has two tops, by VOLUME STEPS; the caller narrows it by what the DAC is set to). */
    fun hardMax(s: DacSetting): Int = maxOf(s.max, s.maxRule?.maxima?.maxOrNull() ?: s.max)

    /** [v] must be an option of a TOGGLE or CHOICE, inside min..max of a LEVEL, inside -max..max of a BALANCE. */
    fun checkValue(s: DacSetting, v: Int) {
        when (s.kind) {
            SettingKind.TOGGLE, SettingKind.CHOICE -> require(v in s.options.indices) { "${s.label}: $v is not an option (0..${s.options.lastIndex})" }
            SettingKind.LEVEL -> require(v in s.min..hardMax(s) && (v - s.min) % s.step == 0) { "${s.label}: $v is outside ${s.min}..${hardMax(s)}" }
            SettingKind.BALANCE -> require(v in -s.max..s.max) { "${s.label}: $v is outside -${s.max}..${s.max}" }
        }
    }

    /** The command of [s] for [v] on [config]: [checkSetting] and [checkValue] in one. */
    fun check(config: FiioConfig, s: DacSetting, v: Int): Int = checkSetting(config, s).also { checkValue(s, v) }

    /**
     * The data bytes: one byte, the option (counted from [DacSetting.wireBase]) or the level; the balance is two, (left attenuation, right attenuation) as the
     * decoder reads them. KA17 has the opposite byte order. Centre is always `00 00`.
     */
    fun payload(s: DacSetting, v: Int): List<Int> = when (s.kind) {
        SettingKind.BALANCE -> {
            val first = if (s.rightChannelFirst) -v else v
            listOf(maxOf(first, 0), maxOf(-first, 0))
        }
        else -> listOf(v + s.wireBase)
    }
}
