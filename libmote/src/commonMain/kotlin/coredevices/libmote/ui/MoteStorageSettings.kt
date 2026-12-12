package coredevices.libmote.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import coredevices.libmote.store.MoteStoragePreferences
import org.koin.compose.koinInject

// Bring-up screen: user-visible text is English only until the feature settles.
@Composable
fun MoteStorageSettings() {
    val prefs: MoteStoragePreferences = koinInject()
    val removeAudio by prefs.removeAudioAfterTranscription.collectAsState()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Remove memo audio after transcription", style = MaterialTheme.typography.titleMedium)
            Text("Frees phone storage. Index keeps its own copy for playback.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = removeAudio, onCheckedChange = { prefs.setRemoveAudioAfterTranscription(it) })
    }
}
