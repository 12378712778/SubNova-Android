package com.subnova.app.audio

class PrimitiveShortBuffer(initialCapacity: Int = 16000 * 6) {
    var data: ShortArray = ShortArray(initialCapacity)
        private set
    var size: Int = 0
        private set

    fun appendSingle(sample: Short) {
        ensureCapacity(size + 1)
        data[size++] = sample
    }

    fun append(src: ShortArray, offset: Int = 0, count: Int = src.size - offset) {
        if (count <= 0) return
        ensureCapacity(size + count)
        System.arraycopy(src, offset, data, size, count)
        size += count
    }

    fun clear() {
        size = 0
    }

    fun toShortArray(): ShortArray = data.copyOf(size)

    fun consumePrefix(consumed: Int) {
        if (consumed <= 0) return
        if (consumed >= size) {
            size = 0
            return
        }
        val remaining = size - consumed
        System.arraycopy(data, consumed, data, 0, remaining)
        size = remaining
    }

    fun keepTail(tailSamples: Int) {
        if (tailSamples <= 0) {
            size = 0
            return
        }
        if (size <= tailSamples) return
        val start = size - tailSamples
        System.arraycopy(data, start, data, 0, tailSamples)
        size = tailSamples
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= data.size) return
        var newCap = data.size * 2
        while (newCap < needed) newCap *= 2
        data = data.copyOf(newCap)
    }
}

object AudioUtils {
    const val SAMPLE_RATE = 16000

    fun computeMeanSquare(samples: ShortArray, offset: Int, count: Int): Long {
        if (count <= 1) return 0L
        var sumSq = 0L
        for (i in offset until offset + count) {
            val v = samples[i].toLong()
            sumSq += v * v
        }
        return sumSq / count
    }
}
