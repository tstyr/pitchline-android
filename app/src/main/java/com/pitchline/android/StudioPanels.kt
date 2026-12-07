package com.pitchline.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.log10
import kotlin.math.roundToInt

val referenceColor = Color(0xFF7AD7C3)

@Composable
fun AnalysisBar(editor: EditorState, model: MainModel, enabled: Boolean, selection: IntRange?) {
    val analysis = editor.inspection ?: editor.analysis
    val rate = editor.project.info.rate
    val summary by produceState<PitchSummary?>(null, analysis, rate) {
        value = withContext(Dispatchers.Default) { summarizePitch(analysis, rate) }
    }
    var show by remember { mutableStateOf(false) }
    var confirmModel by remember { mutableStateOf<PitchEngine?>(null) }
    var spectrumTime by remember { mutableStateOf<Double?>(null) }
    var phrase by remember { mutableStateOf<MarkedPhrase?>(null) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            MenuField("F0", analysis.engine.label, PitchEngine.entries, PitchEngine::label) {
                if (enabled) {
                    if (it.usesRmvpe && !model.canInspectRmvpe(it)) confirmModel = it
                    else model.inspect(it)
                }
            }
        }
        TextButton(onClick = { show = true }, enabled = summary != null) {
            Text(summary?.let { "${noteName(midi(it.practicalLow).roundToInt())}–${noteName(midi(it.practicalHigh).roundToInt())}  ·  詳細" }
                ?: "有声区間なし")
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton(onClick = { spectrumTime = model.position.value.toDouble() / rate }, enabled = enabled) {
            Text("再生位置の音響特徴")
        }
        TextButton(onClick = { phrase = focusedPhrase(editor, model.position.value, selection) }, enabled = enabled) {
            Text("フレーズ分析")
        }
    }
    phrase?.let { bounds -> PhraseDialog(editor, null, bounds, model) { phrase = null } }
    spectrumTime?.let { time -> SpectrumDialog(editor, null, time, model) { spectrumTime = null } }
    confirmModel?.let { engine ->
        RmvpeConfirmation({ confirmModel = null }) {
            confirmModel = null
            model.inspect(engine)
        }
    }
    val stats = summary
    if (show && stats != null) {
        AlertDialog(onDismissRequest = { show = false }, title = { Text("F0 推定結果") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(analysis.engine.label)
                    Text("推定最低音  ${formatPitch(stats.lowest)}")
                    Text("推定最高音  ${formatPitch(stats.highest)}")
                    Text("実用音域（5–95%）  ${formatPitch(stats.practicalLow)} – ${formatPitch(stats.practicalHigh)}")
                    Text("有声  ${timeLabel(stats.voicedSeconds, true)}")
                    val confidenceLabel = if (analysis.engine.usesRmvpe) "追跡スコア" else "周期性"
                    Text("$confidenceLabel の中央値  ${(stats.medianConfidence * 100).roundToInt()}%")
                    Text("分離・残響・ピッチ補正は推定結果に影響します。")
                }
            }, confirmButton = { TextButton({ show = false }) { Text("閉じる") } })
    }
}

private fun formatPitch(hz: Float) = "${noteName(midi(hz).roundToInt())}  ${"%.1f".format(hz)} Hz"

@Composable
fun ComparisonBar(
    session: Session, editor: EditorState, model: MainModel, enabled: Boolean, import: (TrackRole) -> Unit, train: (PracticeSeed) -> Unit,
) {
    val comparison = editor.comparison
    val selected = comparison.tracks.firstOrNull { it.id == session.selectedTrack }
    var add by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf("") }
    var findings by remember { mutableStateOf(false) }
    var growth by remember { mutableStateOf(false) }
    var spectrumTime by remember { mutableStateOf<Double?>(null) }
    var phrase by remember { mutableStateOf<MarkedPhrase?>(null) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { add = true }, enabled = enabled, modifier = Modifier.testTag("add-vocal-track")) { Text("＋ 音源") }
        TextButton(onClick = { growth = true }, enabled = enabled, modifier = Modifier.testTag("open-growth")) { Text("成長記録") }
        TextButton(onClick = { phrase = focusedPhrase(editor, model.position.value, session.loopRange) }, enabled = enabled) {
            Text("フレーズ")
        }
        FilterChip(false, { settings = "base" }, label = { Text("A  基準") }, enabled = enabled,
            leadingIcon = { ColorDot(referenceColor) })
        comparison.tracks.forEach { track ->
            FilterChip(track.id == selected?.id, {
                if (track.id == selected?.id) settings = track.id else model.selectTrack(track.id)
            }, label = { Text(track.name.take(24), maxLines = 1, overflow = TextOverflow.Ellipsis) }, enabled = enabled,
                leadingIcon = { ColorDot(Color(track.color)) })
        }
        if (selected != null) {
            val sync = selected.sync(editor.project.analysisKey)
            TextButton(onClick = { settings = selected.id }, enabled = enabled, modifier = Modifier.testTag("track-sync")) {
                val estimate = sync.confidence?.let { "${if (it < 0.42f) "低信頼 " else ""}${(it * 100).roundToInt()}%" }
                Text(estimate?.let { "同期  $it" } ?: "トラック設定")
            }
            if (selected.role != TrackRole.BACKING && selected.role != TrackRole.MIDI) {
                TextButton(onClick = { spectrumTime = model.position.value.toDouble() / editor.project.info.rate }, enabled = enabled) {
                    Text("音響比較")
                }
                TextButton(onClick = { findings = true }, enabled = enabled, modifier = Modifier.testTag("comparison-findings")) {
                    Text("練習候補")
                }
            }
        }
    }
    phrase?.let { bounds -> PhraseDialog(editor, selected, bounds, model, train) { phrase = null } }
    if (growth) GrowthDialog(editor, model) { growth = false }
    if (add) AlertDialog(onDismissRequest = { add = false }, title = { Text("音源を追加") },
        text = {
            Column {
                Text("分離済み音源や録音ファイルを読み込みます。")
                TrackRole.entries.forEach { role ->
                    TextButton(onClick = { add = false; import(role) }) { Text(role.label) }
                }
            }
        }, confirmButton = { TextButton({ add = false }) { Text("キャンセル") } })
    if (settings == "base") {
        BaseSettings(editor, model) { settings = "" }
    } else comparison.tracks.firstOrNull { it.id == settings }?.let { track ->
        TrackSettings(track, editor, model, enabled) { settings = "" }
    }
    spectrumTime?.let { time -> SpectrumDialog(editor, selected, time, model) { spectrumTime = null } }
    if (findings && selected != null) {
        FindingsDialog(editor, selected, model, train) { findings = false }
    }
}

@Composable
fun MidiImportDialog(pending: PendingMidi, enabled: Boolean, close: () -> Unit, import: (MidiLine) -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("MIDIメロディーを選択") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Text(pending.title)
                pending.choices.forEach { line ->
                    TextButton(onClick = { import(line) }, enabled = enabled) {
                        Text(line.label + if (line.polyphonic) " · 重なりを単音化" else "")
                    }
                }
            }
        }, confirmButton = { TextButton(close) { Text("キャンセル") } })
}

@Composable
private fun RmvpeConfirmation(close: () -> Unit, start: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("AI音程解析モデル") },
        text = { Text("約186 MBのモデルを取得してSHA-256を検証します。取得後の解析は端末内で実行します。") },
        confirmButton = { TextButton(start) { Text("取得して解析") } },
        dismissButton = { TextButton(close) { Text("キャンセル") } })
}

@Composable
private fun ColorDot(color: Color) {
    Box(Modifier.size(10.dp).background(color, shape = MaterialTheme.shapes.extraSmall))
}

@Composable
private fun BaseSettings(editor: EditorState, model: MainModel, close: () -> Unit) {
    val comparison = editor.comparison
    var gain by remember { mutableStateOf(comparison.baseGain) }
    AlertDialog(onDismissRequest = close, title = { Text("A  基準音源") }, text = {
        Column {
            Text(editor.project.name)
            SettingSwitch("ミュート", comparison.baseMuted) { value -> model.updateComparison { it.copy(baseMuted = value) } }
            SettingSwitch("ソロ", comparison.baseSolo) { value -> model.updateComparison { it.copy(baseSolo = value) } }
            SettingSwitch("グラフに表示", comparison.baseVisible) { value -> model.updateComparison { it.copy(baseVisible = value) } }
            Text("音量  ${(gain * 100).roundToInt()}%")
            Slider(gain, { gain = it }, valueRange = 0f..1.5f, onValueChangeFinished = {
                model.updateComparison { it.copy(baseGain = gain) }
            })
        }
    }, confirmButton = { TextButton(close) { Text("閉じる") } })
}

@Composable
private fun TrackSettings(
    track: VocalTrack, editor: EditorState, model: MainModel, enabled: Boolean, close: () -> Unit,
) {
    val key = editor.project.analysisKey
    val sync = track.sync(key)
    var gain by remember(track.id) { mutableStateOf(track.gain) }
    var offset by remember(sync.offset) { mutableStateOf("${"%.3f".format(java.util.Locale.ROOT, sync.offset)}") }
    var ratio by remember(sync.ratio) { mutableStateOf("${"%.4f".format(java.util.Locale.ROOT, sync.ratio)}") }
    var cents by remember(sync.keyCents, sync.confirmedKeyCents) { mutableStateOf((sync.confirmedKeyCents ?: sync.keyCents).toString()) }
    var anchorReference by remember { mutableStateOf("") }
    var anchorTake by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    var editDetails by remember { mutableStateOf(false) }
    var confirmModel by remember { mutableStateOf<PitchEngine?>(null) }
    fun saveSync(value: VocalSync) = model.updateTrack(track.id) { it.copy(syncBySource = it.syncBySource + (key to value)) }
    AlertDialog(onDismissRequest = close, title = { Text(track.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${track.role.label}  ·  ${timeLabel(track.info.seconds)}")
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    comparisonColors.forEachIndexed { index, color ->
                        FilterChip(color == track.color, { model.updateTrack(track.id) { it.copy(color = color) } },
                            label = { ColorDot(Color(color)) }, enabled = enabled,
                            modifier = Modifier.testTag("track-color-$index"))
                    }
                }
                SettingSwitch("ミュート", track.muted) { value -> model.updateTrack(track.id) { it.copy(muted = value) } }
                SettingSwitch("ソロ", track.solo) { value -> model.updateTrack(track.id) { it.copy(solo = value) } }
                SettingSwitch("グラフに表示", track.visible) { value -> model.updateTrack(track.id) { it.copy(visible = value) } }
                Text("音量  ${(gain * 100).roundToInt()}%")
                Slider(gain, { gain = it }, enabled = enabled, valueRange = 0f..1.5f, onValueChangeFinished = {
                    model.updateTrack(track.id) { it.copy(gain = gain) }
                })
                if (track.role in setOf(TrackRole.TAKE, TrackRole.PAST_TAKE, TrackRole.EDITED)) {
                    TextButton(onClick = { editDetails = true }, enabled = enabled) { Text("テイクの記録条件") }
                }
                if (track.role == TrackRole.MIDI) {
                    SettingSwitch("正解メロディーとして使用", editor.comparison.correctMelodyId == track.id) { confirmed ->
                        model.updateComparison { it.copy(correctMelodyId = if (confirmed) track.id else null) }
                    }
                }
                if (track.role != TrackRole.BACKING && track.role != TrackRole.MIDI) {
                    val engine = editor.trackAnalyses[track.id]?.engine ?: PitchEngine.PRECISE
                    MenuField("録音のF0", engine.label, PitchEngine.entries, PitchEngine::label) { selected ->
                        if (enabled && selected != engine) {
                            if (selected.usesRmvpe && !model.canInspectRmvpe(selected, track.id)) confirmModel = selected
                            else { close(); model.inspect(selected, track.id) }
                        }
                    }
                }
                HorizontalDivider()
                if (track.role != TrackRole.BACKING) {
                    TextButton(onClick = { model.syncTrack(track.id); close() }, enabled = enabled) { Text("自動同期") }
                }
                Text("時間補正  トラック秒 = 基準秒 × 倍率 ＋ オフセット", style = MaterialTheme.typography.bodySmall)
                SyncField("オフセット（秒）", offset) { offset = it }
                SyncField("テンポ倍率", ratio) { ratio = it }
                sync.confidence?.let { Text("推定キー差  ${sync.keyCents} cent  ·  ${(it * 100).roundToInt()}%") }
                Text(if (sync.confirmedKeyCents == null) "キー差は未確定です。" else "適用中のキー差  ${sync.confirmedKeyCents} cent",
                    style = MaterialTheme.typography.bodySmall)
                SyncField("キー差（cent）", cents) { cents = it }
                TextButton(enabled = enabled, onClick = {
                    val o = offset.number()
                    val r = ratio.number()
                    val k = cents.toIntOrNull()
                    if (o == null || r == null || k == null || r !in 0.5..2.0 || k !in -2400..2400 ||
                        o !in -editor.project.info.seconds..track.info.seconds) {
                        error = "時間・倍率・キー差の入力を確認してください。"
                    } else {
                        val clockChanged = o != sync.offset || r != sync.ratio
                        saveSync(sync.copy(offset = o, ratio = r, confirmedKeyCents = k,
                            confidence = if (clockChanged) null else sync.confidence,
                            warp = if (clockChanged || k != sync.keyCents) emptyList() else sync.warp))
                        error = null
                    }
                }) { Text("時間とキー差を確定") }
                HorizontalDivider()
                Text("手動同期ポイント（ピッチ比較のみ）")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SyncField("基準 秒", anchorReference, Modifier.weight(1f)) { anchorReference = it }
                    SyncField("録音 秒", anchorTake, Modifier.weight(1f)) { anchorTake = it }
                }
                TextButton(enabled = enabled, onClick = {
                    val a = anchorReference.number()
                    val b = anchorTake.number()
                    val next = if (a != null && b != null && a in 0.0..editor.project.info.seconds && b in 0.0..track.info.seconds) {
                        sync.withAnchor(SyncPoint(a, b))
                    } else null
                    if (next != null) {
                        saveSync(next)
                        anchorReference = ""
                        anchorTake = ""
                        error = null
                    } else error = "音源内の時刻を、両方とも昇順になるように指定してください。"
                }) { Text("同期ポイントを追加") }
                for (point in sync.anchors) {
                    TextButton(enabled = enabled, onClick = { saveSync(sync.copy(anchors = sync.anchors - point)) }) {
                        Text("${timeLabel(point.reference, true)} → ${timeLabel(point.take, true)}  ×")
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                HorizontalDivider()
                TextButton(enabled = enabled, onClick = { removing = true }) { Text("トラックを削除") }
            }
        }, confirmButton = { TextButton(close) { Text("閉じる") } })
    confirmModel?.let { engine ->
        RmvpeConfirmation({ confirmModel = null }) {
            close()
            model.inspect(engine, track.id)
        }
    }
    if (editDetails) TakeDetailsDialog(track, { editDetails = false }) { details ->
        model.updateTrack(track.id) { it.copy(details = details) }
        editDetails = false
    }
    if (removing) AlertDialog(onDismissRequest = { removing = false }, title = { Text("このトラックを削除しますか？") },
        text = { Text("このプロジェクト内の音源コピーと比較設定を削除します。") },
        confirmButton = { TextButton({ model.removeTrack(track.id); close() }) { Text("削除") } },
        dismissButton = { TextButton({ removing = false }) { Text("キャンセル") } })
}

private fun String.number() = replace(',', '.').toDoubleOrNull()?.takeIf(Double::isFinite)

@Composable
private fun SyncField(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), set: (String) -> Unit) {
    OutlinedTextField(value, set, modifier, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}

@Composable
private fun FindingsDialog(
    editor: EditorState, take: VocalTrack, model: MainModel, train: (PracticeSeed) -> Unit, close: () -> Unit,
) {
    val sync = take.sync(editor.project.analysisKey)
    val analysis = editor.trackAnalyses[take.id]
    val closeLatest by rememberUpdatedState(close)
    val regions by produceState<List<PracticeRegion>?>(null, editor.analysis, analysis, sync) {
        value = try {
            model.findings(editor, take)
        } catch (exception: kotlinx.coroutines.CancellationException) {
            throw exception
        } catch (_: java.io.IOException) {
            emptyList()
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("練習候補") }, text = {
        Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(9.dp)) {
            when {
                regions == null -> Text("比較区間を検索中…")
                regions.isNullOrEmpty() -> Text("確かな候補は見つかりませんでした。同期とピッチ曲線を確認してください。")
                else -> for (item in regions.orEmpty()) {
                    val unit = when (item.type) {
                        PracticeFinding.EARLY, PracticeFinding.LATE, PracticeFinding.RHYTHM, PracticeFinding.LANDING -> "ms"
                        PracticeFinding.LEVEL -> "dB"
                        PracticeFinding.TIMBRE -> "%（重心の変化）"
                        else -> "cent"
                    }
                    Text("${timeLabel(item.start, true)}  ${item.type.label}", style = MaterialTheme.typography.titleSmall)
                    Text("${item.value.roundToInt()} $unit  ·  推定信頼度 ${(item.confidence * 100).roundToInt()}%")
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton(onClick = { closeLatest(); model.previewRegion(item, ComparisonListen.REFERENCE) }) { Text("基準を試聴") }
                        TextButton(onClick = { closeLatest(); model.previewRegion(item, ComparisonListen.TAKE) }) { Text("録音を試聴") }
                        TextButton(onClick = { closeLatest(); model.previewRegion(item, ComparisonListen.MIX) }) { Text("区間ループ") }
                    }
                    TextButton(onClick = { closeLatest(); train(practiceSeed(editor, item)) }) { Text("音感練習を開始") }
                    HorizontalDivider()
                }
            }
        }
    }, confirmButton = { TextButton(close) { Text("閉じる") } })
}

@Composable
private fun SpectrumDialog(editor: EditorState, track: VocalTrack?, time: Double, model: MainModel, close: () -> Unit) {
    val snapshots by produceState<List<SpectrumLine>?>(null, editor, track, time) {
        value = try {
            listOfNotNull(
                model.spectrum(editor, null, time)?.let { SpectrumLine("基準", referenceColor, it) },
                track?.let { model.spectrum(editor, it, time)?.let { data -> SpectrumLine(track.name, Color(track.color), data) } },
            )
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: java.io.IOException) {
            emptyList()
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("音響特徴  ${timeLabel(time, true)}") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            val values = snapshots
            when {
                values == null -> Text("解析中…")
                values.isEmpty() -> Text("表示できる音響データがありません。")
                else -> {
                    Text("スペクトル  0–5 kHz ／ −80–0 dBFS", style = MaterialTheme.typography.labelLarge)
                    SpectrumChart(values)
                    if (values.any { it.data.harmonics.any { h -> h != null } }) {
                        Text("H1–H16  基音比 ／ −48–24 dB", style = MaterialTheme.typography.labelLarge)
                        HarmonicChart(values)
                    }
                    for (line in values) {
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ColorDot(line.color)
                            Text(line.title, style = MaterialTheme.typography.titleSmall)
                        }
                        val data = line.data
                        data.hz.takeIf { it > 0 }?.let { Text("F0 推定  ${formatPitch(it)}") }
                        data.centroidHz?.let { Text("スペクトル重心  ${it.roundToInt()} Hz") }
                        data.harmonics.getOrNull(1)?.let { Text("H1−H2  ${"%.1f".format(-it)} dB") }
                        data.slopeDbOctave?.let { Text("倍音の傾斜  ${"%.1f".format(it)} dB/oct") }
                        data.hnrDb?.let { Text("HNR 推定  ${"%.1f".format(it)} dB") }
                        data.cppDb?.let { Text("CPP 推定  ${"%.1f".format(it)} dB") }
                        val formants = data.estimatedFormants
                        Text(if (formants.isEmpty()) "F1–F3  推定を保留" else formants.mapIndexed { i, f -> "F${i + 1} ≈ $f Hz" }.joinToString("  "))
                        data.vibrato?.let { Text("ビブラート推定  ${"%.1f".format(it.rateHz)} Hz  ±${it.depthCents.roundToInt()} cent  ·  周期の規則性 ${(it.regularity * 100).roundToInt()}%") }
                    }
                    Text("同じ母音の持続部を選ぶと比較できます。分離・録音機器・ミックスの影響を含みます。",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }, confirmButton = { TextButton(close) { Text("閉じる") } })
}

private data class SpectrumLine(val title: String, val color: Color, val data: VoiceSpectrum)

@Composable
private fun SpectrumChart(values: List<SpectrumLine>) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(95.dp)) {
        for (i in 0..4) {
            val y = size.height * i / 4
            drawLine(grid, Offset(0f, y), Offset(size.width, y))
        }
        for (line in values) {
            val data = line.data
            val path = Path()
            val end = minOf((5000 / data.binHz).toInt(), data.bins.lastIndex)
            for (i in 0..end) {
                val db = 20 * log10(data.bins[i].coerceAtLeast(0.0001f))
                val x = i * data.binHz / 5000 * size.width
                val y = -db.coerceIn(-80f, 0f) / 80f * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, line.color, style = Stroke(1.5.dp.toPx()))
        }
    }
}

@Composable
private fun HarmonicChart(values: List<SpectrumLine>) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(58.dp)) {
        val center = size.height / 3f
        drawLine(grid, Offset(0f, center), Offset(size.width, center))
        val column = size.width / 16
        val bar = column * 0.8f / values.size
        values.forEachIndexed { group, line ->
            line.data.harmonics.forEachIndexed { index, value ->
                if (value != null) {
                    val y = center - value.coerceIn(-48f, 24f) / 72 * size.height
                    drawRect(line.color, Offset(index * column + group * bar, minOf(center, y)),
                        Size(bar, maxOf(1f, kotlin.math.abs(center - y))))
                }
            }
        }
    }
}
