package coredevices.libmote.sync

import coredevices.libmote.protocol.Crc32
import coredevices.libmote.protocol.MemoHeader
import coredevices.libmote.protocol.MoteCodec
import coredevices.libmote.protocol.MoteOp
import coredevices.libmote.protocol.MoteStatusCode
import coredevices.libmote.protocol.u16
import coredevices.libmote.protocol.u32
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal class FakeLinkLostException : Exception("link lost")

/**
 * The device side of the Mote sync service (`docs/mote/gatt.md` v0.6), following the firmware's `sync_*` handlers:
 * a 6-deep command queue run one at a time, CREDIT and ABORT-during-FETCH handled at write time, credit flow control
 * with the 30 s no-credit timeout, "recording wins". Call [run] in a coroutine to serve commands.
 */
internal class FakeMote(
    private val mtu: Int = 247,
    var bootCount: Long = 7,
    var uptimeMs: Long = 600_000,
) : MoteLink {
    /** A Control Point indication the device sent: echoed op and status. */
    data class Response(val op: Int, val status: Int)

    private val memos = mutableMapOf<Long, ByteArray>()
    private val cp = MutableSharedFlow<ByteArray>(extraBufferCapacity = BUFFER)
    private val data = MutableSharedFlow<ByteArray>(extraBufferCapacity = BUFFER)
    private val status = MutableSharedFlow<ByteArray>(extraBufferCapacity = BUFFER)
    private val queue = Channel<ByteArray>(QUEUE_DEPTH)
    private val creditSignal = Channel<Unit>(Channel.CONFLATED)
    private var credits = 0
    private var fetching = false
    private var abort = false
    private var connected = true
    private var packets = 0

    /** Every Control Point write, in order. */
    val writes = mutableListOf<ByteArray>()
    val responses = mutableListOf<Response>()
    /** Setting it sends a Status notification on a change, as the firmware does (unless [notifyStatus] is off). */
    var recording = false
        set(value) {
            val changed = field != value
            field = value
            if (changed && connected && notifyStatus) status.tryEmit(statusBytes())
        }
    /** Off: Status changes are only seen by reading it (a phone that missed the notification). */
    var notifyStatus = true
    var wallTimeMs: Long? = null

    /** Offsets whose Data notification is lost, once each. */
    val dropDataAt = mutableSetOf<Long>()
    /** CREDIT writes to lose. */
    var creditsToLose = 0
    /** Starts recording once this many Data notifications have been sent. */
    var recordAfterPackets: Int? = null
    /** Goes out of range once this many Data notifications have been sent. */
    var vanishAfterPackets: Int? = null
    var corruptCrc = false
    /** Runs when a FETCH has sent the whole file. */
    var onFetchDone: (Long) -> Unit = {}

    fun addMemo(id: Long, file: ByteArray) {
        memos[id] = file
    }

    fun hasMemo(id: Long): Boolean = id in memos

    fun removeMemo(id: Long) {
        memos.remove(id)
    }

    fun fetchOffsets(id: Long): List<Long> =
        writes.filter { it[0].toInt() == MoteOp.FETCH && it.u32(1) == id }.map { it.u32(5) }

    fun listAfterIds(): List<Long> = writes.filter { it[0].toInt() == MoteOp.LIST }.map { it.u32(1) }

    fun ops(): List<Int> = writes.map { it[0].toInt() and 0xFF }

    /** The phone dropped the link: a running FETCH ends silently and queued commands are lost. */
    fun disconnect() {
        connected = false
        abort = true
        creditSignal.trySend(Unit)
        while (queue.tryReceive().isSuccess) { /* drop */ }
    }

    fun connect() {
        connected = true
    }

    override fun controlPointIndications(onSubscribed: suspend () -> Unit): Flow<ByteArray> =
        cp.onSubscription { onSubscribed() }

    override fun dataNotifications(onSubscribed: suspend () -> Unit): Flow<ByteArray> =
        data.onSubscription { onSubscribed() }

    override suspend fun writeControlPoint(bytes: ByteArray, withResponse: Boolean) {
        println("DIAG mote write op=${bytes[0]} connected=$connected")
        if (!connected) throw FakeLinkLostException()
        writes += bytes.copyOf()
        val op = bytes[0].toInt() and 0xFF
        when {
            op == MoteOp.CREDIT -> {
                check(!withResponse) { "CREDIT is Write Without Response" }
                if (creditsToLose > 0) {
                    creditsToLose--
                } else {
                    credits += bytes.u16(1)
                    creditSignal.trySend(Unit)
                }
            }
            op == MoteOp.ABORT && fetching -> {
                abort = true
                creditSignal.trySend(Unit)
            }
            queue.trySend(bytes).isFailure -> throw IllegalStateException("ATT 0x09 Prepare Queue Full")
        }
    }

    override suspend fun readStatus(): ByteArray {
        if (!connected) throw FakeLinkLostException()
        return statusBytes()
    }

    override fun statusNotifications(): Flow<ByteArray> = status

    private fun statusBytes(): ByteArray {
        val flags = if (recording) 1 else 0
        return byteArrayOf(1, flags.toByte()) + le16(3900) + byteArrayOf(0xFF.toByte()) + le16(memos.size) +
            le32(FLASH_FREE) + le32(uptimeMs) + le32(bootCount) + byteArrayOf(0)
    }

    suspend fun run() {
        for (c in queue) {
            println("DIAG mote run got op=${c[0]} connected=$connected")
            if (!connected) continue
            when (c[0].toInt() and 0xFF) {
                MoteOp.GET_INFO -> respond(
                    MoteOp.GET_INFO, MoteStatusCode.OK,
                    byteArrayOf(1) + le16(mtu - 7) + le16(memos.size) + le32(FLASH_USED) + le32(FLASH_FREE) + le32(0x000600),
                )
                MoteOp.LIST -> list(c)
                MoteOp.FETCH -> fetch(c)
                MoteOp.ABORT -> respond(MoteOp.ABORT, MoteStatusCode.NO_TRANSFER)
                MoteOp.DELETE -> respond(
                    MoteOp.DELETE,
                    when {
                        recording -> MoteStatusCode.BUSY
                        memos.remove(c.u32(1)) != null -> MoteStatusCode.OK
                        else -> MoteStatusCode.NOT_FOUND
                    },
                )
                MoteOp.SET_TIME -> {
                    wallTimeMs = (0 until 8).fold(0L) { v, i -> v or ((c[1 + i].toLong() and 0xFF) shl (8 * i)) }
                    respond(MoteOp.SET_TIME, MoteStatusCode.OK)
                }
                else -> respond(c[0].toInt() and 0xFF, MoteStatusCode.UNKNOWN_OP)
            }
        }
    }

    private suspend fun respond(op: Int, status: MoteStatusCode, payload: ByteArray = ByteArray(0)) {
        println("DIAG mote respond op=$op status=$status connected=$connected")
        if (!connected) return
        responses += Response(op, status.code)
        cp.emit(byteArrayOf(MoteOp.RESPONSE.toByte(), op.toByte(), status.code.toByte()) + payload)
    }

    private suspend fun list(c: ByteArray) {
        val after = c.u32(1)
        val max = minOf((mtu - 3 - 3 - 2) / LIST_ENTRY, 5)
        val ids = memos.keys.filter { it > after }.sorted()
        val page = ids.take(max)
        var p = byteArrayOf(page.size.toByte(), if (ids.size > max) 1 else 0)
        for (id in page) {
            val file = memos.getValue(id)
            val header = file.copyOf(file.u16(6)).copyOf(MemoHeader.V2_SIZE)
            p += le32(id) + le32(file.size.toLong()) + header
        }
        respond(MoteOp.LIST, MoteStatusCode.OK, p)
    }

    private suspend fun fetch(c: ByteArray) {
        if (recording) return respond(MoteOp.FETCH, MoteStatusCode.BUSY)
        val id = c.u32(1)
        val offset = c.u32(5).toInt()
        val file = memos[id] ?: return respond(MoteOp.FETCH, MoteStatusCode.NOT_FOUND)
        if (offset > file.size) return respond(MoteOp.FETCH, MoteStatusCode.BAD_PARAM)
        val crc = Crc32.of(file).let { if (corruptCrc) it xor 1u else it }
        credits = c.u16(9)
        abort = false
        fetching = true
        while (creditSignal.tryReceive().isSuccess) { /* k_sem_reset */ }
        respond(MoteOp.FETCH, MoteStatusCode.OK, le32(file.size.toLong()) + le32(crc.toLong()))
        val payload = mtu - 3 - 4
        var pos = offset
        var end: MoteStatusCode? = MoteStatusCode.OK // null: ends silently
        var abortedByPhone = false
        while (pos < file.size) {
            if (!connected) {
                end = null
                break
            }
            if (abort) {
                abortedByPhone = true
                break
            }
            if (recording) {
                end = MoteStatusCode.ABORTED_BY_RECORDING
                break
            }
            if (credits <= 0) {
                if (withTimeoutOrNull(CREDIT_TIMEOUT) { creditSignal.receive() } == null) {
                    end = null
                    break
                }
                continue
            }
            delay(PACKET_INTERVAL)
            if (!connected || abort) continue
            val n = minOf(payload, file.size - pos)
            if (!dropDataAt.remove(pos.toLong())) data.emit(le32(pos.toLong()) + file.copyOfRange(pos, pos + n))
            credits--
            pos += n
            packets++
            if (packets == recordAfterPackets) recording = true
            if (packets == vanishAfterPackets) { println("DIAG mote vanish"); connected = false }
        }
        println("DIAG mote fetch loop ended end=$end aborted=$abortedByPhone")
        when {
            abortedByPhone -> respond(MoteOp.ABORT, MoteStatusCode.OK)
            end == MoteStatusCode.OK -> {
                onFetchDone(id)
                respond(MoteOp.FETCH, MoteStatusCode.OK, byteArrayOf(MoteOp.FETCH_DONE_MARKER.toByte()) + le32((pos - offset).toLong()))
            }
            end != null -> respond(MoteOp.FETCH, end)
        }
        fetching = false
    }

    companion object {
        private const val BUFFER = 4096
        private const val QUEUE_DEPTH = 6
        private const val LIST_ENTRY = 48
        private const val FLASH_USED = 1_000_000L
        private const val FLASH_FREE = 1_000_000L
        val CREDIT_TIMEOUT = 30.seconds
        private val PACKET_INTERVAL = 1.milliseconds

        fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
        fun le32(v: Long) = ByteArray(4) { (v ushr (8 * it)).toByte() }

        /** A memo file: a version 1 or 2 header, then 20 ms frames of PCM or `[u16 length][packet]` Opus. */
        fun memo(
            codec: MoteCodec,
            version: Int = 2,
            frames: Int = 50,
            startUptimeMs: Long = 0,
            startUnixS: Long = 0,
            boot: Long = 0,
            seed: Int = 1,
        ): ByteArray {
            val random = Random(seed)
            val opus = codec == MoteCodec.OPUS
            val preSkip = if (opus) 104L else 0L
            val size = if (version >= 2) MemoHeader.V2_SIZE else MemoHeader.V1_SIZE
            var b = le32(MemoHeader.MAGIC) + byteArrayOf(version.toByte(), if (opus) 1 else 0) + le16(size) +
                le32(16_000) + le32(frames * 320L - preSkip) + le32(0) + le32(startUptimeMs) + le32(preSkip) +
                le32(if (opus) 16_000 else 0)
            if (version >= 2) b += le32(startUnixS) + le32(boot)
            repeat(frames) {
                b += if (opus) {
                    val n = 30 + random.nextInt(15)
                    le16(n) + random.nextBytes(n)
                } else {
                    random.nextBytes(640)
                }
            }
            return b
        }
    }
}
