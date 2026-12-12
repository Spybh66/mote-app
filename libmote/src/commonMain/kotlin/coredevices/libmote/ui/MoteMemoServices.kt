package coredevices.libmote.ui

import coredevices.libmote.store.StoredMemo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** What happened to a memo after it reached the phone. */
sealed interface MemoTranscript {
    /** Not handed to the recording pipeline yet. */
    data object NotSent : MemoTranscript

    /** Handed on; the pipeline hasn't started on it yet. */
    data object Queued : MemoTranscript

    data class Transcribing(val recordingId: Long) : MemoTranscript

    data class Done(val recordingId: Long, val text: String) : MemoTranscript

    data class Failed(val recordingId: Long, val message: String) : MemoTranscript

    val openableRecordingId: Long?
        get() = when (this) {
            is Transcribing -> recordingId
            is Done -> recordingId
            is Failed -> recordingId
            else -> null
        }
}

/** The memo being played, by [StoredMemo.name], and how far along (0..1). */
data class MemoPlayback(val memoName: String, val progress: Float)

/**
 * Services the app around libmote provides for synced memos: playback, and the transcripts the app's recording
 * pipeline makes from them. Implemented in the app module, which can see the pipeline.
 */
interface MoteMemoServices {
    val playback: StateFlow<MemoPlayback?>

    fun play(memo: StoredMemo)

    fun stopPlayback()

    /** Transcript state of every memo, keyed by [StoredMemo.name]. */
    fun transcripts(): Flow<Map<String, MemoTranscript>>
}
