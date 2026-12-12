package coredevices.libmote.ui

import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.StoredMemo
import coredevices.libmote.sync.MoteAutoSync
import coredevices.libmote.sync.MoteSync
import coredevices.libmote.sync.MoteSyncState
import coredevices.libmote.sync.isBusy
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.koinInject

// Bring-up screen: user-visible text is English only until the feature settles.
@Composable
fun MoteScreen(onBack: () -> Unit, onOpenRecording: (recordingId: Long) -> Unit = {}) {
    val sync: MoteSync = koinInject()
    val store: MoteMemoStore = koinInject()
    val autoSync: MoteAutoSync = koinInject()
    val autoSyncOn by autoSync.enabled.collectAsState()
    val state by sync.state.collectAsState()
    val log by sync.log.collectAsState()
    val memos by store.memos.collectAsState()
    val memoServices: MoteMemoServices = koinInject()
    val playback by memoServices.playback.collectAsState()
    val transcripts by remember(memoServices) { memoServices.transcripts() }.collectAsState(emptyMap())
    DisposableEffect(memoServices) { onDispose { memoServices.stopPlayback() } }
    LaunchedEffect(Unit) { store.refresh() }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Mote") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-sync", style = MaterialTheme.typography.titleMedium)
                        Text("Sync whenever a Mote is nearby and awake", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = autoSyncOn, onCheckedChange = { autoSync.setEnabled(it) })
                }
            }
            item { MotePairingCard() }
            item { MoteDeviceCard() }
            item { MoteStorageSettings() }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val busy = state.isBusy
                    Button(onClick = { sync.syncNow() }, enabled = !busy) { Text("Sync now") }
                    if (busy) OutlinedButton(onClick = { sync.cancel() }) { Text("Cancel") }
                }
            }
            item { SyncStateView(state) }
            item {
                Text("Synced memos (${memos.size})", style = MaterialTheme.typography.titleMedium)
            }
            if (memos.isEmpty()) {
                item { Text("None yet. Wake the Mote (move it), then tap Sync now.", style = MaterialTheme.typography.bodyMedium) }
            }
            items(memos, key = { it.name }) { memo ->
                MemoRow(
                    memo = memo,
                    playing = playback?.takeIf { it.memoName == memo.name },
                    transcript = transcripts[memo.name] ?: MemoTranscript.NotSent,
                    onPlay = { memoServices.play(memo) },
                    onStop = { memoServices.stopPlayback() },
                    onOpen = onOpenRecording,
                    onDelete = {
                        if (playback?.memoName == memo.name) memoServices.stopPlayback()
                        scope.launch { store.delete(memo) }
                    },
                )
            }
            item { HorizontalDivider() }
            item { Text("Log", style = MaterialTheme.typography.titleSmall) }
            items(log.asReversed()) { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun SyncStateView(state: MoteSyncState) {
    Column(Modifier.fillMaxWidth()) {
        val text = when (state) {
            MoteSyncState.Idle -> "Idle"
            MoteSyncState.Scanning -> "Scanning…"
            is MoteSyncState.Waiting -> "Waiting for ${state.device} (syncs when it wakes)"
            is MoteSyncState.Connecting -> "Connecting to ${state.device}…"
            is MoteSyncState.Syncing -> "${state.device}: memo ${state.memoId} (${state.done + 1} of ${state.total})"
            is MoteSyncState.Finished -> "${state.device}: ${state.synced} memo(s) synced"
            is MoteSyncState.Failed -> "Failed: ${state.message}"
        }
        Text(text, style = MaterialTheme.typography.bodyLarge)
        if (state is MoteSyncState.Syncing) {
            LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun MemoRow(
    memo: StoredMemo,
    playing: MemoPlayback?,
    transcript: MemoTranscript,
    onPlay: () -> Unit,
    onStop: () -> Unit,
    onOpen: (Long) -> Unit,
    onDelete: () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete memo?") },
            text = { Text("Removes the memo and its audio from this phone. Its Index recording and transcript stay.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
    val openId = transcript.openableRecordingId
    Row(
        Modifier.fillMaxWidth()
            .then(if (openId != null) Modifier.clickable { onOpen(openId) } else Modifier)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        IconButton(onClick = if (playing != null) onStop else onPlay) {
            Icon(
                if (playing != null) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                contentDescription = if (playing != null) "Stop" else "Play",
            )
        }
        Column(Modifier.weight(1f)) {
            val start = memo.start?.toLocalDateTime(TimeZone.currentSystemDefault())?.format(memoTimeFormat)
            Text(
                (start ?: "time unknown") + if (memo.meta.startApproximate) " (approx.)" else "",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                "${memo.meta.device} #${memo.meta.memoId} · ${memo.codec} · ${memo.duration.inWholeSeconds} s · " +
                    if (memo.hasAudio) "${memo.sizeBytes / 1024} KB" else "audio removed",
                style = MaterialTheme.typography.bodySmall,
            )
            if (playing != null) {
                LinearProgressIndicator(progress = { playing.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }
            TranscriptView(transcript)
        }
        IconButton(onClick = { confirmDelete = true }) {
            Icon(Icons.Filled.Delete, contentDescription = "Delete")
        }
    }
}

@Composable
private fun TranscriptView(transcript: MemoTranscript) {
    val (text, color) = when (transcript) {
        MemoTranscript.NotSent -> "Waiting to be sent for transcription" to MaterialTheme.colorScheme.onSurfaceVariant
        MemoTranscript.Queued -> "Queued for transcription" to MaterialTheme.colorScheme.onSurfaceVariant
        is MemoTranscript.Transcribing -> "Transcribing…" to MaterialTheme.colorScheme.onSurfaceVariant
        is MemoTranscript.Done -> transcript.text.ifBlank { "(no speech)" } to MaterialTheme.colorScheme.onSurface
        is MemoTranscript.Failed -> "Transcription failed: ${transcript.message}" to MaterialTheme.colorScheme.error
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 2.dp),
    )
}

internal val memoTimeFormat = LocalDateTime.Format {
    date(LocalDate.Formats.ISO)
    char(' ')
    hour()
    char(':')
    minute()
    char(':')
    second()
}
