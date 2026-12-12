package coredevices.libmote.protocol

/** CRC-32/ISO-HDLC (zlib `crc32`), as the device computes it over a whole memo file. */
object Crc32 {
    private val table = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) (0xEDB88320.toInt() xor (c ushr 1)) else (c ushr 1) }
        c
    }

    fun of(data: ByteArray, from: Int = 0, to: Int = data.size): UInt {
        var c = -1
        for (i in from until to) {
            c = table[(c xor data[i].toInt()) and 0xFF] xor (c ushr 8)
        }
        return c.inv().toUInt()
    }
}
