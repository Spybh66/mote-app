package coredevices.libmote.protocol

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

object MemoAudio {
    const val OPUS_FRAME_SAMPLES: Int = 320 // 20 ms at 16 kHz

    /** Opus packets of a memo file: `[u16 LE length][packet]` from `hdr_size`; stops at a packet cut short. */
    fun opusPackets(file: ByteArray, header: MemoHeader): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var o = header.headerSize
        while (o + 2 <= file.size) {
            val n = file.u16(o)
            o += 2
            if (n == 0 || o + n > file.size) break
            out += o until o + n
            o += n
        }
        return out
    }

    /** Sample count: the header's, or derived from the data when the memo was cut short (`samples = 0`). */
    fun sampleCount(file: ByteArray, header: MemoHeader): Long {
        if (header.samples != 0L) return header.samples
        return when (header.codec) {
            MoteCodec.PCM16 -> ((file.size - header.headerSize).coerceAtLeast(0) / 2).toLong()
            MoteCodec.OPUS -> (opusPackets(file, header).size.toLong() * OPUS_FRAME_SAMPLES - header.preSkip).coerceAtLeast(0)
            MoteCodec.UNKNOWN -> 0
        }
    }

    fun duration(samples: Long, rate: Long): Duration =
        if (rate <= 0) Duration.ZERO else (samples * 1000 / rate).milliseconds
}
