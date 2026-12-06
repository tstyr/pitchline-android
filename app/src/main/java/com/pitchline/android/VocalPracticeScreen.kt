package com.pitchline.android

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun VocalPracticeScreen(model: VocalPracticeModel, compare: ((PracticeRecording) -> Unit)?) {
    val state by model.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    var tone by remember { mutableStateOf<Job?>(null) }
    var permissionDenied by remember { mutableStateOf(false) }
    var playError by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) model.start() else permissionDenied = true
    }
    DisposableEffect(owner, model) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                model.stop()
                tone?.cancel()
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            model.stop()
            tone?.cancel()
        }
    }
    val targets = remember(state.exercise, state.low, state.high) { vocalTargets(state.exercise, state.low, state.high) }
    val duration = targets.sumOf(PracticeTarget::seconds)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("発声練習", style = MaterialTheme.typography.headlineSmall)
        MenuField("種目", state.exercise.label, VocalExercise.entries, VocalExercise::label, model::exercise)
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f)) {
                MenuField("下限", noteName(state.low), (36..state.high).toList(), ::noteName) { model.range(it, state.high) }
            }
            Column(Modifier.weight(1f)) {
                MenuField("上限", noteName(state.high), (state.low..84).toList(), ::noteName) { model.range(state.low, it) }
            }
        }
        Text("楽に出せる音域と音量で練習してください。", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(
                onClick = {
                    tone = scope.launch {
                        try {
                            playError = null
                            withContext(Dispatchers.Default) {
                                playTrainingAudio(context, synthesizeEarTones(listOf(targets.map {
                                    EarTone(it.midi.toFloat(), 0.30)
                                }), 1))
                            }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            playError = error.message ?: "基準音を再生できません"
                        } finally {
                            tone = null
                        }
                    }
                },
                enabled = !state.recording && tone == null,
            ) { Text("基準音を聴く") }
            Button(onClick = {
                permissionDenied = false
                if (state.recording) model.stop()
                else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    model.start()
                } else permission.launch(Manifest.permission.RECORD_AUDIO)
            }, enabled = tone == null, modifier = Modifier.testTag("vocal-record")) {
                Text(if (state.recording) "停止・保存" else "録音開始")
            }
        }
        if (permissionDenied) Text("マイクの許可が必要です。", color = MaterialTheme.colorScheme.error)
        (state.message ?: playError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val pitch = state.pitch
        val target = state.target ?: targets.first().midi
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("目標 ${noteName(target)}", style = MaterialTheme.typography.titleMedium)
            Text(if (pitch == null) "—" else "${noteName(pitch.roundToInt())}  ${String.format(Locale.ROOT, "%+.0f", (pitch - target) * 100)} cent",
                modifier = Modifier.weight(1f))
            Text("${timeLabel(state.elapsed, true)} / ${timeLabel(duration, true)}", style = MaterialTheme.typography.labelSmall)
        }
        VoicePracticeGraph(state, targets, duration)
        Text("練習録音", style = MaterialTheme.typography.titleMedium)
        RecordingRows(state.recent.take(5), model, compare, enabled = !state.recording && tone == null)
    }
}

@Composable
private fun VoicePracticeGraph(state: VocalPracticeState, targets: List<PracticeTarget>, duration: Double) {
    val goal = MaterialTheme.colorScheme.secondary
    val pitch = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(146.dp)) {
        val low = state.low - 2
        val high = state.high + 2
        fun x(t: Double) = (t / duration).toFloat() * size.width
        fun y(note: Float) = (high - note) / (high - low) * size.height
        clipRect {
            for (note in low..high) {
                if (note % 3 != 0) continue
                drawLine(grid, Offset(0f, y(note.toFloat())), Offset(size.width, y(note.toFloat())))
            }
            var t = 0.0
            for (target in targets) {
                val end = t + target.seconds
                val at = y(target.midi.toFloat())
                drawLine(goal, Offset(x(t), at), Offset(x(end), at), 2.dp.toPx())
                t = end
            }
            var connected = false
            val curve = Path()
            for (item in state.trace) {
                val estimate = item.pitch
                if (estimate == null) {
                    connected = false
                    continue
                }
                if (connected) curve.lineTo(x(item.time), y(estimate)) else curve.moveTo(x(item.time), y(estimate))
                connected = true
            }
            drawPath(curve, pitch, style = Stroke(2.dp.toPx()))
        }
    }
}

@Composable
fun RecordingRows(
    recordings: List<PracticeRecording>, model: VocalPracticeModel, compare: ((PracticeRecording) -> Unit)?, enabled: Boolean,
) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var listening by remember { mutableStateOf<String?>(null) }
    var removal by remember { mutableStateOf<PracticeRecording?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun stop() {
        player?.release()
        player = null
        listening = null
    }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(enabled) { if (!enabled) stop() }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); stop() }
    }
    if (recordings.isEmpty()) Text("録音はまだありません。", style = MaterialTheme.typography.bodySmall)
    for (recording in recordings) {
        HorizontalDivider()
        Column(Modifier.padding(vertical = 2.dp)) {
            Text(recording.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text("${timeLabel(recording.seconds, true)}  ·  有声 ${timeLabel(recording.voicedSeconds, true)}" +
                (recording.medianErrorCents?.let { "  ·  音程偏差の中央値 ${it.roundToInt()} cent" } ?: ""),
                style = MaterialTheme.typography.bodySmall)
            if (recording.pitchVariationCents != null && recording.levelVariationDb != null) {
                Text("目標からの揺れ ${recording.pitchVariationCents.roundToInt()} cent  ·  音量の揺れ ${"%.1f".format(recording.levelVariationDb)} dB",
                    style = MaterialTheme.typography.bodySmall)
            }
            recording.timbreVariationHz?.let {
                Text("スペクトル重心の揺れ ${it.roundToInt()} Hz", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = {
                    val same = listening == recording.id
                    stop()
                    if (!same) {
                        try {
                            val media = MediaPlayer.create(context, model.recordingUri(recording.id))
                            checkNotNull(media) { "録音を開けません" }
                            player = media
                            listening = recording.id
                            media.setOnCompletionListener { stop() }
                            media.setOnErrorListener { _, _, _ -> stop(); error = "録音を再生できません"; true }
                            media.start()
                        } catch (failure: Exception) {
                            stop()
                            error = failure.message ?: "録音を再生できません"
                        }
                    }
                }, enabled = enabled) { Text(if (listening == recording.id) "停止" else "試聴") }
                if (compare != null) TextButton(onClick = { stop(); compare(recording) }, enabled = enabled) { Text("比較に追加") }
                TextButton(onClick = { removal = recording }, enabled = enabled) { Text("削除") }
            }
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    removal?.let { record ->
        AlertDialog(onDismissRequest = { removal = null }, title = { Text("練習録音を削除しますか？") },
            text = { Text(record.label) }, confirmButton = { TextButton({
                if (listening == record.id) stop()
                model.delete(record.id)
                removal = null
            }) { Text("削除") } }, dismissButton = { TextButton({ removal = null }) { Text("キャンセル") } })
    }
}
