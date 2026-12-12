package coredevices.libmote.audio

import coredevices.libmote.protocol.MemoHeader
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class MemoDecoderTest {
    private fun le32(v: Long) = ByteArray(4) { (v ushr (8 * it)).toByte() }
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())

    /** v2 PCM16 memo at 16 kHz holding [pcm]. */
    private fun pcmMemo(pcm: ShortArray, samples: Long): ByteArray {
        var b = le32(MemoHeader.MAGIC) + byteArrayOf(2, 0) + le16(40) +
            le32(16000) + le32(samples) + le32(0) + le32(0) + le32(0) + le32(0) + le32(0) + le32(1)
        for (s in pcm) b += le16(s.toInt())
        return b
    }

    @Test
    fun decodesPcmMemo() = runTest {
        val pcm = shortArrayOf(0, 1, -1, 32767, -32768, 1234)
        assertContentEquals(pcm, MemoDecoder.decodeToPcm16k(pcmMemo(pcm, samples = 6)))
    }

    @Test
    fun pcmMemoCutShortUsesFileLength() = runTest {
        val pcm = shortArrayOf(5, 6, 7)
        assertEquals(3, MemoDecoder.decodeToPcm16k(pcmMemo(pcm, samples = 0)).size)
    }
}
