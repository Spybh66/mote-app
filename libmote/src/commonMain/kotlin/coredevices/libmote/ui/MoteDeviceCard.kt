package coredevices.libmote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coredevices.libmote.sync.MoteDeviceStatus
import coredevices.libmote.sync.MoteSync
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.koinInject
import kotlin.math.roundToInt
import kotlin.time.Instant

// Bring-up screen: user-visible text is English only until the feature settles.
@Composable
fun MoteDeviceCard() {
    val sync: MoteSync = koinInject()
    val status by sync.deviceStatus.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val s = status
            if (s == null) {
                Text("No Mote seen yet", style = MaterialTheme.typography.titleMedium)
                return@Column
            }
            Text(s.device, style = MaterialTheme.typography.titleMedium)
            StatusLine("Battery", batteryText(s))
            StatusLine("Storage", storageText(s))
            s.flashUsedFraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
            StatusLine("State", if (s.recording) "Recording" else "Idle")
            StatusLine("Memos on device", s.memoCount?.toString() ?: "—")
            StatusLine("Firmware", s.fwVersion ?: "—")
            StatusLine("Signal", s.rssi?.let { "$it dBm" } ?: "—")
            StatusLine("Last sync", s.lastSync?.local() ?: "never")
            Text("as of ${s.asOf.local()}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    Text("$label: $value", style = MaterialTheme.typography.bodyMedium)
}

private fun batteryText(s: MoteDeviceStatus): String = buildList {
    add(s.batteryPct?.let { "$it%" } ?: "—")
    s.batteryMv?.let { add("${it} mV") }
    if (s.charging) add("charging")
    if (s.batteryLow) add("low")
}.joinToString(" · ")

private fun storageText(s: MoteDeviceStatus): String {
    val used = s.flashUsedBytes ?: return "—"
    val free = s.flashFreeBytes ?: return "—"
    val pct = s.flashUsedFraction?.let { " (${(it * 100).roundToInt()}% used)" } ?: ""
    return "${used.megabytes()} used, ${free.megabytes()} free$pct" + if (s.flashFull) " · full" else ""
}

private fun Long.megabytes(): String {
    val tenths = (this * 10 + 512 * 1024) / (1024 * 1024)
    return "${tenths / 10}.${tenths % 10} MB"
}

private fun Instant.local(): String = toLocalDateTime(TimeZone.currentSystemDefault()).format(memoTimeFormat)
