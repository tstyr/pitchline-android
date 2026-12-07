package com.pitchline.android

/** Keep visible extrema in time order and split each path at every missing sample. */
internal inline fun decimateCurve(
    first: Int, last: Int, bucket: Int, valueAt: (Int) -> Float,
    emit: (index: Int, value: Float, newRun: Boolean) -> Unit,
) {
    var continues = false
    var index = first
    while (index <= last) {
        val end = minOf(last + 1, index + bucket)
        while (index < end) {
            val value = valueAt(index)
            if (!value.isFinite()) {
                continues = false
                index++
                continue
            }
            val start = index++
            var low = start
            var high = start
            var min = value
            var max = value
            var previous = value
            while (index < end) {
                val next = valueAt(index)
                if (!next.isFinite()) break
                if (next < min) { min = next; low = index }
                if (next > max) { max = next; high = index }
                previous = next
                index++
            }
            emit(start, value, !continues)
            val tail = index - 1
            if (low != high) {
                if (low in start + 1 until tail && low < high) emit(low, min, false)
                if (high in start + 1 until tail) emit(high, max, false)
                if (low in start + 1 until tail && low > high) emit(low, min, false)
            }
            if (tail != start) emit(tail, previous, false)
            continues = true
        }
    }
}
