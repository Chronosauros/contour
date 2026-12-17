package io.github.chronosauros.contour.family.fiio

object FiioProbe {
    const val FIIO_SLOT = 0x16

    /**
     * FiiO frame GETs (`BB 0B seqHi seqLo cmd 00 CRC EE`), in this order: the commands of FiiO Control's own config for the Tiny A, Melody and
     * KA15 (FIIO-CONTROL-APP.md) plus the FWA enum ones. Never 0x00, 0x19 (save), 0x1A, 0x1B, 0x1C, 0x21 (reset to factory), 0x30 (names), 0x4F (clear pairing).
     */
    val FIIO_COMMANDS = listOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12,
        0x1D, 0x1E, 0x20, 0x22, 0x32, 0x33, 0x34,
    )

    val FIIO_FORBIDDEN = setOf(0x00, 0x19, 0x1A, 0x1B, 0x1C, 0x21, 0x30, 0x4F)

    /** Everything a FiiO probe sends, in order: the slot, the commands, the slot again. */
    val FIIO_SEQUENCE: List<Int> = listOf(FIIO_SLOT) + FIIO_COMMANDS + FIIO_SLOT

    /** The GET frame for [cmd] with the host sequence and CRC of the official web app; only a command of the allow-list. */
    fun fiioFrame(codec: FiioCodec, cmd: Int): FiioFrame {
        require(cmd == FIIO_SLOT || cmd in FIIO_COMMANDS) { "Not a probe command: 0x${cmd.toString(16)}" }
        require(cmd !in FIIO_FORBIDDEN)
        return codec.querySetting(cmd).also { require(it.effect == FiioEffect.READ_ONLY && it.bytes[0] == 0xBB) }
    }

    /** The pause between a FiiO config's probe GETs, or null when the FiiO frame layer is skipped for it (never less than its write gap). */
    fun fiioGapMs(config: FiioConfig): Int? = config.probeGapMs?.let { maxOf(it, config.writeGapMs) }
}
