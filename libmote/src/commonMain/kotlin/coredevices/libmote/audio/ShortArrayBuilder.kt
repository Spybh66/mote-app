package coredevices.libmote.audio

/** Growable ShortArray without boxing. */
internal class ShortArrayBuilder(initialCapacity: Int = 16_000) {
    private var data = ShortArray(initialCapacity.coerceAtLeast(16))
    var size: Int = 0
        private set

    fun add(s: Short) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = s
    }

    fun toArray(): ShortArray = data.copyOf(size)
}
