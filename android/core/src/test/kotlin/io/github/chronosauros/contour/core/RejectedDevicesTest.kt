package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.native.AddableDacs
import io.github.chronosauros.contour.core.native.InferredAddableDacs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RejectedDevicesTest {
    @Test fun precedenceAndExactName() {
        val list = RejectedDevices("""[
            {"usb":"3302:4362","name":null,"reason":"pair","issues":[1]},
            {"usb":"3302:4362","name":"Other","reason":"exact","issues":[2,3]},
            {"usb":"31B2:0111","name":null,"reason":"alias","issues":[4]},
            {"usb":"2972:0101","name":null,"reason":"alternate","issues":[5]}
        ]""")
        val added = listOf(AddedDac(AddedDac.Kind.WALKPLAY_SCHEME15, 0x3302, 0x4362, "Other", 8))
        assertNull(list.find(0x3302, 0x4362, "Truthear KEYX", added))
        assertNull(list.find(0x31B2, 0x0111, "Kiwi Ears Allegro Mini", added))
        assertNull(list.find(0x2972, 0x0101, "JadeAudio JA11", added))
        assertNull(list.find(0x3302, 0x4362, "Other", added))
        assertEquals(2, list.find(0x3302, 0x4362, "Other", emptyList())?.issue)
        assertEquals(1, list.find(0x3302, 0x4362, "other", added)?.issue)
        assertNull(list.find(0x3302, 0x4363, "Other", added))
    }

    @Test fun noRejectedIdentityIsSupportedOrAddable() {
        val file = File(requireNotNull(System.getProperty("contour.repoRoot")), "docs/shared/rejected-devices.json")
        val list = RejectedDevices(file.readText())
        val pids = AddableDacs.SCHEME_11 + AddableDacs.SCHEME_15 + AddableDacs.SCHEME_16 + AddableDacs.SCHEME_18 +
            InferredAddableDacs.SCHEME_11 + InferredAddableDacs.SCHEME_16 + InferredAddableDacs.SCHEME_18
        for (e in list.entries) {
            assertTrue(GeneratedDevices.USB_IDS.none { row ->
                row.vendorId == e.vid && row.productId == e.pid && (e.name == null || row.matches(e.vid, e.pid, e.name))
            }, e.toString())
            assertFalse(e.vid == 0x3302 && e.pid in pids, e.toString())
        }
    }
}
