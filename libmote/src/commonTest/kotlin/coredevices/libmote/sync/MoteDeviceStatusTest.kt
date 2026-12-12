package coredevices.libmote.sync

import com.russhwolf.settings.MapSettings
import coredevices.libmote.protocol.MoteDeviceInfo
import coredevices.libmote.protocol.MoteStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MoteDeviceStatusTest {
    private val info = MoteDeviceInfo(
        protoVersion = 1, maxDataPayload = 240, memoCount = 2,
        flashUsedBytes = 1_000, flashFreeBytes = 3_000, fwVersion = 0x000102,
    )
    private fun status(free: Long, pct: Int? = null) = MoteStatus(
        protoVersion = 1, recording = true, charging = false, batteryLow = false, flashFull = false,
        batteryMv = 3900, batteryPct = pct, memoCount = 5, flashFreeBytes = free, uptimeMs = 0, bootCount = 1,
    )

    @Test
    fun storageComesFromGetInfoThenStatus() {
        val s = MoteDeviceStatus("Mote-XIAO", 0).with(info, 1)
        assertEquals(1_000, s.flashUsedBytes)
        assertEquals(0.25f, s.flashUsedFraction)
        assertEquals("0.1.2", s.fwVersion)
        val later = s.with(status(free = 1_000), 2)
        assertEquals(3_000, later.flashUsedBytes)
        assertEquals(0.75f, later.flashUsedFraction)
        assertEquals(5, later.memoCount)
        assertEquals(2, later.asOfMs)
    }

    @Test
    fun storageUnknownWithoutGetInfo() {
        val s = MoteDeviceStatus("Mote-XIAO", 0).with(status(free = 1_000), 1)
        assertNull(s.flashUsedBytes)
        assertNull(s.flashUsedFraction)
        assertNull(s.batteryPct)
    }

    @Test
    fun storePersistsAndStartsOverForAnotherDevice() {
        val settings = MapSettings()
        MoteDeviceStatusStore(settings).update("Mote-XIAO", 1) { it.with(info, 1).copy(rssi = -60) }
        val reloaded = MoteDeviceStatusStore(settings)
        assertEquals(-60, reloaded.status.value?.rssi)
        assertEquals(4_000, reloaded.status.value?.flashTotalBytes)
        reloaded.update("Mote-B", 2) { it }
        assertEquals("Mote-B", reloaded.status.value?.device)
        assertNull(reloaded.status.value?.rssi)
    }

    @Test
    fun batteryPercentIsEstimatedFromVoltageWithoutAFuelGauge() {
        assertEquals(100, estimateLipoPct(4250))
        assertEquals(65, estimateLipoPct(3900))
        assertEquals(57, estimateLipoPct(3850))
        assertEquals(0, estimateLipoPct(3200))
        val s = MoteDeviceStatus("Mote", 0, batteryMv = 3800)
        assertEquals(50, s.batteryPctOrEstimate)
        assertEquals(true, s.batteryPctEstimated)
        assertNull(s.copy(charging = true).batteryPctOrEstimate)
        val gauged = s.copy(batteryPct = 42)
        assertEquals(42, gauged.batteryPctOrEstimate)
        assertEquals(false, gauged.batteryPctEstimated)
    }
}
