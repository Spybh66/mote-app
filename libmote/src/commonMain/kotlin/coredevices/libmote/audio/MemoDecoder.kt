package coredevices.libmote.audio

import coredevices.libmote.protocol.MemoAudio
import coredevices.libmote.protocol.MemoHeader
import coredevices.libmote.protocol.MoteCodec
import coredevices.resampler.Resampler

/** PCM16 mono samples at [sampleRate]. */
class DecodedPcm(val samples: ShortArray, val sampleRate: Int)

/** Rate the platform Opus decoders run at; Opus decodes any packet at 48 kHz. */
internal const val OPUS_DECODE_RATE: Int = 48_000

/**
 * Decodes raw Opus packets (one 20 ms frame each, no container) to PCM16 mono.
 * Platform decoders: MediaCodec on Android, AVAudioConverter on iOS.
 */
internal expect suspend fun decodeOpusPackets(packets: List<ByteArray>): DecodedPcm

object MemoDecoder {
    const val OUTPUT_RATE: Int = 16_000

    /**
     * Decodes a memo file (header + audio, as synced from the device) to PCM16 mono at 16 kHz,
     * with the encoder's `pre_skip` removed. This is the format the app's recording pipeline takes.
     */
    suspend fun decodeToPcm16k(file: ByteArray): ShortArray {
        val header = MemoHeader.parse(file)
        val pcm: DecodedPcm = when (header.codec) {
            MoteCodec.PCM16 -> {
                val n = (file.size - header.headerSize) / 2
                DecodedPcm(
                    ShortArray(n) { i ->
                        val o = header.headerSize + 2 * i
                        ((file[o].toInt() and 0xFF) or (file[o + 1].toInt() shl 8)).toShort()
                    },
                    header.rate.toInt(),
                )
            }
            MoteCodec.OPUS -> {
                val packets = MemoAudio.opusPackets(file, header).map { file.copyOfRange(it.first, it.last + 1) }
                if (packets.isEmpty()) return ShortArray(0)
                decodeOpusPackets(packets)
            }
            MoteCodec.UNKNOWN -> throw IllegalArgumentException("unknown codec in memo header")
        }
        val at16k = if (pcm.sampleRate == OUTPUT_RATE) pcm.samples else Resampler(pcm.sampleRate, OUTPUT_RATE).process(pcm.samples)
        // pre_skip and samples are counted at the header's rate (16 kHz for every codec the device writes).
        val skip = if (header.codec == MoteCodec.OPUS) header.preSkip.toInt().coerceIn(0, at16k.size) else 0
        val wanted = MemoAudio.sampleCount(file, header).toInt()
        val end = if (wanted > 0) (skip + wanted).coerceAtMost(at16k.size) else at16k.size
        return at16k.copyOfRange(skip, end)
    }
}
