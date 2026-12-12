package coredevices.coreapp.mote

import co.touchlab.kermit.Logger
import coredevices.libindex.di.LibIndexCoroutineScope
import coredevices.libmote.audio.MemoDecoder
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.StoredMemo
import coredevices.ring.service.button.RingGesture
import coredevices.ring.service.recordings.RecordingProcessingQueue
import coredevices.ring.service.toButtonSequenceString
import coredevices.ring.storage.RecordingStorage
import coredevices.util.CoreConfigHolder
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/**
 * Hands memos synced from a Mote to the app's recording pipeline, the same path as the phone's own
 * hold-to-record: decode to 16 kHz PCM16, write it with [RecordingStorage], queue it for processing
 * (transcription, then the Index agent). Each memo is handed on once; the store remembers which.
 */
class MoteTranscription(
    private val store: MoteMemoStore,
    private val recordingStorage: RecordingStorage,
    private val processingQueue: RecordingProcessingQueue,
    private val coreConfigHolder: CoreConfigHolder,
    private val scope: LibIndexCoroutineScope,
) {
    private val logger = Logger.withTag("MoteTranscription")
    private val mutex = Mutex()

    /** Memos that failed this run; retried on the next app start rather than on every store change. */
    private val failed = mutableSetOf<String>()

    fun start() {
        store.memos.onEach {
            if (it.isNotEmpty()) showIndexTab()
            ingestPending()
        }.launchIn(scope)
        scope.launch { store.refresh() }
    }

    private suspend fun ingestPending() = mutex.withLock {
        val pending = store.memos.value.filter { !it.meta.ingested && it.name !in failed }
        for (memo in pending) {
            try {
                ingest(memo)
            } catch (e: Exception) {
                logger.e(e) { "could not hand on memo ${memo.name}" }
                failed += memo.name
            }
        }
    }

    private suspend fun ingest(memo: StoredMemo) {
        val pcm = MemoDecoder.decodeToPcm16k(store.read(memo))
        if (pcm.isEmpty()) {
            logger.w { "memo ${memo.name} has no audio, skipping" }
            store.markIngested(memo)
            return
        }
        val fileId = fileIdFor(memo)
        val bytes = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val v = pcm[i].toInt()
            bytes[2 * i] = v.toByte()
            bytes[2 * i + 1] = (v shr 8).toByte()
        }
        recordingStorage.openRecordingSink(fileId, MemoDecoder.OUTPUT_RATE, "audio/raw").use { it.write(bytes) }
        val recordedAt = memo.start ?: Instant.fromEpochMilliseconds(memo.meta.syncedAtMs)
        processingQueue.queueLocalAudioProcessing(
            fileId = fileId,
            // A Mote memo stands in for the ring's Hold & Talk: it takes that gesture's route (Index agent,
            // on-device agent, web search, an agent plugin, webhook only) and its webhook, set in
            // Index settings > Button Actions.
            buttonSequence = MOTE_BUTTON_SEQUENCE,
            recordedAt = recordedAt,
        )
        store.markIngested(memo)
        logger.i { "memo ${memo.name}: ${pcm.size} samples queued for transcription" }
        scope.launch {
            try {
                recordingStorage.persistRecording(fileId)
            } catch (e: Exception) {
                logger.w(e) { "backup of $fileId failed" }
            }
        }
    }

    /** Transcripts show on the Index tab, which is hidden until Index is enabled. */
    private fun showIndexTab() {
        val config = coreConfigHolder.config.value
        if (!config.enableIndex || !config.startOnIndexTab) {
            coreConfigHolder.update(config.copy(enableIndex = true, startOnIndexTab = true))
        }
    }

    companion object {
        const val FILE_PREFIX: String = "mote-"

        /** The ring gesture Mote memos are routed as. */
        val MOTE_BUTTON_SEQUENCE: String = RingGesture.Hold.sequence.toButtonSequenceString()

        /** Recording file id a memo is stored under in the app's recording storage. */
        fun fileIdFor(memo: StoredMemo): String = FILE_PREFIX + memo.name
    }
}
