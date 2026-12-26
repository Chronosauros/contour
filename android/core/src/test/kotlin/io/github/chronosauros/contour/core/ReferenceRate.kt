package io.github.chronosauros.contour.core

// Tests that speak for a DAC by its shelf form alone mean the response at [Dsp.FS], what a record without `curveRateHz` says.
// Production code has no such shorthand: there every call takes the DAC's own [DacDsp].

internal fun Dsp.responseDb(bands: List<Band>, form: ShelfForm, grid: Dsp.FreqGrid = Dsp.DISPLAY_GRID) = responseDb(bands, DacDsp(form), grid)

internal fun Dsp.bandDb(band: Band, form: ShelfForm, grid: Dsp.FreqGrid = Dsp.DISPLAY_GRID) = bandDb(band, DacDsp(form), grid)

internal fun Preamp.auto(bands: List<Band>, form: ShelfForm) = auto(bands, DacDsp(form))

internal fun Profile.effectivePreampDb(form: ShelfForm) = effectivePreampDb(DacDsp(form))

internal fun EqSimplify.curveError(original: List<Band>, simplified: List<Band>, form: ShelfForm) = curveError(original, simplified, DacDsp(form))

internal fun EqSimplify.simplify(bands: List<Band>, maxBands: Int, caps: DeviceCapabilities, form: ShelfForm) = simplify(bands, maxBands, caps, DacDsp(form))

internal fun DeviceFit.simplification(original: Profile, onDac: Profile, form: ShelfForm) = simplification(original, onDac, DacDsp(form))

internal fun ApoText.formatProfile(p: Profile, form: ShelfForm) = formatProfile(p, DacDsp(form))

internal fun ApoText.fileText(p: Profile, form: ShelfForm) = fileText(p, DacDsp(form))
