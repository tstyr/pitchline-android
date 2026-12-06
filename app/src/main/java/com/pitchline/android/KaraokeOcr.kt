package com.pitchline.android

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import java.text.Normalizer
import java.time.LocalDate
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class KaraokeOcrDraft(
    val service: KaraokeService?,
    val song: String?,
    val mode: String?,
    val date: String?,
    val total: String?,
    val metrics: Map<KaraokeMetric, String>,
    val recognized: String,
) {
    val hasValues get() = service != null || song != null || mode != null || date != null || total != null || metrics.isNotEmpty()
}

private val scoreNumber = """(?<![\d.,])(?:100(?:[.,]0{1,3})?|[0-9]{1,2}(?:[.,][0-9]{1,3})?)(?![\d.,])"""
private val scoreLabels = mapOf(
    KaraokeMetric.AVERAGE to "全国平均(?:点)?",
    KaraokeMetric.PITCH to "音程正確率|音程正答率",
    KaraokeMetric.EXPRESSION to "表現力",
    KaraokeMetric.DYNAMICS to "抑揚",
    KaraokeMetric.STABILITY to "安定性",
    KaraokeMetric.LISTENING to "聴感",
    KaraokeMetric.SUSTAIN to "ロングトーン",
    KaraokeMetric.VIBRATO to "ビブラート",
)

fun parseKaraokeOcr(text: String): KaraokeOcrDraft {
    val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).replace("\r\n", "\n")
    fun after(label: String): String? = Regex(
        "(?:^|\\s)(?:$label)[ \\t:：]*(?:\\n[ \\t]*)?($scoreNumber)(?:[ \\t]*([点%]))?",
        RegexOption.MULTILINE,
    ).find(normalized)?.let { match ->
        val value = match.groupValues[1].replace(',', '.')
        value + match.groupValues[2].takeIf { it == "%" }.orEmpty()
    }
    val mode = Regex("""精密採点(?:Ai(?: Heart)?|DX[- ]?G|DX)?|分析採点(?:AI(?:\+)?|マスター)?|全国採点(?:GP)?""",
        RegexOption.IGNORE_CASE).find(normalized)?.value
    val service = when {
        Regex("""\bJOYSOUND\b|分析採点""", RegexOption.IGNORE_CASE).containsMatchIn(normalized) -> KaraokeService.JOYSOUND
        Regex("""\bDAM\b|精密採点""", RegexOption.IGNORE_CASE).containsMatchIn(normalized) -> KaraokeService.DAM
        else -> null
    }
    val song = Regex("""(?m)^[ \t]*(?:楽曲名|曲名)[ \t]*(?:[:：][ \t]*|\n)([^\n]{1,100})""")
        .find(normalized)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
    val date = Regex("""(20\d{2})[./年-](\d{1,2})[./月-](\d{1,2})日?""").find(normalized)?.let {
        val (_, year, month, day) = it.groupValues
        runCatching { LocalDate.of(year.toInt(), month.toInt(), day.toInt()).toString() }.getOrNull()
    }
    val total = after("総合(?:得点|点|スコア)|得点|スコア")
        ?: Regex("""(?m)^[ \t]*([0-9]{2}(?:[.,][0-9]{3})|100[.,]000)[ \t]*点[ \t]*$""")
            .findAll(normalized).map { it.groupValues[1].replace(',', '.') }.distinct().toList().singleOrNull()
    val metrics = scoreLabels.mapNotNull { (metric, label) -> after(label)?.let { metric to it } }.toMap()
    return KaraokeOcrDraft(service, song, mode, date, total?.removeSuffix("%"), metrics, normalized.take(3000))
}

fun hasKaraokeOcrSupport(context: Context): Boolean =
    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

suspend fun readKaraokeImage(context: Context, uri: Uri, status: (String) -> Unit): KaraokeOcrDraft {
    require(hasKaraokeOcrSupport(context)) {
        "画像OCRにはGoogle Play開発者サービスが必要です。採点項目は手動でも入力できます。"
    }
    val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    try {
        val installer = ModuleInstall.getClient(context)
        if (!installer.areModulesAvailable(recognizer).await().areModulesAvailable()) {
            status("日本語OCRモデルを準備中…")
            val available = withTimeoutOrNull(60_000) {
                installer.installModules(ModuleInstallRequest.newBuilder().addApi(recognizer).build()).await()
                while (!installer.areModulesAvailable(recognizer).await().areModulesAvailable()) delay(800)
                true
            }
            require(available == true) { "OCRモデルの準備に時間がかかっています。取得後に再試行できます。" }
        }
        status("採点画像を読み取り中…")
        val bitmap = withContext(Dispatchers.IO) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val size = info.size
                val scale = minOf(1.0, 2200.0 / maxOf(size.width, size.height))
                decoder.setTargetSize(maxOf(1, (size.width * scale).roundToInt()), maxOf(1, (size.height * scale).roundToInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
        return parseKaraokeOcr(recognizer.process(InputImage.fromBitmap(bitmap, 0)).await().text)
    } finally {
        recognizer.close()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
    addOnFailureListener { if (continuation.isActive) continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.cancel() }
}
