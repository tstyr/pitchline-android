package com.pitchline.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

@Composable
fun TakeDetailsDialog(track: VocalTrack, close: () -> Unit, save: (TakeDetails) -> Unit) {
    val original = track.details
    var date by remember { mutableStateOf(original.recordedOn) }
    var keyChange by remember { mutableStateOf(original.keyChange?.toString().orEmpty()) }
    var processedKey by remember { mutableStateOf(original.processedKeyChange?.toString().orEmpty()) }
    var microphone by remember { mutableStateOf(original.microphone) }
    var environment by remember { mutableStateOf(original.surroundings) }
    var separation by remember { mutableStateOf(original.separation) }
    var rating by remember { mutableStateOf(original.selfRating?.toString().orEmpty()) }
    var memo by remember { mutableStateOf(original.memo) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("テイクの記録条件") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            DetailField("録音日 YYYY-MM-DD", date) { date = it }
            DetailField("歌唱時のキー変更（半音）", keyChange, KeyboardType.Decimal) { keyChange = it }
            DetailField("後加工のキー変更（半音）", processedKey, KeyboardType.Decimal) { processedKey = it }
            DetailField("マイク", microphone) { microphone = it }
            DetailField("録音環境", environment) { environment = it }
            MenuField("分離処理", separation.label, SeparationUsed.entries, SeparationUsed::label) { separation = it }
            DetailField("自己評価（1〜5）", rating, KeyboardType.Number) { rating = it }
            OutlinedTextField(memo, { memo = it }, Modifier.fillMaxWidth(), label = { Text("メモ") }, maxLines = 4)
            if (error) Text("録音日、キー変更（±24）、自己評価（1〜5）を確認してください。",
                color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(onClick = {
            val key = keyChange.trim().toIntOrNull()
            val post = processedKey.trim().toIntOrNull()
            val personal = rating.trim().toIntOrNull()
            if ((date.isNotBlank() && runCatching { LocalDate.parse(date.trim()) }.isFailure) ||
                (keyChange.isNotBlank() && (key == null || key !in -24..24)) ||
                (processedKey.isNotBlank() && (post == null || post !in -24..24)) ||
                (rating.isNotBlank() && (personal == null || personal !in 1..5))) {
                error = true
            } else save(TakeDetails(date.trim(), key, post, microphone.trim(), environment.trim(), separation, personal, memo.trim()))
        }) { Text("保存") }
    }, dismissButton = { TextButton(close) { Text("閉じる") } })
}

@Composable
private fun DetailField(label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, set: (String) -> Unit) {
    OutlinedTextField(value, set, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}

private enum class GrowthMetric(val label: String, val unit: String) {
    PITCH("音程差", "cent"), MOTION("音程移動差", "cent/秒"), SUSTAIN("持続音の揺れ", "cent"),
    RANGE("実用音域", ""), TONE("音色（重心）", "Hz"), MIDI("MIDI一致率", "%"), TRAINING("練習の正答率", "%"),
}

@Composable
fun GrowthDialog(editor: EditorState, model: MainModel, close: () -> Unit) {
    val project = editor.project
    val baseline = editor.comparison.baselineTakeId
    val configuration = editor.comparison.growthReferenceSource
    val context = LocalContext.current
    val practice = remember(project.id) { loadPracticeResults(context, project.id) }
    var metric by remember { mutableStateOf(GrowthMetric.PITCH) }
    var error by remember { mutableStateOf<String?>(null) }
    val report by produceState<GrowthReport?>(null, project.id, project.source, editor.comparison.tracks,
        editor.comparison.correctMelodyId, configuration) {
        value = null
        error = null
        try {
            value = model.growth(editor)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "成長記録を開けません"
        }
    }
    val metrics = GrowthMetric.entries.filter { it != GrowthMetric.MIDI || editor.comparison.correctMelodyId != null }
    val active = metric.takeIf { it in metrics } ?: GrowthMetric.PITCH
    AlertDialog(onDismissRequest = close, title = { Text("成長記録") }, text = {
        Column(Modifier.heightIn(max = 540.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(project.name, style = MaterialTheme.typography.titleSmall)
            report?.let { data ->
                Text("比較基準  ${data.reference}", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    model.updateComparison { it.copy(growthReferenceSource = if (configuration == null) project.source else null) }
                }) { Text(if (configuration == null) "この編集ソースを基準に固定" else "基準音源の固定を解除") }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                metrics.forEach { item ->
                    FilterChip(item == active, { metric = item }, label = { Text(item.label) })
                }
            }
            val rows = report?.rows.orEmpty()
            when {
                active == GrowthMetric.TRAINING -> {
                    if (practice.isEmpty()) Text("この楽曲の練習記録はまだありません。")
                    else {
                        val values = practice.map { 100.0 * it.correct / it.attempts }
                        GrowthPlot(values, emptyList(), List(values.size) { referenceColor }, forcePercent = true)
                        practice.takeLast(10).asReversed().forEach {
                            Text("${it.date}  ${it.correct}/${it.attempts} 正解")
                        }
                    }
                }
                error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                report == null -> Text("各テイクの解析値を集計中…")
                rows.isEmpty() -> Text("比較に自分の歌唱または過去のテイクを追加してください。")
                else -> {
                    val values = rows.map { row ->
                        val value = row.values
                        when (active) {
                            GrowthMetric.PITCH -> value.pitchError
                            GrowthMetric.MOTION -> value.motionError
                            GrowthMetric.SUSTAIN -> value.sustainVariation
                            GrowthMetric.RANGE -> value.lowMidi
                            GrowthMetric.TONE -> value.toneHz
                            GrowthMetric.MIDI -> value.midiAccuracy
                            GrowthMetric.TRAINING -> null
                        }
                    }
                    val high = if (active == GrowthMetric.RANGE) rows.map { it.values.highMidi } else emptyList()
                    if (values.any { it != null }) {
                        GrowthPlot(values, high, rows.map { Color(it.track.color) }, active == GrowthMetric.MIDI)
                    } else Text("この項目の比較に十分なフレームがありません。")
                    if (active == GrowthMetric.MIDI) Text("確定済みMIDIの有声フレームを分母にした±50 centの一致率です。")
                    val fixed = rows.firstOrNull { it.track.id == baseline }
                    rows.forEachIndexed { index, row ->
                        HorizontalDivider()
                        val value = values[index]
                        val track = row.track
                        Text("${row.date}${if (track.details.recordedOn.isBlank()) "（追加日）" else ""}  ${track.name}",
                            style = MaterialTheme.typography.titleSmall)
                        val result = when {
                            value == null -> "算出なし"
                            active == GrowthMetric.RANGE -> "${noteName(value.roundToInt())} – ${high[index]?.let { noteName(it.roundToInt()) }.orEmpty()}"
                            else -> "${String.format(Locale.ROOT, "%.1f", value)} ${active.unit}"
                        }
                        Text("$result  ·  ${row.engine.label}", style = MaterialTheme.typography.bodySmall)
                        if (active == GrowthMetric.MIDI) row.values.midiCoverage?.let {
                            Text("対応する録音の有声カバー率 ${it.roundToInt()}%", style = MaterialTheme.typography.bodySmall)
                        }
                        val details = track.details
                        Text(listOfNotNull(details.microphone.ifBlank { null }, details.surroundings.ifBlank { null },
                            details.keyChange?.let { "歌唱キー $it" }, details.processedKeyChange?.let { "後加工キー $it" },
                            "分離 ${details.separation.label}").joinToString("  ·  "), style = MaterialTheme.typography.bodySmall)
                        if (fixed != null && fixed.track.id != track.id && differentConditions(fixed, row)) {
                            Text("基準テイクと録音条件・解析エンジンが異なるか未記録です。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = {
                            model.updateComparison { it.copy(baselineTakeId = track.id.takeUnless { id -> id == baseline }) }
                        }) { Text(if (track.id == baseline) "基準テイクの固定を解除" else "基準テイクに固定") }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(close, modifier = Modifier.testTag("close-growth")) { Text("閉じる") } })
}

private fun differentConditions(a: GrowthRow, b: GrowthRow): Boolean {
    val x = a.track.details
    val y = b.track.details
    return a.engine != b.engine || x.microphone.isBlank() || y.microphone.isBlank() ||
        x.surroundings.isBlank() || y.surroundings.isBlank() || x.keyChange == null || y.keyChange == null ||
        x.processedKeyChange == null || y.processedKeyChange == null || x.separation == SeparationUsed.UNKNOWN ||
        x.microphone != y.microphone || x.surroundings != y.surroundings || x.keyChange != y.keyChange ||
        x.processedKeyChange != y.processedKeyChange || x.separation != y.separation
}

@Composable
private fun GrowthPlot(values: List<Double?>, high: List<Double?>, colors: List<Color>, forcePercent: Boolean) {
    val samples = (values + high).filterNotNull()
    if (samples.isEmpty()) return
    val lower = if (forcePercent) 0.0 else floor(samples.min())
    val upper = if (forcePercent) 100.0 else ceil(samples.max()).coerceAtLeast(lower + 1)
    val grid = MaterialTheme.colorScheme.outlineVariant
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(lower.toInt().toString(), style = MaterialTheme.typography.labelSmall)
        Text(upper.toInt().toString(), style = MaterialTheme.typography.labelSmall)
    }
    Canvas(Modifier.fillMaxWidth().height(104.dp)) {
        val margin = 9.dp.toPx()
        for (j in 0..4) {
            val y = margin + (size.height - 2 * margin) * j / 4
            drawLine(grid, Offset(margin, y), Offset(size.width - margin, y))
        }
        fun y(value: Double) = (margin + (upper - value) / (upper - lower) * (size.height - 2 * margin)).toFloat()
        values.forEachIndexed { i, value ->
            if (value == null) return@forEachIndexed
            val x = if (values.size == 1) size.width / 2 else margin + i * (size.width - 2 * margin) / (values.size - 1)
            val color = colors[i]
            high.getOrNull(i)?.let { drawLine(color, Offset(x, y(value)), Offset(x, y(it)), 3.dp.toPx()) }
            drawCircle(color, 4.dp.toPx(), Offset(x, y(value)))
        }
    }
}
