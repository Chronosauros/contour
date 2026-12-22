package io.github.chronosauros.contour.device

internal fun guardRecordJson() = requireNotNull(GuardFixture::class.java.getResource("/example-v2.json")).readText()
