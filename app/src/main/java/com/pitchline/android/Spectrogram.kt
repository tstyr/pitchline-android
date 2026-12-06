package com.pitchline.android

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.roundToLong

const val SPECTRUM_LOW_HZ = 80f
const val SPECTRUM_HIGH_HZ = 8000f
private const val BANDS = 104
private const val BACKGROUND = 0xff15171c.toInt()

fun spectrogramBandPosition(hz: Float): Float =
    (ln(hz / SPECTRUM_LOW_HZ) / ln(SPECTRUM_HIGH_HZ / SPECTRUM_LOW_HZ)).coerceIn(0f, 1f)

data class SpectrogramTile(val origin: Double, val duration: Double, val columns: Int)

data class SpectrogramLane(val color: Int, val bitmap: ImageBitmap)

data class SpectrogramFrame(val tile: SpectrogramTile, val lanes: List<SpectrogramLane>)

class SpectrogramCache {
    private data class Key(val path: String, val tile: SpectrogramTile, val clock: VocalSync, val color: Int)
    private val images = LruCache<Key, ImageBitmap>(12)

    suspend fun get(file: File, info: AudioInfo, tile: SpectrogramTile, sync: VocalSync, color: Int): SpectrogramLane {
        val clock = VocalSync(offset = sync.offset, ratio = sync.ratio)
        val key = Key(file.path, tile, clock, color)
        val image = images.get(key) ?: makeSpectrogram(file, info, tile, clock, color).also { images.put(key, it) }
        return SpectrogramLane(color, image)
    }
}

private suspend fun makeSpectrogram(
    file: File, info: AudioInfo, tile: SpectrogramTile, clock: VocalSync, color: Int,
): ImageBitmap {
    val context = currentCoroutineContext()
    val width = tile.columns
    val pixels = IntArray(width * BANDS) { BACKGROUND }
    val window = (info.rate * 0.048).roundToInt()
    val padded = FloatArray(window * info.channels)
    val bounds = FloatArray(BANDS + 1) { index ->
        (SPECTRUM_LOW_HZ * exp(ln(SPECTRUM_HIGH_HZ / SPECTRUM_LOW_HZ).toDouble() * index / BANDS)).toFloat()
    }
    PcmReader(file, info.channels).use { reader ->
        for (x in 0 until width) {
            context.ensureActive()
            val time = clock.audioTime(tile.origin + (x + 0.5) * tile.duration / width)
            if (time < 0 || time >= info.seconds) continue
            val from = (time * info.rate).roundToLong() - window / 2
            val start = from.coerceAtLeast(0)
            val end = minOf(info.frames, from + window)
            if (end <= start) continue
            val input = reader.read(start, (end - start).toInt())
            val audio = if (input.size == padded.size) input else {
                padded.fill(0f)
                input.copyInto(padded, ((start - from) * info.channels).toInt())
                padded
            }
            val bins = NativeDsp.magnitudeSpectrum(audio, info.channels)
            val binHz = info.rate.toFloat() / ((bins.size - 1) * 2)
            for (y in 0 until BANDS) {
                val first = (bounds[y] / binHz).toInt().coerceAtLeast(1)
                val last = minOf(ceil(bounds[y + 1] / binHz).toInt(), bins.lastIndex)
                var peak = 0f
                for (i in first..last) peak = maxOf(peak, bins[i])
                val intensity = ((20 * log10(peak.coerceAtLeast(0.0001f)) + 76) / 67).coerceIn(0f, 1f)
                pixels[(BANDS - 1 - y) * width + x] = spectrumColor(color, intensity)
            }
        }
    }
    return Bitmap.createBitmap(pixels, width, BANDS, Bitmap.Config.ARGB_8888).asImageBitmap()
}

private fun spectrumColor(color: Int, level: Float): Int {
    var result = 0xff000000.toInt()
    for (shift in 0..16 step 8) {
        val dark = (BACKGROUND ushr shift) and 255
        val tint = (color ushr shift) and 255
        val channel = if (level < 0.82f) dark + (tint - dark) * level / 0.82f
            else tint + (255 - tint) * (level - 0.82f) / 0.18f
        result = result or (channel.roundToInt().coerceIn(0, 255) shl shift)
    }
    return result
}
