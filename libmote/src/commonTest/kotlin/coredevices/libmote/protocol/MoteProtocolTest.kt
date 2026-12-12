package coredevices.libmote.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoteProtocolTest {
    private fun le32(v: Long) = ByteArray(4) { (v ushr (8 * it)).toByte() }
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())

    private fun header(
        version: Int = 2,
        codec: Int = 1,
        samples: Long = 16000,
        startUptimeMs: Long = 1234,
        preSkip: Long = 104,
        startUnixS: Long = 1_765_500_000,
        boot: Long = 7,
    ): ByteArray {
        val size = if (version >= 2) 40 else 32
        var b = le32(MemoHeader.MAGIC) + byteArrayOf(version.toByte(), codec.toByte()) + le16(size) +
            le32(16000) + le32(samples) + le32(3) + le32(startUptimeMs) + le32(preSkip) + le32(16000)
        if (version >= 2) b += le32(startUnixS) + le32(boot)
        return b
    }

    @Test
    fun crc32CheckValue() {
        assertEquals(0xCBF43926u, Crc32.of("123456789".encodeToByteArray()))
        assertEquals(0u, Crc32.of(ByteArray(0)))
    }

    @Test
    fun parsesV2Header() {
        val h = MemoHeader.parse(header())
        assertEquals(2, h.version)
        assertEquals(MoteCodec.OPUS, h.codec)
        assertEquals(40, h.headerSize)
        assertEquals(16000, h.rate)
        assertEquals(16000, h.samples)
        assertEquals(3, h.dropped)
        assertEquals(1234, h.startUptimeMs)
        assertEquals(104, h.preSkip)
        assertEquals(1_765_500_000, h.startUnixS)
        assertEquals(7, h.bootCount)
    }

    @Test
    fun parsesV1HeaderWithoutTimeOrBoot() {
        val h = MemoHeader.parse(header(version = 1, codec = 0, preSkip = 0))
        assertEquals(1, h.version)
        assertEquals(MoteCodec.PCM16, h.codec)
        assertEquals(32, h.headerSize)
        assertEquals(0, h.startUnixS)
        assertEquals(0, h.bootCount)
    }

    @Test
    fun rejectsBadMagic() {
        val b = header().also { it[0] = 0 }
        assertFailsWith<MoteProtocolException> { MemoHeader.parse(b) }
    }

    @Test
    fun parsesListPageWithPaddedV1Entry() {
        val e1 = le32(5) + le32(1000) + header()
        val e2 = le32(6) + le32(2000) + header(version = 1, codec = 0) + ByteArray(8)
        val page = MemoListPage.parse(byteArrayOf(2, 1) + e1 + e2)
        assertTrue(page.more)
        assertEquals(listOf(5L, 6L), page.entries.map { it.id })
        assertEquals(2000, page.entries[1].fileSize)
        assertEquals(MoteCodec.PCM16, page.entries[1].header.codec)
        assertEquals(7, page.entries[0].header.bootCount)
    }

    @Test
    fun parsesEmptyListPage() {
        val page = MemoListPage.parse(byteArrayOf(0, 0))
        assertTrue(page.entries.isEmpty())
        assertFalse(page.more)
    }

    @Test
    fun parsesResponses() {
        val r = MoteResponse.parse(byteArrayOf(0x80.toByte(), 0x03, 0x00, 0xFF.toByte()) + le32(4096))!!
        assertTrue(r.isFetchDone)
        val accepted = MoteResponse.parse(byteArrayOf(0x80.toByte(), 0x03, 0x00) + le32(4096) + le32(1))!!
        assertFalse(accepted.isFetchDone)
        val err = MoteResponse.parse(byteArrayOf(0x80.toByte(), 0x06, 0x03))!!
        assertEquals(MoteStatusCode.NOT_FOUND, MoteStatusCode.of(err.status))
        assertNull(MoteResponse.parse(byteArrayOf(0x01, 0x02, 0x03)))
    }

    @Test
    fun parsesInfoAndStatus() {
        val info = MoteDeviceInfo.parse(byteArrayOf(1) + le16(240) + le16(3) + le32(100) + le32(200) + le32(0x000100))
        assertEquals(240, info.maxDataPayload)
        assertEquals("0.1.0", info.fwVersionString)
        val status = MoteStatus.parse(
            byteArrayOf(1, 0x03) + le16(3900) + byteArrayOf(0xFF.toByte()) + le16(2) + le32(1_000_000) + le32(60_000) +
                le32(9) + byteArrayOf(0)
        )
        assertTrue(status.recording)
        assertTrue(status.charging)
        assertNull(status.batteryPct)
        assertEquals(60_000, status.uptimeMs)
        assertEquals(9, status.bootCount)
    }

    @Test
    fun encodesCommands() {
        assertContentEquals(byteArrayOf(0x03, 5, 0, 0, 0, 0x10, 0, 0, 0, 32, 0), MoteCommands.fetch(5, 16, 32))
        assertContentEquals(byteArrayOf(0x04, 16, 0), MoteCommands.credit(16))
        assertContentEquals(byteArrayOf(0x02, 0x34, 0x12, 0, 0), MoteCommands.list(0x1234))
        assertEquals(9, MoteCommands.setTime(1_765_500_000_000).size)
    }

    @Test
    fun countsOpusPacketsAndStopsAtTruncation() {
        val h = MemoHeader.parse(header(samples = 0, preSkip = 104))
        val audio = le16(3) + byteArrayOf(1, 2, 3) + le16(2) + byteArrayOf(4, 5) + le16(10) + byteArrayOf(9)
        val file = header(samples = 0, preSkip = 104) + audio
        assertEquals(2, MemoAudio.opusPackets(file, h).size)
        assertEquals(2L * 320 - 104, MemoAudio.sampleCount(file, h))
    }
}
