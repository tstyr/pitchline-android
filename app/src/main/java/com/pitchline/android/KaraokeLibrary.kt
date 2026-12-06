package com.pitchline.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

@Serializable
enum class KaraokeService(val label: String) { DAM("DAM"), JOYSOUND("JOYSOUND"), OTHER("その他") }

@Serializable
enum class KaraokeMetric(val label: String) {
    AVERAGE("全国平均"), PITCH("音程正確率"), EXPRESSION("表現力"), DYNAMICS("抑揚"),
    STABILITY("安定性"), LISTENING("聴感"), SUSTAIN("ロングトーン"), VIBRATO("ビブラート"),
}

@Serializable
data class KaraokeScore(
    val id: String = UUID.randomUUID().toString(),
    val song: String = "",
    val date: String = LocalDate.now().toString(),
    val service: KaraokeService = KaraokeService.DAM,
    val mode: String = "",
    val total: Double = 0.0,
    val metrics: Map<KaraokeMetric, String> = emptyMap(),
    val imageKey: String? = null,
)

private class KaraokeStore(private val context: Context) {
    private val directory = File(context.filesDir, "karaoke").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    fun recent(): List<KaraokeScore> = directory.listFiles { file -> file.extension == "json" }.orEmpty()
        .mapNotNull { runCatching { json.decodeFromString<KaraokeScore>(it.readText()) }.getOrNull() }
        .sortedByDescending(KaraokeScore::date)

    private fun image(key: String): File {
        require(UUID.fromString(key).toString() == key)
        return File(directory, "score-$key.image")
    }

    fun imageUri(key: String): Uri = Uri.fromFile(image(key))

    fun bitmap(key: String): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(image(key))) { decoder, info, _ ->
            val size = info.size
            val factor = minOf(1.0, 1080.0 / maxOf(size.width, size.height))
            decoder.setTargetSize(maxOf(1, (size.width * factor).roundToInt()), maxOf(1, (size.height * factor).roundToInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (_: java.io.IOException) {
        null
    }

    fun save(old: KaraokeScore, score: KaraokeScore, selected: Uri?, remove: Boolean) {
        val key = selected?.let { UUID.randomUUID().toString() }
        val stagedImage = key?.let(::image)
        var complete = false
        try {
            if (selected != null && key != null && stagedImage != null) {
                val input = context.contentResolver.openInputStream(selected) ?: error("採点画像を開けません")
                input.use { source ->
                    stagedImage.outputStream().use { target ->
                        val buffer = ByteArray(32768)
                        var size = 0L
                        while (true) {
                            val read = source.read(buffer)
                            if (read < 0) break
                            size += read
                            require(size <= 32 * 1024 * 1024) { "採点画像は32 MB以内で選んでください" }
                            target.write(buffer, 0, read)
                        }
                    }
                }
                require(bitmap(key) != null) { "採点画像の形式を読み込めません" }
            }
            val next = score.copy(imageKey = key ?: old.imageKey.takeUnless { remove })
            val file = AtomicFile(File(directory, "${score.id}.json"))
            val stream = file.startWrite()
            try {
                stream.write(json.encodeToString(next).toByteArray())
                file.finishWrite(stream)
                complete = true
            } catch (error: Throwable) {
                file.failWrite(stream)
                throw error
            }
            if (old.imageKey != next.imageKey) old.imageKey?.let { image(it).delete() }
        } finally {
            if (!complete) stagedImage?.delete()
        }
    }

    fun delete(score: KaraokeScore) {
        AtomicFile(File(directory, "${score.id}.json")).delete()
        score.imageKey?.let { image(it).delete() }
    }
}

@Composable
fun KaraokeLibrary() {
    val context = LocalContext.current
    val store = remember(context) { KaraokeStore(context) }
    val scope = rememberCoroutineScope()
    var revision by remember { mutableStateOf(0) }
    val scores by produceState(emptyList<KaraokeScore>(), revision, store) {
        value = withContext(Dispatchers.IO) { store.recent() }
    }
    var editing by remember { mutableStateOf<KaraokeScore?>(null) }
    var viewing by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<KaraokeScore?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("カラオケ採点", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            Button(onClick = { error = null; editing = KaraokeScore() }, enabled = !busy) { Text("記録を追加") }
        }
        if (scores.isEmpty()) Text("採点記録はまだありません。", style = MaterialTheme.typography.bodySmall)
        for ((group, entries) in scores.groupBy { it.service to it.mode }) {
            Text("${group.first.label}  ·  ${group.second}", style = MaterialTheme.typography.titleSmall)
            for (score in entries) {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text(score.song, style = MaterialTheme.typography.titleMedium)
                        Text(score.date, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("${"%.3f".format(score.total)} 点", style = MaterialTheme.typography.titleMedium)
                }
                if (score.metrics.isNotEmpty()) {
                    Text(score.metrics.entries.joinToString("  ·  ") { "${it.key.label} ${it.value}" },
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    score.imageKey?.let { id -> TextButton(onClick = { viewing = id }) { Text("採点画像") } }
                    TextButton(onClick = { error = null; editing = score }, enabled = !busy) { Text("編集") }
                    TextButton(onClick = { removing = score }, enabled = !busy) { Text("削除") }
                }
            }
        }
    }
    editing?.let { old ->
        KaraokeEntry(old, busy, error, old.imageKey?.let(store::imageUri), { editing = null; error = null }) { next, photo, remove ->
            busy = true
            error = null
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { store.save(old, next, photo, remove) }
                    revision++
                    editing = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "採点記録を保存できません"
                } finally {
                    busy = false
                }
            }
        }
    }
    viewing?.let { photo ->
        val bitmap by produceState<Bitmap?>(null, photo) { value = withContext(Dispatchers.IO) { store.bitmap(photo) } }
        AlertDialog(onDismissRequest = { viewing = null }, title = { Text("採点画像") },
            text = { bitmap?.let { Image(it.asImageBitmap(), "採点結果", Modifier.fillMaxWidth().heightIn(max = 480.dp)) } },
            confirmButton = { TextButton(onClick = { viewing = null }) { Text("閉じる") } })
    }
    removing?.let { score ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("採点記録を削除しますか？") },
            text = { Text("${score.song}  ${score.date}") }, confirmButton = { TextButton(onClick = {
                removing = null
                scope.launch {
                    withContext(Dispatchers.IO) { store.delete(score) }
                    revision++
                }
            }) { Text("削除") } }, dismissButton = { TextButton({ removing = null }) { Text("キャンセル") } })
    }
}

@Composable
private fun KaraokeEntry(
    score: KaraokeScore, busy: Boolean, error: String?, savedImage: Uri?, close: () -> Unit,
    save: (KaraokeScore, Uri?, Boolean) -> Unit,
) {
    var service by remember(score) { mutableStateOf(score.service) }
    var song by remember(score) { mutableStateOf(score.song) }
    var date by remember(score) { mutableStateOf(score.date) }
    var mode by remember(score) { mutableStateOf(score.mode) }
    var total by remember(score) { mutableStateOf(score.total.takeIf { score.song.isNotEmpty() }?.toString().orEmpty()) }
    var image by remember(score) { mutableStateOf<Uri?>(null) }
    var remove by remember(score) { mutableStateOf(false) }
    var validation by remember(score) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ocrStatus by remember(score) { mutableStateOf<String?>(null) }
    var draft by remember(score) { mutableStateOf<KaraokeOcrDraft?>(null) }
    var ocrError by remember(score) { mutableStateOf<String?>(null) }
    val metrics = remember(score) { mutableStateMapOf<KaraokeMetric, String>().apply { putAll(score.metrics) } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) {
            image = it
            remove = false
            draft = null
            ocrError = null
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("採点記録") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MenuField("採点機種", service.label, KaraokeService.entries, KaraokeService::label) { service = it }
            ScoreField("曲名", song, tag = "karaoke-song") { song = it }
            ScoreField("採点日 YYYY-MM-DD", date) { date = it }
            ScoreField("採点モード", mode, tag = "karaoke-mode") { mode = it }
            ScoreField("総合点", total, KeyboardType.Decimal, "karaoke-total") { total = it }
            KaraokeMetric.entries.forEach { metric -> ScoreField(metric.label, metrics[metric].orEmpty()) { metrics[metric] = it } }
            TextButton(onClick = { picker.launch(arrayOf("image/*")) }, enabled = !busy && ocrStatus == null) {
                Text(if (image != null) "採点画像を選択済み" else "採点画像を選ぶ")
            }
            if (image != null || (savedImage != null && !remove)) {
                val picture = image ?: savedImage
                TextButton(onClick = {
                    if (picture != null) {
                        ocrStatus = "OCRを準備中…"
                        ocrError = null
                        scope.launch {
                            try {
                                draft = readKaraokeImage(context, picture) { ocrStatus = it }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                ocrError = failure.message ?: "画像から採点を読み取れません。"
                            } finally {
                                ocrStatus = null
                            }
                        }
                    }
                }, enabled = !busy && ocrStatus == null, modifier = Modifier.testTag("karaoke-ocr")) {
                    Text("画像から読み取る")
                }
                TextButton(onClick = { image = null; remove = true; draft = null }, enabled = !busy && ocrStatus == null) {
                    Text("画像を外す")
                }
            }
            ocrStatus?.let { Text(it) }
            ocrError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            (error ?: validation)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = {
        TextButton(enabled = !busy && ocrStatus == null, onClick = {
            val points = total.replace(',', '.').toDoubleOrNull()
            if (song.isBlank() || mode.isBlank() || points == null || points !in 0.0..100.0 ||
                runCatching { LocalDate.parse(date) }.isFailure) {
                validation = "曲名・採点日・モード・総合点（0〜100）を確認してください。"
            } else {
                validation = null
                save(score.copy(song = song.trim(), date = date, mode = mode.trim(), service = service, total = points,
                    metrics = metrics.mapValues { it.value.trim() }.filterValues(String::isNotEmpty)), image, remove)
            }
        }) { Text(if (busy) "保存中…" else "保存") }
    }, dismissButton = { TextButton(close, enabled = !busy) { Text("キャンセル") } })
    draft?.let { candidate ->
        AlertDialog(onDismissRequest = { draft = null }, title = { Text("採点画像の読み取り結果") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    candidate.service?.let { Text(it.label) }
                    candidate.song?.let { Text("曲名  $it") }
                    candidate.mode?.let { Text("モード  $it") }
                    candidate.date?.let { Text("日付  $it") }
                    candidate.total?.let { Text("総合点  $it") }
                    candidate.metrics.forEach { (key, value) -> Text("${key.label}  $value") }
                    if (!candidate.hasValues) Text("採点項目の候補を特定できませんでした。")
                    HorizontalDivider()
                    Text(candidate.recognized, style = MaterialTheme.typography.bodySmall)
                }
            }, confirmButton = {
                TextButton(enabled = candidate.hasValues, onClick = {
                    candidate.service?.let { service = it }
                    candidate.song?.let { song = it }
                    candidate.mode?.let { mode = it }
                    candidate.date?.let { date = it }
                    candidate.total?.let { total = it }
                    metrics.putAll(candidate.metrics)
                    draft = null
                }) { Text("入力欄に反映") }
            }, dismissButton = { TextButton({ draft = null }) { Text("閉じる") } })
    }

}

@Composable
private fun ScoreField(
    label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, tag: String? = null, set: (String) -> Unit,
) {
    val modifier = Modifier.fillMaxWidth()
    OutlinedTextField(value, set, if (tag == null) modifier else modifier.testTag(tag), singleLine = true, label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}
