package com.pitchline.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.roundToInt

@Serializable
enum class PhraseVowel(val title: String) {
    UNKNOWN("未指定"), A("あ / a"), I("い / i"), U("う / u"), E("え / e"), O("お / o"),
}

@Serializable
data class MarkedPhrase(val start: Double, val end: Double, val vowel: PhraseVowel)

fun focusedPhrase(editor: EditorState, cursor: Long, selection: IntRange?): MarkedPhrase {
    val step = editor.analysis.hop.toDouble() / editor.project.info.rate
    val seconds = cursor.toDouble() / editor.project.info.rate
    val end = editor.project.info.seconds
    val from = selection?.first?.times(step) ?: (seconds - 0.75).coerceAtLeast(0.0)
    val to = selection?.last?.plus(1)?.times(step) ?: (seconds + 0.75)
    val matching = editor.comparison.phrases.firstOrNull { abs(it.start - from) < 0.02 && abs(it.end - to) < 0.02 }
    return MarkedPhrase(from.coerceIn(0.0, end), to.coerceIn(0.0, end), matching?.vowel ?: PhraseVowel.UNKNOWN)
}

@Composable
fun PhraseDialog(
    editor: EditorState, track: VocalTrack?, initial: MarkedPhrase, model: MainModel,
    train: ((PracticeSeed) -> Unit)? = null, close: () -> Unit,
) {
    var focused by remember { mutableStateOf(initial) }
    var failed by remember { mutableStateOf(false) }
    val data by produceState<List<Pair<VocalTrack?, PhraseReport>>?>(null, editor.analysis, editor.inspection,
        track?.id, track?.sync(editor.project.analysisKey), focused.start, focused.end) {
        value = null
        failed = false
        try {
            value = listOfNotNull(
                model.phrase(editor, null, focused.start, focused.end)?.let { null to it },
                track?.let { chosen -> model.phrase(editor, chosen, focused.start, focused.end)?.let { chosen to it } },
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("フレーズの分析") },
        text = {
            Column(Modifier.heightIn(max = 510.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("${timeLabel(focused.start, true)} – ${timeLabel(focused.end, true)}")
                if (track != null) {
                    MenuField("比較する母音", focused.vowel.title, PhraseVowel.entries, PhraseVowel::title) {
                        focused = focused.copy(vowel = it)
                    }
                    TextButton(onClick = {
                        val phrase = focused
                        model.updateComparison { project ->
                            val others = project.phrases.filterNot { abs(it.start - phrase.start) < 0.02 && abs(it.end - phrase.end) < 0.02 }
                            project.copy(phrases = (others + phrase).takeLast(120))
                        }
                    }, enabled = focused.end - focused.start >= 0.08) { Text("＋ この区間を練習用に保存") }
                    if (train != null) TextButton(onClick = {
                        close()
                        train(practiceSeed(editor, PracticeRegion(focused.start, focused.end, PracticeFinding.JUMP, 0.0, 0f)))
                    }) { Text("この旋律で音感練習") }
                    editor.comparison.phrases.takeLast(6).asReversed().forEach { saved ->
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { focused = saved }, modifier = Modifier.weight(1f)) {
                                Text("${timeLabel(saved.start, true)} – ${timeLabel(saved.end, true)}  ${saved.vowel.title}")
                            }
                            TextButton(onClick = {
                                model.updateComparison { it.copy(phrases = it.phrases - saved) }
                            }) { Text("削除") }
                        }
                    }
                    Text("母音は聞き取って指定します。各テイクの発音時刻は元の録音時間で表示します。",
                        style = MaterialTheme.typography.bodySmall)
                }
                when {
                    failed -> Text("区間を解析できません", color = MaterialTheme.colorScheme.error)
                    data == null -> Text("解析中…")
                    data.isNullOrEmpty() -> Text("有声フレームが不足しています。")
                    else -> data.orEmpty().forEach { (source, report) ->
                        HorizontalDivider()
                        PhraseValues(source?.name ?: "基準", if (source != null) Color(source.color) else referenceColor, report)
                    }
                }
            }
        }, confirmButton = { TextButton(close) { Text("閉じる") } })
}

@Composable
private fun PhraseValues(title: String, color: Color, data: PhraseReport) {
    Text("● $title", color = color, style = MaterialTheme.typography.titleSmall)
    Text("有声開始 ${timeLabel(data.firstVoiced, true)}  ·  語尾 ${timeLabel(data.lastVoiced, true)}")
    Text("有声 ${metric(data.voicedSeconds)}秒  ·  最長の持続 ${metric(data.longestSustain)}秒")
    data.meanGap?.let { Text("有声区間の平均間隔 ${metric(it)}秒") }
    data.pitchMovePerSecond?.let { Text("音程移動速度の平均 ${it.roundToInt()} cent/秒") }
    Text("半音グリッドからの偏差 ${metric(data.chromaticOffset)} cent")
    data.pitchSpreadCents?.let { Text("持続部のピッチの揺れ ${metric(it)} cent") }
    data.levelSpreadDb?.let { Text("有声区間の音量の揺れ ${metric(it)} dB") }
    data.attack?.let {
        val landing = it.landingMs?.roundToInt()?.let { ms -> "${ms} ms" } ?: "算出なし"
        Text("持続部基準の着地 $landing  ·  上振れ ${metric(it.overshoot)} / 下振れ ${metric(it.undershoot)} cent")
    }
    data.tailCents?.let { Text("語尾の変化 ${metric(it)} cent") }
    data.vibrato?.let {
        Text("ビブラート推定  ${metric(it.start)}秒から ${metric(it.length)}秒間")
        Text("速さ ${metric(it.initial.rateHz.toDouble())} → ${metric(it.final.rateHz.toDouble())} Hz" +
            "  ·  深さ ±${it.initial.depthCents.roundToInt()} → ±${it.final.depthCents.roundToInt()} cent")
        Text("周期の規則性 ${(it.initial.regularity * 100).roundToInt()}% → ${(it.final.regularity * 100).roundToInt()}%")
    }
    Text(data.notes.joinToString("  ") { "${noteName(it.first)} ${it.second.roundToInt()}%" },
        modifier = Modifier.padding(vertical = 3.dp), style = MaterialTheme.typography.bodySmall)
    data.bands.forEach {
        val band = when {
            it.low == 0 -> "${noteName(it.high)} 以下"
            it.high == 127 -> "${noteName(it.low)} 以上"
            else -> "${noteName(it.low)}–${noteName(it.high)}"
        }
        val second = it.relativeH2Db?.let { value -> "  ·  H2/H1 ${metric(value)} dB" }.orEmpty()
        Text("$band  ·  重心 ${it.centroidHz.roundToInt()} Hz$second", style = MaterialTheme.typography.bodySmall)
    }
}

private fun metric(value: Double) = String.format(Locale.ROOT, "%.2f", value)
