package coredevices.libmote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coredevices.libmote.sync.MotePairing
import coredevices.libmote.sync.NearbyMote
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds

// Bring-up screen: user-visible text is English only until the feature settles.
@Composable
fun MotePairingCard() {
    val pairing: MotePairing = koinInject()
    val paired by pairing.paired.collectAsState()
    var searching by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val p = paired
            if (p != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Your Mote: ${p.name}", style = MaterialTheme.typography.titleMedium)
                        Text("Only this Mote is synced", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = { confirmForget = true }) { Text("Forget") }
                }
            } else if (!searching) {
                Text("Pair your Mote", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Sync deletes memos from the Mote it talks to, so the app only syncs the Mote you pair here.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = { searching = true }) { Text("Find my Mote") }
            } else {
                PairingSearch(pairing, onDone = { searching = false })
            }
        }
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget ${paired?.name ?: "this Mote"}?") },
            text = { Text("Sync stops until you pair a Mote again. Memos already on the phone stay.") },
            confirmButton = {
                TextButton(onClick = {
                    pairing.forget()
                    confirmForget = false
                }) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PairingSearch(pairing: MotePairing, onDone: () -> Unit) {
    var nearby by remember { mutableStateOf<List<NearbyMote>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            withTimeoutOrNull(SEARCH_TIME) { pairing.scanNearby().collect { nearby = it } }
        } catch (e: Exception) {
            error = e.message ?: "Bluetooth scan failed"
        }
        scanning = false
    }

    Text("Looking for Motes…", style = MaterialTheme.typography.titleMedium)
    Text(
        "Move your Mote to wake it and hold it next to the phone. The closest one is listed first.",
        style = MaterialTheme.typography.bodySmall,
    )
    if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    for (mote in nearby) {
        Row(
            Modifier.fillMaxWidth().clickable {
                pairing.pair(mote)
                onDone()
            }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(mote.name, style = MaterialTheme.typography.bodyLarge)
                Text("${proximity(mote.rssi)} · ${mote.rssi} dBm", style = MaterialTheme.typography.bodySmall)
            }
            Text("Pair", color = MaterialTheme.colorScheme.primary)
        }
    }
    if (!scanning && nearby.isEmpty() && error == null) {
        Text("No Mote found. Wake it by moving it, then search again.", style = MaterialTheme.typography.bodyMedium)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onDone) { Text("Cancel") }
    }
}

private fun proximity(rssi: Int): String = when {
    rssi >= -55 -> "right here"
    rssi >= -70 -> "nearby"
    else -> "further away"
}

private val SEARCH_TIME = 20.seconds
