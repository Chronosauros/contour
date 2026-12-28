package io.github.chronosauros.contour.session

import kotlin.test.*
import io.github.chronosauros.contour.family.fosi.FosiTestLink
import kotlinx.coroutines.test.*

/** The capability behind "set UAC version to UAC 2.0": only a read-only UAC 1.0 identity names the vendor app. */
class Uac2NoticeTest {
    @Test fun onlyAReadOnlyUac1IdentityNamesTheAppThatLeavesIt() = runTest {
        for (id in listOf("fiio-ja11", "fiio-jiezi", "snowsky-melody", "fiio-ka15", "fosi-audio-ds3")) {
            for (alternate in listOf(false, true)) {
                val f = HubFixture(this)
                val link = if (id == "fosi-audio-ds3") FosiTestLink(if (alternate) 1 else 0) else f.fiio(id)
                f.attach(f.usb(id, alternate = alternate), link)
                val caps = assertNotNull(f.hub.uiState.value.capabilities, "$id $alternate")
                val expected = alternate && id in setOf("fiio-ja11", "fiio-jiezi", "snowsky-melody")
                assertEquals("FiiO Control".takeIf { expected }, caps.uac2Control, "$id alternate $alternate")
                if (expected) assertTrue(caps.readOnly && !caps.canWrite && !caps.canSelect, id)
            }
        }
    }
}
