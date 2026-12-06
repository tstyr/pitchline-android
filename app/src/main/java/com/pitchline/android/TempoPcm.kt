package com.pitchline.android

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * WSOLA aligns successive source grains while keeping their local sample rate.
 * The affine clock defines grain positions and seeks. Only the overlaps search nearby samples.
 */
class TempoPcm(
    private val source: PcmSource,
    private val info: AudioInfo,
    private val outputRate: Int,
    private val clock: VocalSync,
) {
    private val hop = maxOf(16, outputRate / 50)
    private val search = maxOf(2, outputRate / 140)
    private val fade = FloatArray(hop) { (0.5 - 0.5 * cos(Math.PI * (it + 1) / (hop + 1))).toFloat() }
    private var previous: FloatArray? = null
    private var block = Long.MIN_VALUE
    private var mixed = FloatArray(hop * 2)

    fun read(first: Long, frames: Int): FloatArray {
        val output = FloatArray(frames * 2)
        var offset = 0
        while (offset < frames) {
            val index = first + offset
            val requested = index / hop
            if (requested != block) advance(requested)
            val within = (index % hop).toInt()
            val count = minOf(hop - within, frames - offset)
            mixed.copyInto(output, offset * 2, within * 2, (within + count) * 2)
            offset += count
        }
        return output
    }

    private fun advance(requested: Long) {
        val prior = if (block != Long.MIN_VALUE && requested == block + 1) previous
            else if (requested > 0) window(requested - 1, 0, 2 * hop) else null
        val candidates = window(requested, -search, 2 * hop + 2 * search)
        val displacement = if (prior == null) search else matchingOffset(prior, candidates)
        val grain = candidates.copyOfRange(displacement * 2, (displacement + 2 * hop) * 2)
        for (i in 0 until hop) for (channel in 0..1) {
            val next = grain[2 * i + channel]
            val lead = prior?.get(2 * (i + hop) + channel) ?: next
            mixed[2 * i + channel] = lead + (next - lead) * fade[i]
        }
        previous = grain
        block = requested
    }

    private fun window(index: Long, displacement: Int, count: Int): FloatArray {
        val start = clock.audioTime(index * hop.toDouble() / outputRate) * info.rate +
            displacement * info.rate.toDouble() / outputRate
        val increment = info.rate.toDouble() / outputRate
        val low = floor(start).toLong().coerceAtLeast(0)
        val high = (floor(start + increment * (count - 1)).toLong() + 2).coerceAtMost(info.frames)
        val result = FloatArray(count * 2)
        if (high <= low) return result
        val data = source.read(low, (high - low).toInt())
        for (i in 0 until count) {
            val frame = start + increment * i - low
            if (frame < 0 || frame >= high - low) continue
            val first = frame.toInt()
            val last = minOf(first + 1, (high - low - 1).toInt())
            for (channel in 0..1) {
                val c = minOf(channel, info.channels - 1)
                val a = data[first * info.channels + c]
                val b = data[last * info.channels + c]
                result[2 * i + channel] = a + (b - a) * (frame - first).toFloat()
            }
        }
        return result
    }

    private fun matchingOffset(prior: FloatArray, candidates: FloatArray): Int {
        val sampleStride = maxOf(1, outputRate / 6000)
        val lagStride = maxOf(1, outputRate / 12000)
        var bestLag = search
        var bestScore = 0.10
        var baseEnergy = 0.0
        for (i in 0 until hop step sampleStride) {
            val p = 2 * (hop + i)
            baseEnergy += prior[p] * prior[p] + prior[p + 1] * prior[p + 1]
        }
        if (baseEnergy < 0.00001) return search
        fun score(lag: Int) {
            var square = 0.0
            var product = 0.0
            for (i in 0 until hop step sampleStride) {
                val p = 2 * (hop + i)
                val q = 2 * (lag + i)
                square += candidates[q] * candidates[q] + candidates[q + 1] * candidates[q + 1]
                product += prior[p] * candidates[q] + prior[p + 1] * candidates[q + 1]
            }
            if (square <= 0.00001) return
            val correlation = product / sqrt(baseEnergy * square) - 0.09 * abs(lag - search) / search
            if (correlation > bestScore) { bestLag = lag; bestScore = correlation }
        }
        for (lag in 0..2 * search step lagStride) score(lag)
        val coarse = bestLag
        for (lag in maxOf(0, coarse - lagStride + 1)..minOf(2 * search, coarse + lagStride - 1)) score(lag)
        return bestLag
    }
}
