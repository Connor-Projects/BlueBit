package bluebit.fitbit.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Inspire3GattSpecTest {

    private val listedShortPrefixes = listOf(
        "ABBAFD01", "ABBAFD02", "ABBAFD03",
        "AC2F0145", "AC2F2745",
        "4EEE1C01", "4EEE1C02", "4EEE1C03", "4EEE1C04", "4EEE1C05", "4EEE1C06", "4EEE1C07",
    )

    @Test
    fun `all listed short prefixes are recognised`() {
        assertEquals(listedShortPrefixes, Inspire3GattSpec.SHORT_PREFIXES)
        for (prefix in listedShortPrefixes) {
            assertTrue(Inspire3GattSpec.SHORT_PREFIXES.any { it.equals(prefix, ignoreCase = true) }, prefix)
        }
    }

    @Test
    fun `full UUIDs preserve evidenced bases`() {
        assertTrue(Inspire3GattSpec.ABBAFD01.endsWith("-E56A-484C-B832-8B17CF6CBFE8"))
        assertTrue(Inspire3GattSpec.AC2F0145.endsWith("-8182-4BE5-91E0-2992E6B40EBB"))
        assertTrue(Inspire3GattSpec.AC2F2745.endsWith("-8182-4BE5-91E0-2992E6B40EBB"))
        for (uuid in Inspire3GattSpec.FULL_UUIDS.filter { it.startsWith("4EEE") }) {
            assertTrue(uuid.endsWith("-4133-479B-8663-02C84BDC14BE"), uuid)
        }
        assertEquals(12, Inspire3GattSpec.FULL_UUIDS.size)
    }

    @Test
    fun `AC2F2745 is recognised under the evidenced AC2F0045 base`() {
        assertEquals("AC2F2745-8182-4BE5-91E0-2992E6B40EBB", Inspire3GattSpec.AC2F2745)
        assertTrue(Inspire3GattSpec.FULL_UUIDS.contains(Inspire3GattSpec.AC2F2745))
        assertTrue(Inspire3GattSpec.SHORT_PREFIXES.contains("AC2F2745"))
    }
}
