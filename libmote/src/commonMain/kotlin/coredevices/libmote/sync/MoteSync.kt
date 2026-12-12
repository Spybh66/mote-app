package coredevices.libmote.sync

import co.touchlab.kermit.Logger
import com.juul.kable.DiscoveredCharacteristic
import com.juul.kable.ObsoleteKableApi
import com.juul.kable.Peripheral
import com.juul.kable.Scanner
import com.juul.kable.WriteType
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

sealed interface MoteSyncState {
    data object Idle : MoteSyncState
    data object Scanning : MoteSyncState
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

    private fun log(line: String) {
        logger.i { line }
        _log.update { (it + line).takeLast(LOG_LINES) }
    }

    fun syncNow() {
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                runOnce()
            } catch (e: CancellationException) {
                _state.value = MoteSyncState.Idle
                throw e
            } catch (e: Exception) {
                log("sync failed: ${e.message}")
                _state.value = MoteSyncState.Failed(e.message ?: e::class.simpleName ?: "error")
            }
        }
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
            val synced = Session(peripheral, name).run()
            val syncedAt = Clock.System.now().toEpochMilliseconds()
            statusStore.update(name, syncedAt) { it.copy(lastSyncMs = syncedAt) }
            _state.value = MoteSyncState.Finished(name, synced)
        } finally {
            withContext(NonCancellable) {
                try {
                    withTimeout(5.seconds) { peripheral.disconnect() }
                } catch (e: Exception) {
                    logger.w(e) { "disconnect" }
                }
                peripheral.close()
            }
            log("disconnected")
        }
    }

    private inner class Session(private val p: Peripheral, private val name: String) {
        private val responses = Channel<ByteArray>(Channel.UNLIMITED)
        private val data = Channel<ByteArray>(Channel.UNLIMITED)
        private lateinit var cp: DiscoveredCharacteristic
        private lateinit var status: DiscoveredCharacteristic

        private fun characteristic(uuid: kotlin.uuid.Uuid): DiscoveredCharacteristic =
            p.services.value?.firstOrNull { it.serviceUuid == MoteUuids.SERVICE }
                ?.characteristics?.firstOrNull { it.characteristicUuid == uuid }
                ?: throw MoteProtocolException("device has no characteristic $uuid")

        suspend fun run(): Int = coroutineScope {
            cp = characteristic(MoteUuids.CONTROL_POINT)
            status = characteristic(MoteUuids.STATUS)
            val dataChar = characteristic(MoteUuids.DATA)
            val cpReady = CompletableDeferred<Unit>()
            val dataReady = CompletableDeferred<Unit>()
            launch { p.observe(cp) { cpReady.complete(Unit) }.collect { responses.send(it) } }
            launch { p.observe(dataChar) { dataReady.complete(Unit) }.collect { data.send(it) } }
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
            p.write(cp, bytes, WriteType.WithResponse)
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
            return synced
        }

        private suspend fun readStatus(): MoteStatus {
            val st = MoteStatus.parse(p.read(status))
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

        /** Returns the verified file, or null when the device aborted for a recording. */
        private suspend fun fetch(e: MemoListEntry, index: Int, total: Int): ByteArray? {
            var buf: ByteArray? = null
            var pos = 0L
            var crc = 0u
            var attempts = 0
            while (true) {
                while (data.tryReceive().isSuccess) { /* drop leftovers of an earlier transfer */ }
                while (responses.tryReceive().isSuccess) { /* and its late end-of-file indication */ }
                val accepted = try {
                    command(MoteCommands.fetch(e.id, pos, INITIAL_CREDITS))
                } catch (x: MoteCommandException) {
                    if (x.status == MoteStatusCode.BUSY.code) {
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
                        log("memo ${e.id}: gap at $pos, resuming")
                        try {
                            command(MoteCommands.abort())
                        } catch (x: MoteCommandException) {
                            if (x.status != MoteStatusCode.NO_TRANSFER.code) throw x // already finished: fine
                        }
                        continue
                    }
                    is StreamResult.Aborted -> {
                        log("memo ${e.id}: device started recording, will resume next time")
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
            fun take(raw: ByteArray): Boolean {
                val pkt = MoteDataPacket.parse(raw)
                if (pkt.offset != pos) return false
                if (pos + pkt.length > buf.size) throw MoteProtocolException("data past end of file")
                pkt.bytes.copyInto(buf, pos.toInt(), pkt.from, pkt.bytes.size)
                pos += pkt.length
                return true
            }
            while (true) {
                val event = withTimeout(STREAM_TIMEOUT) {
                    select<Pair<ByteArray, Boolean>> {
                        data.onReceive { it to true }
                        responses.onReceive { it to false }
                    }
                }
                if (event.second) {
                    if (!take(event.first)) return StreamResult.Gap(pos)
                    packets++
                    if (packets % CREDIT_BATCH == 0) p.write(cp, MoteCommands.credit(CREDIT_BATCH), WriteType.WithoutResponse)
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
                if (r.status == MoteStatusCode.ABORTED_BY_RECORDING.code) return StreamResult.Aborted
                throw MoteCommandException(MoteOp.FETCH, r.status)
            }
        }
    }

    private sealed interface StreamResult {
        data class Done(val pos: Long) : StreamResult
        data class Gap(val pos: Long) : StreamResult
        data object Aborted : StreamResult
    }

    companion object {
        private val SCAN_TIMEOUT = 30.seconds
        private val CONNECT_TIMEOUT = 20.seconds
        private val COMMAND_TIMEOUT = 8.seconds
        private val STREAM_TIMEOUT = 10.seconds
        private const val INITIAL_CREDITS = 32
        private const val CREDIT_BATCH = 16
        private const val MAX_RESUMES = 3
        private const val MAX_ROUNDS = 3
        private const val LOG_LINES = 50
    }
}
