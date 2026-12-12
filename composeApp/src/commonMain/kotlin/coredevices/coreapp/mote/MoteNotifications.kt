package coredevices.coreapp.mote

import co.touchlab.kermit.Logger
import com.mmk.kmpnotifier.notification.NotifierManager
import com.russhwolf.settings.Settings
import coreapp.composeapp.generated.resources.Res
import coreapp.composeapp.generated.resources.mote_notification_storage_body
import coreapp.composeapp.generated.resources.mote_notification_storage_title
import coreapp.composeapp.generated.resources.mote_notification_synced
import coreapp.composeapp.generated.resources.mote_notification_transcript_title
import coredevices.indexai.data.entity.RecordingEntryEntity
import coredevices.libindex.di.LibIndexCoroutineScope
import coredevices.libmote.sync.MoteDeviceStatus
import coredevices.libmote.sync.MoteSync
import coredevices.libmote.sync.MoteSyncState
import coredevices.ring.database.room.repository.RecordingRepository
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import kotlin.math.roundToInt

/** Local notifications for the Mote: memos synced, a memo's transcript ready, device storage nearly full. */
class MoteNotifications(
    private val sync: MoteSync,
    private val recordingRepository: RecordingRepository,
    private val settings: Settings,
    private val scope: LibIndexCoroutineScope,
) {
    private val logger = Logger.withTag("MoteNotifications")

    fun start() {
        sync.state.filterIsInstance<MoteSyncState.Finished>()
            .onEach { if (it.synced > 0) notifySynced(it) }
            .launchIn(scope)
        sync.deviceStatus.filterNotNull()
            .onEach { checkStorage(it) }
            .launchIn(scope)
        watchTranscripts()
    }

    private suspend fun notifySynced(finished: MoteSyncState.Finished) {
        notify(
            SYNCED_ID,
            getPluralString(Res.plurals.mote_notification_synced, finished.synced, finished.synced, finished.device),
            "",
        )
    }

    private suspend fun checkStorage(status: MoteDeviceStatus) {
        val used = status.flashUsedFraction ?: return
        val warned = settings.getBoolean(KEY_STORAGE_WARNED, false)
        when {
            used >= STORAGE_WARN && !warned -> {
                settings.putBoolean(KEY_STORAGE_WARNED, true)
                notify(
                    STORAGE_ID,
                    getString(Res.string.mote_notification_storage_title, status.device),
                    getString(Res.string.mote_notification_storage_body, "${(used * 100).roundToInt()}%"),
                )
            }
            used < STORAGE_REARM && warned -> settings.putBoolean(KEY_STORAGE_WARNED, false)
        }
    }

    /**
     * Notifies when a Mote memo's recording entry (file id `mote-<memo name>`, see [MoteTranscription]) gets its
     * transcript. Entries already transcribed when the app starts are not announced again.
     */
    private fun watchTranscripts() {
        var announced: MutableSet<Long>? = null
        recordingRepository.getAllEntriesFlow()
            .onEach { entries ->
                val transcribed = entries.filter { it.isTranscribedMoteMemo() }
                val seen = announced
                if (seen == null) {
                    announced = transcribed.mapTo(mutableSetOf()) { it.id }
                    return@onEach
                }
                for (entry in transcribed) {
                    if (!seen.add(entry.id)) continue
                    notify(
                        TRANSCRIPT_ID_BASE + entry.id.toInt(),
                        getString(Res.string.mote_notification_transcript_title),
                        entry.transcription.orEmpty().take(TRANSCRIPT_PREVIEW_CHARS),
                    )
                }
            }
            .launchIn(scope)
    }

    private fun RecordingEntryEntity.isTranscribedMoteMemo(): Boolean =
        fileName?.startsWith(MOTE_FILE_PREFIX) == true && !transcription.isNullOrBlank() && !status.isError()

    private fun notify(id: Int, title: String, body: String) {
        try {
            NotifierManager.getLocalNotifier().notify(id, title, body)
        } catch (e: Exception) {
            logger.w(e) { "notification failed" }
        }
    }

    private companion object {
        const val MOTE_FILE_PREFIX = "mote-"
        const val KEY_STORAGE_WARNED = "mote_storage_warned"
        const val STORAGE_WARN = 0.8f
        const val STORAGE_REARM = 0.7f
        const val TRANSCRIPT_PREVIEW_CHARS = 200
        val SYNCED_ID = "mote_synced".hashCode()
        val STORAGE_ID = "mote_storage".hashCode()
        val TRANSCRIPT_ID_BASE = "mote_transcript".hashCode()
    }
}
