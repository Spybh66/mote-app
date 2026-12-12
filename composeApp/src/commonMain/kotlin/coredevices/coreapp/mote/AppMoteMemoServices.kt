package coredevices.coreapp.mote

import co.touchlab.kermit.Logger
import coredevices.indexai.data.entity.RecordingEntryEntity
import coredevices.indexai.data.entity.RecordingEntryStatus
import coredevices.indexai.database.dao.RecordingEntryDao
import coredevices.libindex.di.LibIndexCoroutineScope
import coredevices.libmote.audio.MemoDecoder
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.StoredMemo
import coredevices.libmote.ui.MemoPlayback
import coredevices.libmote.ui.MemoTranscript
import coredevices.libmote.ui.MoteMemoServices
import coredevices.ring.util.AudioPlayer
import coredevices.ring.storage.RecordingStorage
import coredevices.ring.util.PlaybackState
import coredevices.util.AudioEncoding
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.io.Buffer

/** [MoteMemoServices] on top of the app's [AudioPlayer] and the Index recording pipeline's entries. */
class AppMoteMemoServices(
    private val store: MoteMemoStore,
    private val recordingEntryDao: RecordingEntryDao,
    private val recordingStorage: RecordingStorage,
    private val scope: LibIndexCoroutineScope,
) : MoteMemoServices {
    private val logger = Logger.withTag("AppMoteMemoServices")
    private val _playback = MutableStateFlow<MemoPlayback?>(null)
    override val playback: StateFlow<MemoPlayback?> = _playback.asStateFlow()

    private var player: AudioPlayer? = null
    private var playJob: Job? = null

    override fun play(memo: StoredMemo) {
        stopPlayback()
        _playback.value = MemoPlayback(memo.name, 0f)
        playJob = scope.launch {
            try {
                val p = AudioPlayer()
                player = p
                var started = false
                p.playbackState.onEach { st ->
                    when (st) {
                        is PlaybackState.Playing -> {
                            started = true
                            if (_playback.value?.memoName == memo.name) {
                                _playback.value = MemoPlayback(memo.name, st.percentageComplete.toFloat().coerceIn(0f, 1f))
                            }
                        }
                        PlaybackState.Stopped -> if (started && _playback.value?.memoName == memo.name) {
                            _playback.value = null
                        }
                    }
                }.launchIn(this)
                if (memo.hasAudio) {
                    val pcm = MemoDecoder.decodeToPcm16k(store.read(memo))
                    val bytes = ByteArray(pcm.size * 2)
                    for (i in pcm.indices) {
                        val v = pcm[i].toInt()
                        bytes[2 * i] = v.toByte()
                        bytes[2 * i + 1] = (v shr 8).toByte()
                    }
                    p.playRaw(Buffer().apply { write(bytes) }, MemoDecoder.OUTPUT_RATE.toLong(), AudioEncoding.PCM_16BIT, bytes.size.toLong())
                } else {
                    val (source, info) = recordingStorage.openRecordingSource(MoteTranscription.fileIdFor(memo))
                    p.playRaw(source, info.cachedMetadata.sampleRate.toLong(), AudioEncoding.PCM_16BIT, info.size)
                }
            } catch (e: Exception) {
                logger.e(e) { "could not play ${memo.name}" }
                if (_playback.value?.memoName == memo.name) _playback.value = null
            }
        }
    }

    override fun stopPlayback() {
        player?.let {
            it.stop()
            it.close()
        }
        player = null
        playJob?.cancel()
        playJob = null
        _playback.value = null
    }

    override fun transcripts(): Flow<Map<String, MemoTranscript>> =
        combine(store.memos, recordingEntryDao.observeByFileNamePrefix(MoteTranscription.FILE_PREFIX)) { memos, entries ->
            val byFile = entries.groupBy { it.fileName }
            memos.associate { memo ->
                val entry = byFile[MoteTranscription.fileIdFor(memo)]?.maxByOrNull { it.timestamp }
                memo.name to when {
                    entry != null -> entry.toTranscript()
                    memo.meta.ingested -> MemoTranscript.Queued
                    else -> MemoTranscript.NotSent
                }
            }
        }

    private fun RecordingEntryEntity.toTranscript(): MemoTranscript {
        val text = transcription?.takeIf { it.isNotBlank() }
        return when {
            status.isError() -> MemoTranscript.Failed(recordingId, error ?: status.name.replace('_', ' '))
            text != null -> MemoTranscript.Done(recordingId, text)
            status == RecordingEntryStatus.completed -> MemoTranscript.Done(recordingId, "")
            else -> MemoTranscript.Transcribing(recordingId)
        }
    }
}
