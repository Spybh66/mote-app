package coredevices.coreapp.mote

import co.touchlab.kermit.Logger
import coredevices.libindex.di.LibIndexCoroutineScope
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.MoteStoragePreferences
import coredevices.libmote.ui.MemoTranscript
import coredevices.libmote.ui.MoteMemoServices
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** With [MoteStoragePreferences.removeAudioAfterTranscription] on, deletes a memo's `.mt` once Index has its transcript. */
class MoteAudioCleanup(
    private val store: MoteMemoStore,
    private val prefs: MoteStoragePreferences,
    private val memoServices: MoteMemoServices,
    private val scope: LibIndexCoroutineScope,
) {
    private val logger = Logger.withTag("MoteAudioCleanup")

    fun start() {
        combine(prefs.removeAudioAfterTranscription, memoServices.transcripts()) { on, transcripts ->
            if (!on) return@combine
            for (memo in store.memos.value) {
                if (memo.hasAudio && transcripts[memo.name] is MemoTranscript.Done) {
                    try {
                        store.removeAudio(memo)
                        logger.i { "removed audio of transcribed memo ${memo.name}" }
                    } catch (e: Exception) {
                        logger.w(e) { "could not remove audio of ${memo.name}" }
                    }
                }
            }
        }.launchIn(scope)
    }
}
