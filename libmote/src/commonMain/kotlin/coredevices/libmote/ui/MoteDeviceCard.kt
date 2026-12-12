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
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coredevices.libmote.sync.MoteDeviceStatus
import coredevices.libmote.sync.MoteSync
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.toLocalDateTime
import org.koin.compose.koinInject
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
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
            val now by nowMs()
            Text(
                summaryText(s, now),
                style = MaterialTheme.typography.bodyLarge,
                color = if (needsAttention(s, now)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            StatusLine("Battery", batteryText(s))
            StatusLine("Storage", storageText(s))
            s.flashUsedFraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
            StatusLine("State", if (s.recording) "Recording" else "Idle")
            StatusLine("Memos on device", s.memoCount?.toString() ?: "—")
            StatusLine("Firmware", s.fwVersion ?: "—")
            StatusLine("Signal", s.rssi?.let { "$it dBm" } ?: "—")
            StatusLine("Last sync", s.lastSync?.let { "${ago(it, now)} (${it.local()})" } ?: "never")
            Text("Mote last seen ${ago(s.asOf, now)}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    Text("$label: $value", style = MaterialTheme.typography.bodyMedium)
}

/**
 * One line answering "is my Mote keeping up?": memos waiting (deleted on the Mote once synced, so its memo count is the
 * backlog as of the last connection) and when it last synced.
 */
private fun summaryText(s: MoteDeviceStatus, now: Instant): String {
    val waiting = s.memoCount
    val synced = s.lastSync?.let { "last synced ${ago(it, now)}" } ?: "never synced"
    return when {
        s.flashFull -> "Mote storage is full: sync to free it"
        s.batteryLow -> "Mote battery low: charge it (recording is off)"
        waiting == null -> "Not synced yet"
        waiting == 0 -> "All memos synced · $synced"
        waiting == 1 -> "1 memo waiting · $synced"
        else -> "$waiting memos waiting · $synced"
    }
}

private fun needsAttention(s: MoteDeviceStatus, now: Instant): Boolean =
    s.flashFull || s.batteryLow ||
        ((s.memoCount ?: 0) > 0 && s.lastSync.let { it == null || now - it > STALE_AFTER })

/** Memos still waiting this long after the last sync are worth flagging: background sync isn't keeping up. */
private val STALE_AFTER = 6.hours

private fun batteryText(s: MoteDeviceStatus): String = buildList {
    add(s.batteryPctOrEstimate?.let { if (s.batteryPctEstimated) "about $it%" else "$it%" } ?: "—")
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

/** "just now", "12 min ago", "3 h ago", "2 days ago". */
private fun ago(then: Instant, now: Instant): String {
    val d = now - then
    return when {
        d < 1.minutes -> "just now"
        d < 1.hours -> "${d.inWholeMinutes} min ago"
        d < 1.days -> "${d.inWholeHours} h ago"
        d.inWholeDays == 1L -> "1 day ago"
        else -> "${d.inWholeDays} days ago"
    }
}

/** The current time, updated every 30 s so "ago" texts stay fresh while the screen is open. */
@Composable
private fun nowMs(): State<Instant> = produceState(Clock.System.now()) {
    while (true) {
        delay(30.seconds)
        value = Clock.System.now()
    }
}

private fun Instant.local(): String = toLocalDateTime(TimeZone.currentSystemDefault()).format(memoTimeFormat)
