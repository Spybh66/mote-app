package coredevices.libmote.sync

import co.touchlab.kermit.Logger
import com.russhwolf.settings.Settings
import coredevices.libmote.protocol.MoteDeviceInfo
import coredevices.libmote.protocol.MoteStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Last-known state of a Mote, from its Status characteristic and GET_INFO (`docs/mote/gatt.md` §4, §6). */
@Serializable
data class MoteDeviceStatus(
    val device: String,
    /** When any of these values was last read from the device. */
    val asOfMs: Long,
    val rssi: Int? = null,
    val fwVersion: String? = null,
    /** null when the device has no fuel gauge. */
    val batteryPct: Int? = null,
    val batteryMv: Int? = null,
    val charging: Boolean = false,
    val batteryLow: Boolean = false,
    val recording: Boolean = false,
    val flashFull: Boolean = false,
    val memoCount: Int? = null,
    val flashTotalBytes: Long? = null,
    val flashFreeBytes: Long? = null,
    val lastSyncMs: Long? = null,
) {
    val asOf: Instant get() = Instant.fromEpochMilliseconds(asOfMs)
    val lastSync: Instant? get() = lastSyncMs?.let { Instant.fromEpochMilliseconds(it) }

    /**
     * Battery percentage: the device's own if it has a fuel gauge, else an estimate from the cell voltage (single-cell
     * LiPo at rest), null while charging (the voltage then reads high) or when unknown.
     */
    val batteryPctOrEstimate: Int?
        get() = batteryPct ?: batteryMv?.takeUnless { charging }?.let { estimateLipoPct(it) }

    /** True when [batteryPctOrEstimate] is an estimate from the voltage rather than the device's own figure. */
    val batteryPctEstimated: Boolean get() = batteryPct == null

    val flashUsedBytes: Long?
        get() = if (flashTotalBytes != null && flashFreeBytes != null) flashTotalBytes - flashFreeBytes else null

    /** Share of flash in use, 0..1. */
    val flashUsedFraction: Float?
        get() = flashUsedBytes?.let { used -> flashTotalBytes?.takeIf { it > 0 }?.let { used.toFloat() / it } }

    fun with(info: MoteDeviceInfo, nowMs: Long) = copy(
        asOfMs = nowMs,
        fwVersion = info.fwVersionString,
        memoCount = info.memoCount,
        flashTotalBytes = info.flashUsedBytes + info.flashFreeBytes,
        flashFreeBytes = info.flashFreeBytes,
    )

    fun with(status: MoteStatus, nowMs: Long) = copy(
        asOfMs = nowMs,
        batteryPct = status.batteryPct,
        batteryMv = status.batteryMv,
        charging = status.charging,
        batteryLow = status.batteryLow,
        recording = status.recording,
        flashFull = status.flashFull,
        memoCount = status.memoCount,
        flashFreeBytes = status.flashFreeBytes,
    )
}

/** Keeps the last-known [MoteDeviceStatus] across app restarts. One device for now. */
class MoteDeviceStatusStore(private val settings: Settings) {
    private val logger = Logger.withTag("MoteDeviceStatusStore")
    private val json = Json { ignoreUnknownKeys = true }
    private val _status = MutableStateFlow(load())
    val status: StateFlow<MoteDeviceStatus?> = _status.asStateFlow()

    /** Updates the status of [device], starting from what is known about it (nothing if it is another device). */
    fun update(device: String, nowMs: Long, change: (MoteDeviceStatus) -> MoteDeviceStatus) {
        val base = _status.value?.takeIf { it.device == device } ?: MoteDeviceStatus(device, nowMs)
        val next = change(base)
        _status.value = next
        settings.putString(KEY, json.encodeToString(MoteDeviceStatus.serializer(), next))
    }

    private fun load(): MoteDeviceStatus? = settings.getStringOrNull(KEY)?.let {
        try {
            json.decodeFromString(MoteDeviceStatus.serializer(), it)
        } catch (e: Exception) {
            logger.w(e) { "dropping unreadable cached status" }
            null
        }
    }

    private companion object {
        const val KEY = "mote_device_status"
    }
}

/**
 * Rough charge of a single-cell LiPo at rest from its voltage in mV, by linear interpolation on a typical discharge
 * curve. Good to ±10–15 %; under load (recording) it reads low. Only for a device without a fuel gauge.
 */
internal fun estimateLipoPct(mv: Int): Int {
    val curve = LIPO_CURVE
    if (mv >= curve.first().first) return 100
    if (mv <= curve.last().first) return 0
    for (i in 1 until curve.size) {
        val (hiMv, hiPct) = curve[i - 1]
        val (loMv, loPct) = curve[i]
        if (mv >= loMv) return loPct + (hiPct - loPct) * (mv - loMv) / (hiMv - loMv)
    }
    return 0
}

/** (mV, %), falling. A typical single-cell LiPo resting-voltage curve, not measured on the Mote's cell. */
private val LIPO_CURVE = listOf(
    4200 to 100, 4100 to 90, 4000 to 78, 3900 to 65, 3800 to 50, 3750 to 40,
    3700 to 28, 3650 to 18, 3600 to 10, 3500 to 4, 3300 to 0,
)

