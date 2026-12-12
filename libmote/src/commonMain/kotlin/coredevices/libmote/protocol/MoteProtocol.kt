package coredevices.libmote.protocol

import kotlin.uuid.Uuid

/** Mote Memo Sync service, `docs/mote/gatt.md` (v0.5). All multi-byte fields are little-endian. */
object MoteUuids {
    private fun uuid(n: Int): Uuid =
        Uuid.parse("5524${n.toString(16).padStart(4, '0')}-7e06-4f22-afa2-15f596b12bbb")

    val SERVICE: Uuid = uuid(1)
    val CONTROL_POINT: Uuid = uuid(2)
    val DATA: Uuid = uuid(3)
    val STATUS: Uuid = uuid(4)
}

object MoteOp {
    const val GET_INFO: Int = 0x01
    const val LIST: Int = 0x02
    const val FETCH: Int = 0x03
    const val CREDIT: Int = 0x04
    const val ABORT: Int = 0x05
    const val DELETE: Int = 0x06
    const val SET_TIME: Int = 0x07
    const val RESPONSE: Int = 0x80
    const val FETCH_DONE_MARKER: Int = 0xFF
}

enum class MoteStatusCode(val code: Int) {
    OK(0x00),
    UNKNOWN_OP(0x01),
    BAD_PARAM(0x02),
    NOT_FOUND(0x03),
    BUSY(0x04),
    FS_ERROR(0x05),
    NO_TRANSFER(0x06),
    ABORTED_BY_RECORDING(0x07);

    companion object {
        fun of(code: Int): MoteStatusCode? = entries.firstOrNull { it.code == code }
    }
}

class MoteProtocolException(message: String) : Exception(message)

class MoteCommandException(val op: Int, val status: Int) :
    Exception("command 0x${op.toString(16)} failed: ${MoteStatusCode.of(status)?.name ?: status.toString()}")

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF
internal fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
internal fun ByteArray.u32(at: Int): Long =
    (u8(at).toLong()) or (u8(at + 1).toLong() shl 8) or (u8(at + 2).toLong() shl 16) or (u8(at + 3).toLong() shl 24)

private fun ByteArray.put16(at: Int, v: Int) {
    this[at] = v.toByte(); this[at + 1] = (v ushr 8).toByte()
}

private fun ByteArray.put32(at: Int, v: Long) {
    for (i in 0 until 4) this[at + i] = (v ushr (8 * i)).toByte()
}

private fun ByteArray.put64(at: Int, v: Long) {
    for (i in 0 until 8) this[at + i] = (v ushr (8 * i)).toByte()
}

object MoteCommands {
    fun getInfo(): ByteArray = byteArrayOf(MoteOp.GET_INFO.toByte())

    fun list(afterId: Long): ByteArray = ByteArray(5).also { it[0] = MoteOp.LIST.toByte(); it.put32(1, afterId) }

    fun fetch(id: Long, offset: Long, credits: Int): ByteArray = ByteArray(11).also {
        it[0] = MoteOp.FETCH.toByte(); it.put32(1, id); it.put32(5, offset); it.put16(9, credits)
    }

    fun credit(credits: Int): ByteArray = ByteArray(3).also { it[0] = MoteOp.CREDIT.toByte(); it.put16(1, credits) }

    fun abort(): ByteArray = byteArrayOf(MoteOp.ABORT.toByte())

    fun delete(id: Long): ByteArray = ByteArray(5).also { it[0] = MoteOp.DELETE.toByte(); it.put32(1, id) }

    fun setTime(unixMs: Long): ByteArray = ByteArray(9).also { it[0] = MoteOp.SET_TIME.toByte(); it.put64(1, unixMs) }
}

/** A Control Point indication: `0x80, op, status, payload…`. */
class MoteResponse(val op: Int, val status: Int, val payload: ByteArray) {
    val ok: Boolean get() = status == MoteStatusCode.OK.code

    /** The end-of-file indication of a FETCH (`0x80 0x03 OK 0xFF u32 bytes_sent`). */
    val isFetchDone: Boolean get() = op == MoteOp.FETCH && ok && payload.isNotEmpty() && payload.u8(0) == MoteOp.FETCH_DONE_MARKER

    companion object {
        fun parse(b: ByteArray): MoteResponse? {
            if (b.size < 3 || b.u8(0) != MoteOp.RESPONSE) return null
            return MoteResponse(b.u8(1), b.u8(2), b.copyOfRange(3, b.size))
        }
    }
}

enum class MoteCodec { PCM16, OPUS, UNKNOWN }

/** The memo file header (version 1: 32 bytes; version 2: 40 bytes). */
data class MemoHeader(
    val version: Int,
    val codec: MoteCodec,
    val headerSize: Int,
    val rate: Long,
    val samples: Long,
    val dropped: Long,
    val startUptimeMs: Long,
    val preSkip: Long,
    val bitrate: Long,
    /** 0 = unknown. Version 2 only. */
    val startUnixS: Long,
    /** 0 = unknown (version 1). */
    val bootCount: Long,
) {
    companion object {
        const val MAGIC: Long = 0x45544F4DL
        const val V1_SIZE: Int = 32
        const val V2_SIZE: Int = 40

        fun parse(b: ByteArray, at: Int = 0): MemoHeader {
            if (b.size - at < V1_SIZE) throw MoteProtocolException("header too short: ${b.size - at}")
            if (b.u32(at) != MAGIC) throw MoteProtocolException("bad magic 0x${b.u32(at).toString(16)}")
            val version = b.u8(at + 4)
            val v2 = version >= 2 && b.size - at >= V2_SIZE
            return MemoHeader(
                version = version,
                codec = when (b.u8(at + 5)) { 0 -> MoteCodec.PCM16; 1 -> MoteCodec.OPUS; else -> MoteCodec.UNKNOWN },
                headerSize = b.u16(at + 6),
                rate = b.u32(at + 8),
                samples = b.u32(at + 12),
                dropped = b.u32(at + 16),
                startUptimeMs = b.u32(at + 20),
                preSkip = b.u32(at + 24),
                bitrate = b.u32(at + 28),
                startUnixS = if (v2) b.u32(at + 32) else 0,
                bootCount = if (v2) b.u32(at + 36) else 0,
            )
        }
    }
}

data class MemoListEntry(val id: Long, val fileSize: Long, val header: MemoHeader)

data class MemoListPage(val entries: List<MemoListEntry>, val more: Boolean) {
    companion object {
        const val ENTRY_SIZE: Int = 48

        /** [payload] is the LIST response after `0x80 op status`: `u8 n, u8 more, n × entry`. */
        fun parse(payload: ByteArray): MemoListPage {
            if (payload.size < 2) throw MoteProtocolException("LIST response too short")
            val n = payload.u8(0)
            if (payload.size < 2 + n * ENTRY_SIZE) throw MoteProtocolException("LIST response holds fewer than $n entries")
            val entries = (0 until n).map { i ->
                val o = 2 + i * ENTRY_SIZE
                MemoListEntry(payload.u32(o), payload.u32(o + 4), MemoHeader.parse(payload, o + 8))
            }
            return MemoListPage(entries, payload.u8(1) != 0)
        }
    }
}

data class MoteDeviceInfo(
    val protoVersion: Int,
    val maxDataPayload: Int,
    val memoCount: Int,
    val flashUsedBytes: Long,
    val flashFreeBytes: Long,
    val fwVersion: Long,
) {
    val fwVersionString: String
        get() = "${fwVersion shr 16}.${(fwVersion shr 8) and 0xFF}.${fwVersion and 0xFF}"

    companion object {
        fun parse(payload: ByteArray): MoteDeviceInfo {
            if (payload.size < 17) throw MoteProtocolException("GET_INFO response too short")
            return MoteDeviceInfo(
                protoVersion = payload.u8(0),
                maxDataPayload = payload.u16(1),
                memoCount = payload.u16(3),
                flashUsedBytes = payload.u32(5),
                flashFreeBytes = payload.u32(9),
                fwVersion = payload.u32(13),
            )
        }
    }
}

data class MoteStatus(
    val protoVersion: Int,
    val recording: Boolean,
    val charging: Boolean,
    val batteryLow: Boolean,
    val flashFull: Boolean,
    val batteryMv: Int,
    /** null when the device has no fuel gauge (0xFF). */
    val batteryPct: Int?,
    val memoCount: Int,
    val flashFreeBytes: Long,
    val uptimeMs: Long,
    val bootCount: Long,
) {
    companion object {
        fun parse(b: ByteArray): MoteStatus {
            if (b.size < 15) throw MoteProtocolException("Status too short: ${b.size}")
            val flags = b.u8(1)
            return MoteStatus(
                protoVersion = b.u8(0),
                recording = flags and 1 != 0,
                charging = flags and 2 != 0,
                batteryLow = flags and 4 != 0,
                flashFull = flags and 8 != 0,
                batteryMv = b.u16(2),
                batteryPct = b.u8(4).takeIf { it != 0xFF },
                memoCount = b.u16(5),
                flashFreeBytes = b.u32(7),
                uptimeMs = b.u32(11),
                bootCount = if (b.size >= 19) b.u32(15) else 0,
            )
        }
    }
}

/** A Data notification: `u32 offset, bytes…`. */
class MoteDataPacket(val offset: Long, val bytes: ByteArray, val from: Int) {
    val length: Int get() = bytes.size - from

    companion object {
        fun parse(b: ByteArray): MoteDataPacket {
            if (b.size < 4) throw MoteProtocolException("Data packet too short")
            return MoteDataPacket(b.u32(0), b, 4)
        }
    }
}
