package coredevices.libmote.sync

import co.touchlab.kermit.Logger
import com.juul.kable.Advertisement
import com.juul.kable.Scanner
import com.russhwolf.settings.Settings
import coredevices.libmote.protocol.MoteUuids
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Scans for Motes in the background and runs a [MoteSync] pass whenever one advertises (`docs/mote/gatt.md` §2.1).
 * After a pass a device is left alone for a while: it keeps advertising until it sleeps, and reconnecting to an empty
 * device would only hold it awake.
 */
class MoteAutoSync(
    private val sync: MoteSync,
    private val settings: Settings,
    private val background: MoteBackgroundRunner,
    private val pairing: MotePairing,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val advertisements: () -> Flow<Advertisement> = {
        Scanner { filters { match { services = listOf(MoteUuids.SERVICE) } } }.advertisements
    },
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val logger = Logger.withTag("MoteAutoSync")
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val backoff = MoteBackoff(timeSource)
    private var job: Job? = null

    fun start() {
        if (job != null) return
        _enabled.value = settings.getBoolean(KEY_ENABLED, true)
        job = scope.launch {
            // Runs only while on and a Mote is paired; re-pairing restarts it for the new device.
            combine(enabled, pairing.paired) { on, paired -> paired.takeIf { on } }.collectLatest { paired ->
                if (paired != null) run()
            }
        }
    }

    fun setEnabled(on: Boolean) {
        settings.putBoolean(KEY_ENABLED, on)
        _enabled.value = on
    }

    private suspend fun run() {
        logger.i { "auto-sync on" }
        while (true) {
            try {
                sync.state.first { !it.isBusy }
                val waiting = sync.syncWhenInRange { task -> background.run("mote-sync") { task() } }
                if (waiting != null) {
                    // iOS: a pending connection, which survives the app being suspended (see syncWhenInRange).
                    waiting.join()
                    // Re-arm once the device has had time to sleep (gatt.md §2.1: 5 s after the phone disconnects
                    // with nothing left), or it would be reconnected at once. Short enough to finish inside the
                    // background task, since a suspended app runs no timers.
                    background.run("mote-sync-rearm") { delay(REARM_AFTER) }
                    continue
                }
                val device = awaitDevice()
                logger.i { "Mote $device advertising, syncing" }
                background.run("mote-sync") { syncOnce() }
                backoff.hold(device, if (sync.state.value is MoteSyncState.Failed) RETRY_AFTER_FAILURE else HOLD_AFTER_SYNC)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(e) { "scan failed, retrying in $SCAN_RETRY" }
                delay(SCAN_RETRY)
            }
        }
    }

    /**
     * Scans until a Mote that isn't being held off advertises. The scan restarts when a hold ends: CoreBluetooth
     * reports a device only once per scan, so a device still awake would not be seen again otherwise.
     */
    private suspend fun awaitDevice(): String {
        while (true) {
            val found = withTimeoutOrNull(backoff.nextExpiry() ?: Duration.INFINITE) {
                advertisements().first {
                    val id = it.identifier.toString()
                    pairing.isPaired(id) && backoff.allows(id)
                }
            }
            if (found != null) return found.identifier.toString()
        }
    }

    private suspend fun syncOnce() {
        sync.syncNow()
        // syncNow() starts asynchronously; a pass that can't start (one already finishing) shouldn't hang us.
        withTimeoutOrNull(START_TIMEOUT) { sync.state.first { it.isBusy } } ?: return
        sync.state.first { !it.isBusy }
    }

    companion object {
        /** Whether auto-sync is switched on, read straight from [settings] (for use before Koin is up). */
        fun isEnabledIn(settings: Settings): Boolean = settings.getBoolean(KEY_ENABLED, true)

        private const val KEY_ENABLED = "mote_auto_sync_enabled"
        // Longer than the device's 120 s sync window, so a device seen again after this has woken anew.
        val HOLD_AFTER_SYNC = 2.minutes
        val RETRY_AFTER_FAILURE = 20.seconds
        private val SCAN_RETRY = 10.seconds
        val REARM_AFTER = 15.seconds
        private val START_TIMEOUT = 5.seconds
    }
}

internal val MoteSyncState.isBusy: Boolean
    get() = this is MoteSyncState.Scanning || this is MoteSyncState.Connecting || this is MoteSyncState.Syncing

/**
 * Keeps the app running while a sync is in progress when the OS would otherwise suspend it (an iOS background task).
 * The app provides it; libmote stays free of the app's util module, whose iOS frameworks a test binary can't link.
 */
fun interface MoteBackgroundRunner {
    suspend fun run(name: String, task: suspend () -> Unit)

    companion object {
        val Direct: MoteBackgroundRunner = MoteBackgroundRunner { _, task -> task() }
    }
}

/** Devices to leave alone until a given time. */
internal class MoteBackoff(private val timeSource: TimeSource) {
    private val until = mutableMapOf<String, TimeMark>()

    fun hold(device: String, duration: Duration) {
        until[device] = timeSource.markNow() + duration
    }

    fun allows(device: String): Boolean {
        val mark = until[device] ?: return true
        if (mark.hasNotPassedNow()) return false
        until.remove(device)
        return true
    }

    /** Time until the earliest hold ends, or null when nothing is held. */
    fun nextExpiry(): Duration? {
        until.entries.removeAll { it.value.hasPassedNow() }
        return until.values.minOfOrNull { -it.elapsedNow() }
    }
}
