package coredevices.libmote.audio

import android.media.MediaCodec
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TIMEOUT_US = 10_000L
private const val FRAME_US = 20_000L
private const val SEEK_PREROLL_NS = 80_000_000L

/** RFC 7845 identification header: mono, no pre-skip (MemoDecoder trims it), 16 kHz input. */
private fun opusHead(): ByteArray {
    val b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
    b.put("OpusHead".encodeToByteArray())
    b.put(1) // version
    b.put(1) // channels
    b.putShort(0) // pre-skip
    b.putInt(16_000) // input sample rate (informational)
    b.putShort(0) // output gain
    b.put(0) // channel mapping family
    return b.array()
}

private fun nativeLong(v: Long): ByteBuffer =
    ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(v).also { it.flip() }

internal actual suspend fun decodeOpusPackets(packets: List<ByteArray>): DecodedPcm = withContext(Dispatchers.IO) {
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_DECODE_RATE, 1)
    format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
    format.setByteBuffer("csd-1", nativeLong(0)) // codec delay, ns
    format.setByteBuffer("csd-2", nativeLong(SEEK_PREROLL_NS))
    val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    val out = ShortArrayBuilder(packets.size * (OPUS_DECODE_RATE / 50))
    var outRate = OPUS_DECODE_RATE
    var outChannels = 1
    try {
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var next = 0
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    buf.clear()
                    if (next < packets.size) {
                        val p = packets[next]
                        buf.put(p)
                        codec.queueInputBuffer(inIdx, 0, p.size, next * FRAME_US, 0)
                        next++
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, next * FRAME_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    }
                }
            }
            val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    outRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    outChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
                outIdx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIdx)!!
                    if (info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val shorts = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val frame = ShortArray(shorts.remaining())
                        shorts.get(frame)
                        var i = 0
                        while (i + outChannels <= frame.size) {
                            var sum = 0
                            for (c in 0 until outChannels) sum += frame[i + c]
                            out.add((sum / outChannels).toShort())
                            i += outChannels
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        }
    } finally {
        try {
            codec.stop()
        } catch (_: IllegalStateException) {
        }
        codec.release()
    }
    DecodedPcm(out.toArray(), outRate)
}
