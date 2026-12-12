package coredevices.libmote.sync

import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MotePairingTest {
    private fun pairing(settings: MapSettings) = MotePairing(settings, scanAdvertisements = { emptyFlow() })

    @Test
    fun startsUnpaired() {
        val p = pairing(MapSettings())
        assertNull(p.paired.value)
        assertFalse(p.isPaired("anything"))
    }

    @Test
    fun pairPersistsAcrossInstances() {
        val settings = MapSettings()
        pairing(settings).pair(NearbyMote("AA-BB", "Mote-XIAO", -50))
        val again = pairing(settings)
        assertEquals("AA-BB", again.paired.value?.identifier)
        assertEquals("Mote-XIAO", again.paired.value?.name)
        assertTrue(again.isPaired("AA-BB"))
        assertFalse(again.isPaired("CC-DD"))
    }

    @Test
    fun forgetClears() {
        val settings = MapSettings()
        val p = pairing(settings)
        p.pair(NearbyMote("AA-BB", "Mote-XIAO", -50))
        p.forget()
        assertNull(p.paired.value)
        assertNull(pairing(settings).paired.value)
    }

    @Test
    fun repairReplacesDevice() {
        val p = pairing(MapSettings())
        p.pair(NearbyMote("AA-BB", "Mote-XIAO", -50))
        p.pair(NearbyMote("CC-DD", "Mote-2", -40))
        assertTrue(p.isPaired("CC-DD"))
        assertFalse(p.isPaired("AA-BB"))
    }
}
