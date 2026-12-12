package coredevices.libmote.sync

import com.juul.kable.Advertisement
import com.juul.kable.Scanner
import com.russhwolf.settings.Settings
import coredevices.libmote.protocol.MoteUuids
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlin.time.Clock

/** The one Mote this phone syncs with. [identifier] is Kable's `Advertisement.identifier` as text. */
data class PairedMote(val identifier: String, val name: String, val pairedAtMs: Long)

/** A Mote seen while choosing one to pair. */
data class NearbyMote(val identifier: String, val name: String, val rssi: Int)

/**
 * Remembers which Mote is this phone's. Sync and auto-sync only talk to that one: they delete memos from the device
 * after fetching them, so syncing a stranger's Mote would take its memos.
 *
 * App-side only. The identifier is the phone's handle for the device's BLE address (on iOS a per-phone UUID), stable
 * while the device keeps its address (Zephyr's default identity address is). It does not stop another phone running
 * this app from syncing the device; that needs BLE bonding on the device.
 */
class MotePairing(
    private val settings: Settings,
    private val scanAdvertisements: () -> Flow<Advertisement> = {
        Scanner { filters { match { services = listOf(MoteUuids.SERVICE) } } }.advertisements
    },
) {
    private val _paired = MutableStateFlow(load())
    val paired: StateFlow<PairedMote?> = _paired.asStateFlow()

    fun isPaired(identifier: String): Boolean = _paired.value?.identifier == identifier

    fun pair(mote: NearbyMote) {
        val p = PairedMote(mote.identifier, mote.name, Clock.System.now().toEpochMilliseconds())
        settings.putString(KEY_ID, p.identifier)
        settings.putString(KEY_NAME, p.name)
        settings.putLong(KEY_AT, p.pairedAtMs)
        _paired.value = p
    }

    fun forget() {
        settings.remove(KEY_ID)
        settings.remove(KEY_NAME)
        settings.remove(KEY_AT)
        _paired.value = null
    }

    /** Motes advertising nearby, strongest signal first; grows while collected. */
    fun scanNearby(): Flow<List<NearbyMote>> =
        scanAdvertisements().runningFold(emptyMap<String, NearbyMote>()) { seen, adv ->
            val id = adv.identifier.toString()
            seen + (id to NearbyMote(id, adv.name ?: "Mote", adv.rssi))
        }.map { seen -> seen.values.sortedByDescending { it.rssi } }

    private fun load(): PairedMote? {
        val id = settings.getStringOrNull(KEY_ID) ?: return null
        return PairedMote(id, settings.getString(KEY_NAME, "Mote"), settings.getLong(KEY_AT, 0))
    }

    companion object {
        /** Whether a Mote is paired, read straight from [settings] (for use before Koin is up). */
        fun isPairedIn(settings: Settings): Boolean = settings.getStringOrNull(KEY_ID) != null

        private const val KEY_ID = "mote_paired_identifier"
        private const val KEY_NAME = "mote_paired_name"
        private const val KEY_AT = "mote_paired_at_ms"
    }
}
