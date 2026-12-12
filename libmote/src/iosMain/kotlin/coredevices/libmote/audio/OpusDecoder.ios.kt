package coredevices.libmote.audio

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioCompressedBuffer
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterOutputStatus_EndOfStream
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioConverterOutputStatus_InputRanDry
import platform.AVFAudio.AVAudioConverterPrimeMethod_None
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatOpus
import platform.Foundation.NSError
import platform.posix.memcpy

private const val FRAME_48K = 960 // 20 ms
private const val OUT_CAPACITY = FRAME_48K * 50 // 1 s per convert call

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun decodeOpusPackets(packets: List<ByteArray>): DecodedPcm = withContext(Dispatchers.IO) {
    val out = ShortArrayBuilder(packets.size * FRAME_48K)
    memScoped {
        val asbd = alloc<AudioStreamBasicDescription>().apply {
            mSampleRate = OPUS_DECODE_RATE.toDouble()
            mFormatID = kAudioFormatOpus
            mFormatFlags = 0u
            mBytesPerPacket = 0u
            mFramesPerPacket = FRAME_48K.toUInt()
            mBytesPerFrame = 0u
            mChannelsPerFrame = 1u
            mBitsPerChannel = 0u
            mReserved = 0u
        }
        val inFormat = AVAudioFormat(streamDescription = asbd.ptr) ?: error("Opus input format rejected")
        val outFormat = AVAudioFormat(
            commonFormat = AVAudioPCMFormatInt16,
            sampleRate = OPUS_DECODE_RATE.toDouble(),
            channels = 1u,
            interleaved = true,
        )
        val converter = AVAudioConverter(fromFormat = inFormat, toFormat = outFormat) ?: error("no Opus decoder")
        // Raw packets carry no priming info; MemoDecoder trims the encoder's pre_skip itself.
        converter.primeMethod = AVAudioConverterPrimeMethod_None
        val inBuf = AVAudioCompressedBuffer(
            format = inFormat,
            packetCapacity = 1u,
            maximumPacketSize = packets.maxOf { it.size }.toLong(),
        )
        val outBuf = AVAudioPCMBuffer(pCMFormat = outFormat, frameCapacity = OUT_CAPACITY.toUInt())
            ?: error("could not allocate PCM buffer")
        val err = alloc<ObjCObjectVar<NSError?>>()
        var next = 0
        while (true) {
            outBuf.frameLength = 0u
            val status = converter.convertToBuffer(outBuf, err.ptr) { _, inStatus ->
                if (next >= packets.size) {
                    inStatus!!.pointed.value = AVAudioConverterInputStatus_EndOfStream
                    null
                } else {
                    val p = packets[next++]
                    p.usePinned { memcpy(inBuf.data, it.addressOf(0), p.size.toULong()) }
                    inBuf.byteLength = p.size.toUInt()
                    inBuf.packetCount = 1u
                    inBuf.packetDescriptions!!.pointed.apply {
                        mStartOffset = 0
                        mVariableFramesInPacket = 0u
                        mDataByteSize = p.size.toUInt()
                    }
                    inStatus!!.pointed.value = AVAudioConverterInputStatus_HaveData
                    inBuf
                }
            }
            if (status == AVAudioConverterOutputStatus_Error) {
                error("Opus decode failed: ${err.value?.localizedDescription}")
            }
            val frames = outBuf.frameLength.toInt()
            if (frames > 0) {
                val ch = outBuf.int16ChannelData?.get(0) ?: error("no int16 channel data")
                for (i in 0 until frames) out.add(ch[i])
            }
            if (status == AVAudioConverterOutputStatus_EndOfStream ||
                (status == AVAudioConverterOutputStatus_InputRanDry && next >= packets.size)
            ) break
        }
    }
    DecodedPcm(out.toArray(), OPUS_DECODE_RATE)
}
