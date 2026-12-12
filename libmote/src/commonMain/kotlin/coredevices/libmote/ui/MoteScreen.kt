package coredevices.libmote.ui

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
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.StoredMemo
import coredevices.libmote.sync.MoteAutoSync
import coredevices.libmote.sync.MoteSync
import coredevices.libmote.sync.MoteSyncState
import coredevices.libmote.sync.isBusy
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.koinInject

// Bring-up screen: user-visible text is English only until the feature settles.
@Composable
fun MoteScreen(onBack: () -> Unit) {
    val sync: MoteSync = koinInject()
    val store: MoteMemoStore = koinInject()
    val autoSync: MoteAutoSync = koinInject()
    val autoSyncOn by autoSync.enabled.collectAsState()
    val state by sync.state.collectAsState()
    val log by sync.log.collectAsState()
    val memos by store.memos.collectAsState()
    LaunchedEffect(Unit) { store.refresh() }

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
            item { MoteDeviceCard() }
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
            items(memos, key = { it.name }) { MemoRow(it) }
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
private fun MemoRow(memo: StoredMemo) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val start = memo.start?.toLocalDateTime(TimeZone.currentSystemDefault())?.format(memoTimeFormat)
        Text(
            (start ?: "time unknown") + if (memo.meta.startApproximate) " (approx.)" else "",
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            "${memo.meta.device} #${memo.meta.memoId} · ${memo.codec} · ${memo.duration.inWholeSeconds} s · ${memo.sizeBytes / 1024} KB",
            style = MaterialTheme.typography.bodySmall,
        )
    }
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
