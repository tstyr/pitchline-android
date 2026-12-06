package com.pitchline.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KaraokeOcrDeviceTest {
    @Test fun readsJapaneseScoreImageOrReportsUnavailableGoogleServices() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = File(context.cacheDir, "ocr-score-fixture.png")
        val ready = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        try {
            if (!ready) {
                val result = runCatching { readKaraokeImage(context, Uri.fromFile(image)) {} }
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Google Play"))
                android.util.Log.i("PitchlineBenchmark", "OCR: verified manual-entry fallback without Google Play services")
            } else {
                val bitmap = Bitmap.createBitmap(980, 440, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 54f
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                canvas.drawText("DAM 精密採点Ai", 60f, 95f, paint)
                canvas.drawText("総合点 93.125 点", 60f, 205f, paint)
                canvas.drawText("音程正確率 90%", 60f, 310f, paint)
                image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
                val result = readKaraokeImage(context, Uri.fromFile(image)) {}
                assertEquals(KaraokeService.DAM, result.service)
                assertEquals("93.125", result.total)
                assertEquals("90%", result.metrics[KaraokeMetric.PITCH])
                android.util.Log.i("PitchlineBenchmark", "OCR: inferred Japanese score fields from a rendered fixture on Android")
            }
        } finally {
            image.delete()
        }
    }
}
