package io.github.chronosauros.contour.device

data class ValidationReport(
    val recordId: String,
    val errors: List<String>,
    val unverifiedFields: List<String>,
) {
    val isValid: Boolean get() = errors.isEmpty()
}

object RecordV2Validator {
    fun validate(record: DeviceRecord): ValidationReport {
        val errors = mutableListOf<String>()
        val unverified = mutableListOf<String>()
        val stable = record.stage == Stage.STABLE || record.transports.any { it.stage == Stage.STABLE }

        if (record.schemaVersion != 2) errors += "schemaVersion must be 2"
        if (record.id.isBlank()) errors += "id is required"
        if (record.name.isBlank()) errors += "name is required"
        if (record.vendor.isBlank()) errors += "vendor is required"
        if (!isDate(record.addedAt)) errors += "addedAt must be a valid YYYY-MM-DD date"
        if (record.transports.isEmpty()) errors += "transports must contain at least one entry"
        if (stable && record.tested.hardwareProofs.none { it.isNotBlank() }) {
            errors += "tested.hardwareProofs requires hardware evidence for a stable record or transport"
        }

        fun checkLimit(path: String, limit: SourcedLimit<*>?) {
            if (limit == null) return
            if (limit.evidence.isBlank()) errors += "$path.evidence is required"
            if (limit.origin == LimitOrigin.UNVERIFIED_TEMPLATE) {
                unverified += path
                if (stable && path.startsWith("peq.stored.") && path.removePrefix("peq.") !in record.peq.unknown) {
                    errors += "$path requires an entry in peq.unknown"
                }
            }
            when (val value = limit.value) {
                is RangeBounds -> {
                    if (!value.min.isFinite() || !value.max.isFinite() || value.step?.isFinite() == false) {
                        errors += "$path.value must have finite bounds and step"
                    } else if (value.min > value.max) {
                        errors += "$path.value.min must be <= max"
                    }
                }
                is Double -> if (!value.isFinite()) errors += "$path.value must be finite"
            }
        }

        fun checkBounds(path: String, bounds: PeqBounds) {
            checkLimit("$path.bands", bounds.bands)
            checkLimit("$path.freqHz", bounds.freqHz)
            checkLimit("$path.gainDb", bounds.gainDb)
            checkLimit("$path.q", bounds.q)
            checkLimit("$path.types", bounds.types)
            checkLimit("$path.shelfGainDb", bounds.shelfGainDb)
            checkLimit("$path.shelfQ", bounds.shelfQ)
            checkLimit("$path.preamp", bounds.preamp)
            checkLimit("$path.preampWholeDb", bounds.preampWholeDb)
        }

        with(record.peq) {
            vendorSpec?.let { checkBounds("peq.vendorSpec", it) }
            checkBounds("peq.stored", stored)
            checkLimit("peq.acoustic.dspExecution", acoustic.dspExecution)
            checkLimit("peq.acoustic.qScale", acoustic.qScale)
            checkLimit("peq.acoustic.shelfForm", acoustic.shelfForm)
            checkLimit("peq.acoustic.designRateHz", acoustic.designRateHz)
            checkLimit("peq.acoustic.curveRateHz", acoustic.curveRateHz)
            checkLimit("peq.acoustic.preampInFront", acoustic.preampInFront)
            if (acoustic.preampInFront?.value?.let { it in 0.0..1.0 } == false) errors += "peq.acoustic.preampInFront.value must be between 0 and 1"
            checkLimit("peq.acoustic.ownCut", acoustic.ownCut)
            if (acoustic.ownCut?.value?.let { it.db > 0 && it.aboveDb >= 0.0 && it.aboveDb.isFinite() } == false)
                errors += "peq.acoustic.ownCut.value needs db above 0 and aboveDb of 0 or more"
            // Below 44 100 Hz no phone plays, and the graph's 20 kHz would pass Nyquist.
            if ((acoustic.curveRateHz?.value ?: 44_100.0) < 44_100.0) errors += "peq.acoustic.curveRateHz.value must be at least 44100"
            checkLimit("peq.acoustic.blockTransform", acoustic.blockTransform)
            if (acoustic.blockTransform?.value?.let { it.window == "hann-hamming" && it.size >= 64 && it.size and (it.size - 1) == 0 } == false)
                errors += "peq.acoustic.blockTransform.value needs a power of two of 64 or more and a hann window"
            checkLimit("peq.wireEncoding.wrapQ30", wireEncoding.wrapQ30)
            checkLimit("peq.wireEncoding.shelfQScale", wireEncoding.shelfQScale)
            checkLimit("peq.wireEncoding.shelfGainScale", wireEncoding.shelfGainScale)
            checkLimit("peq.wireEncoding.qShelfFallback", wireEncoding.qShelfFallback)
            checkLimit("peq.wireEncoding.qHighShelfFallback", wireEncoding.qHighShelfFallback)
            checkLimit("peq.wireEncoding.preampScale", wireEncoding.preampScale)
            checkLimit("peq.wireEncoding.preampRegisterMax", wireEncoding.preampRegisterMax)
        }
        record.settings.forEachIndexed { index, setting ->
            checkLimit("settings[$index].storedWritable", setting.storedWritable)
        }

        with(record.ab) {
            if (ramWrite == RamWriteStatus.PROVEN && evidence.isNullOrBlank()) {
                errors += "ab.evidence is required for proven RAM writes"
            }
            if (mode == AbMode.RAM && ramWrite != RamWriteStatus.PROVEN) {
                errors += "ab.mode ram requires ab.ramWrite proven"
            }
            if (mode == AbMode.RAM && latch == null) {
                errors += "ab.latch is required for mode ram"
            }
        }
        with(record.slots) {
            if (user.any { it in stock }) errors += "slots.user overlaps slots.stock"
            if (user.any { it in bypass }) errors += "slots.user overlaps slots.bypass"
            if (stock.any { it in bypass }) errors += "slots.stock overlaps slots.bypass"
        }
        return ValidationReport(record.id, errors, unverified)
    }

    private val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    private fun isDate(date: String): Boolean {
        if (!datePattern.matches(date)) return false
        val year = date.substring(0, 4).toInt()
        val days = when (date.substring(5, 7).toInt()) {
            2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            4, 6, 9, 11 -> 30
            1, 3, 5, 7, 8, 10, 12 -> 31
            else -> return false
        }
        return date.substring(8).toInt() in 1..days
    }
}
