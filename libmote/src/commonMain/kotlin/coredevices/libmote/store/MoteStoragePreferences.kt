package coredevices.libmote.store

import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MoteStoragePreferences(private val settings: Settings) {
    private val _removeAudioAfterTranscription = MutableStateFlow(settings.getBoolean(KEY_REMOVE_AUDIO, false))

    /** Delete a memo's `.mt` once Index has transcribed it; Index keeps its own copy of the audio. */
    val removeAudioAfterTranscription: StateFlow<Boolean> = _removeAudioAfterTranscription.asStateFlow()

    fun setRemoveAudioAfterTranscription(on: Boolean) {
        settings.putBoolean(KEY_REMOVE_AUDIO, on)
        _removeAudioAfterTranscription.value = on
    }

    private companion object {
        const val KEY_REMOVE_AUDIO = "mote_remove_audio_after_transcription"
    }
}
