package coredevices.libmote.audio

import coredevices.libmote.protocol.MemoHeader
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.test.runTest
import platform.AVFAudio.AVAudioCompressedBuffer
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterOutputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatOpus
import platform.Foundation.NSError
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Round trip through Apple's own Opus encoder: a 440 Hz tone in, raw packets framed as a Mote memo,
 * then [MemoDecoder] (AVAudioConverter decode, resample to 16 kHz) must give back a 440 Hz tone.
 */
@OptIn(ExperimentalForeignApi::class)
class OpusDecoderIosTest {
    private fun le32(v: Long) = ByteArray(4) { (v ushr (8 * it)).toByte() }
    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())

    private fun encodeTone(freq: Double, seconds: Double): List<ByteArray> = memScoped {
        val rate = 48_000.0
        val n = (rate * seconds).toInt()
        val pcmFormat = AVAudioFormat(
            commonFormat = AVAudioPCMFormatInt16, sampleRate = rate, channels = 1u, interleaved = true,
        )
        val pcm = AVAudioPCMBuffer(pCMFormat = pcmFormat, frameCapacity = n.toUInt())!!
        pcm.frameLength = n.toUInt()
        val ch = pcm.int16ChannelData!![0]!!
        for (i in 0 until n) ch[i] = (sin(2 * PI * freq * i / rate) * 8000).toInt().toShort()

        val asbd = alloc<AudioStreamBasicDescription>().apply {
            mSampleRate = rate
            mFormatID = kAudioFormatOpus
            mFramesPerPacket = 960u
            mChannelsPerFrame = 1u
        }
        val opusFormat = AVAudioFormat(streamDescription = asbd.ptr)!!
        val conv = AVAudioConverter(fromFormat = pcmFormat, toFormat = opusFormat)!!
        val out = AVAudioCompressedBuffer(
            format = opusFormat, packetCapacity = 16u, maximumPacketSize = 1275L, // largest Opus packet (RFC 6716)
        )
        val err = alloc<ObjCObjectVar<NSError?>>()
        val packets = mutableListOf<ByteArray>()
        var fed = false
        for (round in 0 until 1000) {
            out.packetCount = 0u
            out.byteLength = 0u
            val status = conv.convertToBuffer(out, err.ptr) { _, st ->
                if (fed) {
                    st!!.pointed.value = AVAudioConverterInputStatus_EndOfStream
                    null
                } else {
                    fed = true
                    st!!.pointed.value = AVAudioConverterInputStatus_HaveData
                    pcm
                }
            }
            check(status != AVAudioConverterOutputStatus_Error) { "encode failed: ${err.value?.localizedDescription}" }
            val descs = out.packetDescriptions!!
            val base = out.data!!.reinterpret<ByteVar>()
            for (k in 0 until out.packetCount.toInt()) {
                val d = descs[k]
                val start = d.mStartOffset
                packets += ByteArray(d.mDataByteSize.toInt()) { base[start + it] }
            }
            if (status == AVAudioConverterOutputStatus_EndOfStream || (fed && out.packetCount == 0u)) break
        }
        packets
    }

    /** v2 Opus memo at 16 kHz: header (samples = 0, pre_skip = 0) then `[u16 len][packet]` frames. */
    private fun memo(packets: List<ByteArray>): ByteArray {
        var b = le32(MemoHeader.MAGIC) + byteArrayOf(2, 1) + le16(40) +
            le32(16000) + le32(0) + le32(0) + le32(0) + le32(0) + le32(16000) + le32(0) + le32(1)
        for (p in packets) b += le16(p.size) + p
        return b
    }

    @Test
    fun decodesAppleEncodedTone() = runTest {
        val packets = encodeTone(freq = 440.0, seconds = 1.0)
        println("encoded ${packets.size} packets, ${packets.sumOf { it.size }} B")
        assertTrue(packets.size in 45..60, "packets: ${packets.size}")

        val pcm = MemoDecoder.decodeToPcm16k(memo(packets))
        println("decoded ${pcm.size} samples at 16 kHz")
        assertTrue(abs(pcm.size - packets.size * 320) <= 960, "samples: ${pcm.size} for ${packets.size} packets")

        // Middle half second: loud, and crossing zero ~2 × 440 times a second.
        val mid = pcm.copyOfRange(4000, 12000)
        val rms = sqrt(mid.sumOf { it.toDouble() * it } / mid.size)
        var crossings = 0
        for (i in 1 until mid.size) if ((mid[i - 1] < 0) != (mid[i] < 0)) crossings++
        println("rms $rms, zero crossings $crossings in 0.5 s")
        assertTrue(rms > 2000, "rms $rms")
        assertTrue(crossings in 380..500, "zero crossings $crossings")
    }
}
