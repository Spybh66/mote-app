package coredevices.libmote.sync

import co.touchlab.kermit.Logger
import com.juul.kable.ObsoleteKableApi
import com.juul.kable.Peripheral
import com.juul.kable.Scanner
import coredevices.libmote.protocol.Crc32
import coredevices.libmote.protocol.MemoListEntry
import coredevices.libmote.protocol.MemoListPage
import coredevices.libmote.protocol.MoteCommandException
import coredevices.libmote.protocol.MoteCommands
import coredevices.libmote.protocol.MoteDataPacket
import coredevices.libmote.protocol.MoteDeviceInfo
import coredevices.libmote.protocol.MoteOp
import coredevices.libmote.protocol.MoteProtocolException
import coredevices.libmote.protocol.MoteResponse
import coredevices.libmote.protocol.MoteStatus
import coredevices.libmote.protocol.MoteStatusCode
import coredevices.libmote.protocol.MoteUuids
import coredevices.libmote.protocol.u32
import coredevices.libmote.store.MoteMemoStore
import coredevices.libmote.store.StoredMemoMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

sealed interface MoteSyncState {
    data object Idle : MoteSyncState
    data object Scanning : MoteSyncState
    /** Waiting, with no time limit, for the paired Mote to come in range (a pending connection; iOS auto-sync). */
    data class Waiting(val device: String) : MoteSyncState
    data class Connecting(val device: String) : MoteSyncState
    data class Syncing(val device: String, val memoId: Long, val done: Int, val total: Int, val fraction: Float) : MoteSyncState
    data class Finished(val device: String, val synced: Int) : MoteSyncState
    data class Failed(val message: String) : MoteSyncState
}

/**
 * One sync pass against a Mote device (`docs/mote/gatt.md`): scan, connect, SET_TIME, GET_INFO, Status, then for each
 * listed memo FETCH → CRC check → save → DELETE, and disconnect once LIST is empty so the device can sleep.
 */
class MoteSync(
    private val store: MoteMemoStore,
    private val statusStore: MoteDeviceStatusStore,
    private val pairing: MotePairing,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) {
    private val logger = Logger.withTag("MoteSync")
    private val _state = MutableStateFlow<MoteSyncState>(MoteSyncState.Idle)
    val state: StateFlow<MoteSyncState> = _state.asStateFlow()
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()
    val deviceStatus: StateFlow<MoteDeviceStatus?> = statusStore.status
    private var job: Job? = null
    /** True while [job] is a pending connection that hasn't connected yet: a manual sync may replace it. */
    private var waiting = false

    private fun log(line: String) {
        logger.i { line }
        _log.update { (it + line).takeLast(LOG_LINES) }
    }

    fun syncNow() {
        val current = job
        if (current?.isActive == true && waiting) {
            // Replace auto-sync's pending connection with a scan now; auto-sync re-arms after this pass.
            scope.launch {
                current.cancelAndJoin()
                start { runOnce() }
            }
            return
        }
        start { runOnce() }
    }

    /**
     * Where the platform can (iOS), connects to the paired Mote whenever it next comes in range, with no time limit, then
     * syncs. CoreBluetooth keeps a pending connection alive while the app is suspended and wakes (or, with state
     * restoration, relaunches) the app when it completes, which a scan restarted on a timer cannot do: iOS runs no
     * timers in a suspended app and reports an advertising device only once per scan. [runConnected] wraps the part
     * after connecting, e.g. in an iOS background task. Returns null where there is no such connection (Android).
     */
    fun syncWhenInRange(runConnected: suspend (suspend () -> Unit) -> Unit = { it() }): Job? {
        val paired = pairing.paired.value ?: return null
        job?.takeIf { it.isActive }?.let { return it }
        val peripheral = moteKnownPeripheral(paired.identifier) ?: return null
        return start { waitAndSync(peripheral, paired.name, runConnected) }
    }

    private suspend fun waitAndSync(
        peripheral: Peripheral,
        name: String,
        runConnected: suspend (suspend () -> Unit) -> Unit,
    ) {
        _state.value = MoteSyncState.Waiting(name)
        waiting = true
        try {
            peripheral.connect()
            waiting = false
            runConnected {
                val at = Clock.System.now().toEpochMilliseconds()
                statusStore.update(name, at) { it.copy(asOfMs = at) }
                log("$name in range, connected")
                sync(KableMoteLink(peripheral), name)
            }
        } finally {
            waiting = false
            disconnectAndClose(peripheral)
        }
    }

    private suspend fun disconnectAndClose(peripheral: Peripheral) = withContext(NonCancellable) {
        try {
            withTimeout(5.seconds) { peripheral.disconnect() }
        } catch (e: Exception) {
            logger.w(e) { "disconnect" }
        }
        peripheral.close()
    }

    /** Runs [pass] unless a pass is already running. */
    internal fun start(pass: suspend () -> Unit): Job {
        job?.takeIf { it.isActive }?.let { return it }
        return scope.launch {
            try {
                pass()
            } catch (e: TimeoutCancellationException) {
                fail(e)
            } catch (e: CancellationException) {
                _state.value = MoteSyncState.Idle
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }.also { job = it }
    }

    private fun fail(e: Exception) {
        log("sync failed: ${e.message}")
        _state.value = MoteSyncState.Failed(e.message ?: e::class.simpleName ?: "error")
    }

    fun cancel() {
        job?.cancel()
    }

    @OptIn(ObsoleteKableApi::class)
    private suspend fun runOnce() {
        val paired = pairing.paired.value
            ?: throw MoteProtocolException("no Mote paired: pair yours on the Mote screen first")
        _state.value = MoteSyncState.Scanning
        log("scanning for ${paired.name}…")
        val adv = try {
            withTimeout(SCAN_TIMEOUT) {
                // Only this phone's Mote: a sync deletes memos from the device it talks to.
                Scanner { filters { match { services = listOf(MoteUuids.SERVICE) } } }.advertisements
                    .first { it.identifier.toString() == paired.identifier }
            }
        } catch (e: TimeoutCancellationException) {
            throw MoteProtocolException("${paired.name} not found in ${SCAN_TIMEOUT.inWholeSeconds} s (is it awake?)")
        }
        val name = adv.name ?: adv.identifier.toString()
        log("found $name (RSSI ${adv.rssi} dBm)")
        val seenAt = Clock.System.now().toEpochMilliseconds()
        statusStore.update(name, seenAt) { it.copy(asOfMs = seenAt, rssi = adv.rssi) }
        _state.value = MoteSyncState.Connecting(name)
        val peripheral = Peripheral(adv) { forceCharacteristicEqualityByUuid = true }
        try {
            withTimeout(CONNECT_TIMEOUT) { peripheral.connect() }
            log("connected")
            sync(KableMoteLink(peripheral), name)
        } finally {
            disconnectAndClose(peripheral)
            log("disconnected")
        }
    }

    /** The sync protocol over a connected [link]. */
    internal suspend fun sync(link: MoteLink, name: String) {
        val synced = Session(link, name).run()
        val syncedAt = Clock.System.now().toEpochMilliseconds()
        statusStore.update(name, syncedAt) { it.copy(lastSyncMs = syncedAt) }
        _state.value = MoteSyncState.Finished(name, synced)
    }

    private inner class Session(private val link: MoteLink, private val name: String) {
        private val responses = Channel<ByteArray>(Channel.UNLIMITED)
        private val data = Channel<ByteArray>(Channel.UNLIMITED)
        /** Whether the device is recording, from Status notifications and reads. */
        private val recording = MutableStateFlow(false)
        /** Set once a recording outlasted [RECORDING_WAIT]: don't wait again in this pass. */
        private var recordingWaitExpired = false

        suspend fun run(): Int = coroutineScope {
            val cpReady = CompletableDeferred<Unit>()
            val dataReady = CompletableDeferred<Unit>()
            launch { link.controlPointIndications { cpReady.complete(Unit) }.collect { responses.send(it) } }
            launch { link.dataNotifications { dataReady.complete(Unit) }.collect { data.send(it) } }
            launch {
                try {
                    link.statusNotifications().collect { raw ->
                        val st = try { MoteStatus.parse(raw) } catch (e: MoteProtocolException) { return@collect }
                        recording.value = st.recording
                        val at = Clock.System.now().toEpochMilliseconds()
                        statusStore.update(name, at) { it.with(st, at) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Optional: waitForRecordingEnd() also polls the Status read.
                    logger.w(e) { "Status notifications unavailable" }
                }
            }
            withTimeout(10.seconds) {
                cpReady.await()
                dataReady.await()
            }
            try {
                syncAll()
            } finally {
                coroutineContext.cancelChildren()
            }
        }

        private suspend fun command(bytes: ByteArray): MoteResponse {
            val op = bytes[0].toInt() and 0xFF
            link.writeControlPoint(bytes, withResponse = true)
            val r = withTimeout(COMMAND_TIMEOUT) {
                var found: MoteResponse? = null
                while (found == null) {
                    val c = MoteResponse.parse(responses.receive()) ?: continue
                    // A late end-of-file indication of an earlier FETCH is not the answer to a new one.
                    if (c.op != op || (op == MoteOp.FETCH && c.isFetchDone)) {
                        logger.w { "ignoring response to 0x${c.op.toString(16)} while waiting for 0x${op.toString(16)}" }
                        continue
                    }
                    found = c
                }
                found!!
            }
            if (!r.ok) throw MoteCommandException(op, r.status)
            return r
        }

        private suspend fun syncAll(): Int {
            command(MoteCommands.setTime(Clock.System.now().toEpochMilliseconds()))
            val info = MoteDeviceInfo.parse(command(MoteCommands.getInfo()).payload)
            log("fw ${info.fwVersionString}, ${info.memoCount} memos, ${info.maxDataPayload} B per packet")
            val infoAt = Clock.System.now().toEpochMilliseconds()
            statusStore.update(name, infoAt) { it.with(info, infoAt) }
            readStatus()
            var synced = 0
            var rounds = 0
            while (rounds++ < MAX_ROUNDS) {
                val entries = listAll()
                if (entries.isEmpty()) break
                for ((i, e) in entries.withIndex()) {
                    _state.value = MoteSyncState.Syncing(name, e.id, i, entries.size, 0f)
                    if (syncMemo(e, i, entries.size)) synced++
                }
            }
            log("done: $synced memo(s) synced")
            // The count read before the last memo still includes it: refresh what the app shows as waiting.
            try {
                readStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(e) { "final Status read failed" }
            }
            return synced
        }

        private suspend fun readStatus(): MoteStatus {
            val st = MoteStatus.parse(link.readStatus())
            recording.value = st.recording
            val at = Clock.System.now().toEpochMilliseconds()
            statusStore.update(name, at) { it.with(st, at) }
            return st
        }

        private suspend fun listAll(): List<MemoListEntry> {
            val out = mutableListOf<MemoListEntry>()
            var after = 0L
            while (true) {
                val page = MemoListPage.parse(command(MoteCommands.list(after)).payload)
                out += page.entries
                if (!page.more || page.entries.isEmpty()) return out
                after = page.entries.last().id
            }
        }

        private suspend fun syncMemo(e: MemoListEntry, index: Int, total: Int): Boolean {
            val st = readStatus()
            val statusAt = Clock.System.now().toEpochMilliseconds()
            val file = fetch(e, index, total) ?: return false
            val h = e.header
            val (startMs, approximate) = when {
                h.startUnixS != 0L -> h.startUnixS * 1000 to false
                h.bootCount != 0L && h.bootCount == st.bootCount && h.startUptimeMs <= st.uptimeMs ->
                    statusAt - (st.uptimeMs - h.startUptimeMs) to false
                else -> statusAt to true
            }
            store.save(file, StoredMemoMeta(name, e.id, Clock.System.now().toEpochMilliseconds(), startMs, approximate))
            try {
                command(MoteCommands.delete(e.id))
            } catch (x: MoteCommandException) {
                if (x.status != MoteStatusCode.NOT_FOUND.code) throw x
            }
            log("memo ${e.id}: ${file.size} B saved, deleted on device")
            return true
        }

        /**
         * Waits, still connected, for a recording on the device to end (spec §4: resume once a Status notification says
         * it ended). Polls the Status read too, in case a notification is missed. False if it outlasts [RECORDING_WAIT].
         */
        private suspend fun waitForRecordingEnd(memoId: Long): Boolean {
            if (recordingWaitExpired) return false
            readStatus()
            if (!recording.value) return true
            log("memo $memoId: device is recording, waiting for it to finish")
            val ended = withTimeoutOrNull(RECORDING_WAIT) {
                while (recording.value) {
                    if (withTimeoutOrNull(STATUS_POLL) { recording.first { !it } } == null) readStatus()
                }
            } != null
            if (!ended) {
                recordingWaitExpired = true
                log("memo $memoId: still recording after ${RECORDING_WAIT.inWholeSeconds} s, will resume next time")
            }
            return ended
        }

        /** Returns the verified file, or null when a recording on the device kept it busy for too long. */
        private suspend fun fetch(e: MemoListEntry, index: Int, total: Int): ByteArray? {
            var buf: ByteArray? = null
            var pos = 0L
            var crc = 0u
            var attempts = 0
            var recordingWaits = 0
            while (true) {
                while (data.tryReceive().isSuccess) { /* drop leftovers of an earlier transfer */ }
                while (responses.tryReceive().isSuccess) { /* and its late end-of-file indication */ }
                val accepted = try {
                    command(MoteCommands.fetch(e.id, pos, INITIAL_CREDITS))
                } catch (x: MoteCommandException) {
                    if (x.status == MoteStatusCode.BUSY.code) {
                        if (recordingWaits++ < MAX_RECORDING_WAITS && waitForRecordingEnd(e.id)) continue
                        log("memo ${e.id}: device busy (recording), skipping for now")
                        return null
                    }
                    throw x
                }
                val size = accepted.payload.u32(0)
                crc = accepted.payload.u32(4).toUInt()
                if (buf == null) buf = ByteArray(size.toInt())
                when (val r = stream(buf, pos, e, index, total)) {
                    is StreamResult.Done -> pos = r.pos
                    is StreamResult.Gap -> {
                        pos = r.pos
                        if (++attempts > MAX_RESUMES) throw MoteProtocolException("memo ${e.id}: too many gaps")
                        log("memo ${e.id}: ${r.reason} at $pos, resuming")
                        try {
                            command(MoteCommands.abort())
                        } catch (x: MoteCommandException) {
                            if (x.status != MoteStatusCode.NO_TRANSFER.code) throw x // already finished: fine
                        }
                        continue
                    }
                    is StreamResult.Aborted -> {
                        // The device ended the FETCH itself; resume from the last good byte once it stops recording.
                        pos = r.pos
                        log("memo ${e.id}: device started recording at $pos of ${buf.size} B")
                        if (recordingWaits++ < MAX_RECORDING_WAITS && waitForRecordingEnd(e.id)) continue
                        return null
                    }
                }
                break
            }
            val file = buf!!
            if (pos != file.size.toLong()) throw MoteProtocolException("memo ${e.id}: got $pos of ${file.size} B")
            val got = Crc32.of(file)
            if (got != crc) throw MoteProtocolException("memo ${e.id}: CRC ${got.toString(16)} != ${crc.toString(16)}")
            return file
        }

        private suspend fun stream(buf: ByteArray, startPos: Long, e: MemoListEntry, index: Int, total: Int): StreamResult {
            var pos = startPos
            var packets = 0
            var nudged = false
            fun take(raw: ByteArray): Boolean {
                val pkt = MoteDataPacket.parse(raw)
                if (pkt.offset != pos) return false
                if (pos + pkt.length > buf.size) throw MoteProtocolException("data past end of file")
                pkt.bytes.copyInto(buf, pos.toInt(), pkt.from, pkt.bytes.size)
                pos += pkt.length
                return true
            }
            while (true) {
                val event = withTimeoutOrNull(STREAM_TIMEOUT) {
                    select<Pair<ByteArray, Boolean>> {
                        data.onReceive { it to true }
                        responses.onReceive { it to false }
                    }
                }
                if (event == null) {
                    // Most likely lost CREDIT writes (Write Without Response): top the device up once, then ABORT and
                    // resume from here. If the device is gone, that ABORT times out and the pass fails.
                    if (nudged) return StreamResult.Gap(pos, "stalled")
                    nudged = true
                    log("memo ${e.id}: no data for ${STREAM_TIMEOUT.inWholeSeconds} s at $pos, sending credits")
                    link.writeControlPoint(MoteCommands.credit(INITIAL_CREDITS), withResponse = false)
                    continue
                }
                nudged = false
                if (event.second) {
                    if (!take(event.first)) return StreamResult.Gap(pos)
                    packets++
                    if (packets % CREDIT_BATCH == 0) link.writeControlPoint(MoteCommands.credit(CREDIT_BATCH), withResponse = false)
                    if (packets % 32 == 0) {
                        _state.value = MoteSyncState.Syncing(name, e.id, index, total, pos.toFloat() / buf.size)
                    }
                    continue
                }
                val r = MoteResponse.parse(event.first) ?: continue
                if (r.op != MoteOp.FETCH) continue
                if (r.isFetchDone) {
                    // Notifications and the end indication arrive on different characteristics: drain what's left.
                    while (pos < buf.size) {
                        val raw = withTimeout(2.seconds) { data.receive() }
                        if (!take(raw)) return StreamResult.Gap(pos)
                    }
                    return StreamResult.Done(pos)
                }
                if (r.status == MoteStatusCode.ABORTED_BY_RECORDING.code) return StreamResult.Aborted(pos)
                throw MoteCommandException(MoteOp.FETCH, r.status)
            }
        }
    }

    private sealed interface StreamResult {
        data class Done(val pos: Long) : StreamResult
        data class Gap(val pos: Long, val reason: String = "gap") : StreamResult
        data class Aborted(val pos: Long) : StreamResult
    }

    companion object {
        private val SCAN_TIMEOUT = 30.seconds
        private val CONNECT_TIMEOUT = 20.seconds
        private val COMMAND_TIMEOUT = 8.seconds
        private val STREAM_TIMEOUT = 10.seconds
        private const val INITIAL_CREDITS = 32
        private const val CREDIT_BATCH = 16
        private const val MAX_RESUMES = 3
        private const val MAX_RECORDING_WAITS = 3
        /** How long a sync stays connected waiting for a recording to end; a longer one resumes next pass. */
        private val RECORDING_WAIT = 2.minutes
        private val STATUS_POLL = 5.seconds
        private const val MAX_ROUNDS = 3
        private const val LOG_LINES = 50
    }
}

/** A Kable peripheral for a Mote CoreBluetooth already knows (iOS), or null where that isn't how sync waits. */
internal expect fun moteKnownPeripheral(identifier: String): Peripheral?
