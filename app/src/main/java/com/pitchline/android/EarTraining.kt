package com.pitchline.android

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

enum class EarExercise(val label: String) {
    HIGH_LOW("2音の高低"), STEP("半音と全音"), INTERVAL("音程間隔"), TUNING("シャープ・フラット"),
    MEMORY("メロディー記憶"), WRONG_NOTE("メロディーの間違い"), RHYTHM("リズムの違い"), TRANSPOSE("移調の判定"),
}

data class EarTone(val note: Float, val seconds: Double = 0.24)
data class PracticeSeed(val name: String, val exercise: EarExercise, val melody: List<EarTone>, val projectId: String? = null)

fun practiceSeed(editor: EditorState, region: PracticeRegion): PracticeSeed {
    val step = editor.analysis.hop.toDouble() / editor.project.info.rate
    val first = (region.start / step).toInt()
    val last = (region.end / step).toInt()
    val segment = editor.project.history.notes.asSequence().filter { it.end > first - 12 && it.start <= last + 20 }
        .take(6).map { EarTone(it.center.roundToInt().toFloat(), ((it.end - it.start) * step).coerceIn(0.18, 0.65)) }.toList()
    val score = editor.comparison.tracks.firstOrNull { it.role == TrackRole.MIDI && it.id == editor.comparison.correctMelodyId }
    val verified = score?.let { track ->
        val data = editor.trackAnalyses[track.id] ?: return@let emptyList()
        val clock = track.sync(editor.project.analysisKey)
        val clip = data.hop.toDouble() / track.info.rate
        val begin = (clock.audioTime((region.start - 0.12).coerceAtLeast(0.0)) / clip).toInt().coerceIn(0, data.f0.size)
        val end = (clock.audioTime(minOf(editor.project.info.seconds, region.end + 0.20, region.start + 8.0)) / clip)
            .toInt().coerceIn(begin, data.f0.size)
        val notes = data.copy(f0 = data.f0.copyOfRange(begin, end))
        segment(notes, track.info.rate).take(6).map {
            EarTone((it.center - (clock.confirmedKeyCents ?: 0) / 100f).roundToInt().toFloat(), ((it.end - it.start) * clip).coerceIn(0.18, 0.65))
        }
    }.orEmpty()
    val hz = editor.analysis.pitchAt((region.start + region.end) / 2, editor.project.info.rate)
    val melody = verified.ifEmpty { segment.ifEmpty { listOf(EarTone(if (hz > 0) midi(hz).roundToInt().toFloat() else 60f)) } }
    val exercise = when (region.type) {
        PracticeFinding.EARLY, PracticeFinding.LATE, PracticeFinding.RHYTHM -> EarExercise.RHYTHM
        PracticeFinding.SHARP, PracticeFinding.FLAT, PracticeFinding.UNSTEADY -> EarExercise.TUNING
        PracticeFinding.JUMP, PracticeFinding.LANDING -> EarExercise.INTERVAL
        PracticeFinding.LEVEL, PracticeFinding.TIMBRE -> EarExercise.MEMORY
    }
    return PracticeSeed("${editor.project.name}  ${timeLabel(region.start, true)}", exercise, melody, editor.project.id)
}

data class EarQuestion(
    val prompt: String, val phrases: List<List<EarTone>>, val options: List<String>, val answer: Int, val pattern: Int, val timbre: Int,
)

val earDifficulties = listOf(300, 200, 100, 50, 25, 10)

fun earQuestion(
    exercise: EarExercise, cents: Int, seed: List<EarTone> = emptyList(), weak: Int? = null, random: Random = Random.Default,
): EarQuestion {
    val root = seed.firstOrNull()?.note ?: random.nextInt(53, 68).toFloat()
    val up = if (weak != null && weak in 0..1 && random.nextInt(3) != 0) weak == 1 else random.nextBoolean()
    val direction = if (up) 1 else -1
    val size = cents / 100f
    val timbre = random.nextInt(3)
    val pattern = if (up) 1 else 0
    val melody = seed.takeIf { it.size >= 3 } ?: listOf(EarTone(root), EarTone(root + 3), EarTone(root + 5), EarTone(root + 2))
    val changed = random.nextInt(1, melody.size)
    fun alter(notes: List<EarTone>, change: (EarTone) -> EarTone) =
        notes.mapIndexed { index, tone -> if (index == changed) change(tone) else tone }
    fun pair(prompt: String, a: List<EarTone>, b: List<EarTone>, options: List<String>, answer: Int) =
        EarQuestion(prompt, listOf(a, b), options, answer, pattern, timbre)
    return when (exercise) {
        EarExercise.HIGH_LOW, EarExercise.TUNING -> pair(
            if (exercise == EarExercise.HIGH_LOW) "2音目は1音目より高いですか？" else "基準音に対して2音目は？",
            listOf(EarTone(root)), listOf(EarTone(root + direction * size)),
            if (exercise == EarExercise.TUNING) listOf("フラット", "シャープ") else listOf("低い", "高い"), pattern)
        EarExercise.STEP -> pair("2音の間隔は？", listOf(EarTone(root)),
            listOf(EarTone(root + (if (random.nextBoolean()) 1 else -1) * (pattern + 1))),
            listOf("半音", "全音"), pattern)
        EarExercise.INTERVAL -> {
            val inferred = seed.getOrNull(1)?.let { abs(it.note - root).roundToInt() }?.takeIf { it in 3..11 }
            val large = inferred ?: listOf(3, 4, 5, 7, 9, 12)[random.nextInt(6)]
            val small = (large - size).coerceAtLeast(0.5f)
            val amounts = listOf(small, large.toFloat())
            val sign = if (random.nextBoolean()) 1 else -1
            pair("2音の間隔は？", listOf(EarTone(root)), listOf(EarTone(root + sign * amounts[pattern])),
                amounts.map { "${it.toString().removeSuffix(".0")}半音" }, pattern)
        }
        EarExercise.MEMORY -> {
            val wrong = alter(melody) { it.copy(note = it.note + direction * size) }
            EarQuestion("基準の旋律と同じものは？", listOf(melody, if (up) wrong else melody, if (up) melody else wrong),
                listOf("A", "B"), pattern, pattern, timbre)
        }
        EarExercise.WRONG_NOTE -> {
            val eligible = melody.take(4)
            val wrongIndex = random.nextInt(eligible.size)
            val wrong = eligible.mapIndexed { i, tone -> if (i == wrongIndex) tone.copy(note = tone.note + direction * size) else tone }
            pair("2回目の旋律で変わった音は？", eligible, wrong, eligible.indices.map { "${it + 1}音目" }, wrongIndex)
        }
        EarExercise.RHYTHM -> {
            val factor = 1.0 + cents / 280.0
            val second = if (up) alter(melody) { it.copy(seconds = it.seconds * factor) } else melody
            pair("2回のリズムは同じですか？", melody, second, listOf("同じ", "違う"), pattern)
        }
        EarExercise.TRANSPOSE -> {
            val transpose = (if (random.nextBoolean()) 1 else -1) * random.nextInt(2, 8)
            val second = melody.map { it.copy(note = it.note + transpose) }
            pair("キーを移したとき、旋律は同じですか？", melody,
                if (up) alter(second) { it.copy(note = it.note + direction * size) } else second, listOf("同じ", "違う"), pattern)
        }
    }
}

data class EarHistory(
    val level: Int = 2, val attempts: Int = 0, val correct: Int = 0, val recent: String = "",
    val lowMisses: Int = 0, val highMisses: Int = 0,
) {
    val weak: Int? get() = when {
        lowMisses > highMisses -> 0
        highMisses > lowMisses -> 1
        else -> null
    }
    fun record(hit: Boolean, pattern: Int, adaptive: Boolean): EarHistory {
        val answers = (recent + if (hit) "1" else "0").takeLast(6)
        val nextLevel = if (adaptive && answers.length == 6) when (answers.count { it == '1' }) {
            in 5..6 -> (level + 1).coerceAtMost(earDifficulties.lastIndex)
            in 0..2 -> (level - 1).coerceAtLeast(0)
            else -> level
        } else level
        return copy(nextLevel, attempts + 1, correct + if (hit) 1 else 0,
            if (nextLevel == level) answers else "",
            if (pattern == 0) (lowMisses + if (hit) -1 else 1).coerceIn(0, 50) else lowMisses,
            if (pattern == 1) (highMisses + if (hit) -1 else 1).coerceIn(0, 50) else highMisses)
    }
}

private fun readEarHistory(context: Context, exercise: EarExercise): EarHistory {
    val prefs = context.getSharedPreferences("ear_training", Context.MODE_PRIVATE)
    val key = exercise.name
    return EarHistory(prefs.getInt("$key.level", 2).coerceIn(0, earDifficulties.lastIndex),
        prefs.getInt("$key.attempts", 0), prefs.getInt("$key.correct", 0), prefs.getString("$key.recent", "").orEmpty(),
        prefs.getInt("$key.low", 0), prefs.getInt("$key.high", 0))
}

private fun EarHistory.save(context: Context, exercise: EarExercise) {
    val key = exercise.name
    context.getSharedPreferences("ear_training", Context.MODE_PRIVATE).edit()
        .putInt("$key.level", level).putInt("$key.attempts", attempts).putInt("$key.correct", correct)
        .putString("$key.recent", recent).putInt("$key.low", lowMisses).putInt("$key.high", highMisses).apply()
}

private const val TONE_RATE = 24000

fun synthesizeEarTones(phrases: List<List<EarTone>>, timbre: Int): FloatArray {
    val gap = TONE_RATE * 3 / 10
    val blocks = phrases.map { phrase ->
        val spacing = TONE_RATE / 14
        val lengths = phrase.map { (it.seconds * TONE_RATE).roundToInt() }
        val samples = FloatArray(lengths.sum() + spacing * (phrase.size - 1).coerceAtLeast(0))
        var at = 0
        val envelope = TONE_RATE / 80
        phrase.forEachIndexed { index, tone ->
            val frames = lengths[index]
            val f = frequency(tone.note)
            val partial = when (timbre) {
                1 -> doubleArrayOf(1.0, 0.35, 0.15)
                2 -> doubleArrayOf(1.0, 0.0, 0.45, 0.0, 0.17)
                else -> doubleArrayOf(1.0)
            }
            val scale = 0.22 / sqrt(partial.sumOf { it * it })
            for (i in 0 until frames) {
                val phase = 2 * PI * i * f / TONE_RATE
                var wave = 0.0
                for (h in partial.indices) wave += partial[h] * sin(phase * (h + 1))
                val fade = minOf(1.0, i.toDouble() / envelope, (frames - 1 - i).toDouble() / envelope)
                samples[at + i] = (wave * scale * fade).toFloat()
            }
            at += frames + spacing
        }
        samples
    }
    val pcm = FloatArray(blocks.sumOf { it.size } + gap * (blocks.size - 1).coerceAtLeast(0))
    var at = 0
    for (block in blocks) {
        block.copyInto(pcm, at)
        at += block.size + gap
    }
    return pcm
}

suspend fun playTrainingAudio(context: Context, pcm: FloatArray, rate: Int = TONE_RATE) {
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        Playback.play(context, AudioInfo(rate, 1, pcm.size.toLong()), 0, null, Preferences.read(context),
            { first, count -> pcm.copyOfRange(first.toInt(), first.toInt() + count) }, {}, { job?.cancel(); Unit })
    }
}

@Composable
fun EarTrainingScreen(seed: PracticeSeed?, clearSeed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exercise by remember(seed) { mutableStateOf(seed?.exercise ?: EarExercise.HIGH_LOW) }
    var melody by remember(seed) { mutableStateOf(seed?.melody.orEmpty()) }
    var history by remember(exercise) { mutableStateOf(readEarHistory(context, exercise)) }
    var manual by remember(exercise) { mutableStateOf<Int?>(null) }
    var question by remember(exercise, melody, manual) {
        mutableStateOf(earQuestion(exercise, manual ?: earDifficulties[history.level], melody, history.weak))
    }
    var answer by remember(question) { mutableStateOf<Int?>(null) }
    var heard by remember(question) { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }

    fun play(phrases: List<List<EarTone>>, counted: Boolean) {
        if (playing) return
        playing = true
        error = null
        job = scope.launch {
            try {
                withContext(Dispatchers.Default) {
                    playTrainingAudio(context, synthesizeEarTones(phrases, question.timbre))
                }
                if (counted) heard = true
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                error = exception.message ?: "再生を開始できません"
            } finally {
                playing = false
            }
        }
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("音感トレーニング", style = MaterialTheme.typography.headlineSmall)
        val recommended = remember(history.attempts) {
            EarExercise.entries.map { it to readEarHistory(context, it) }.filter { it.second.attempts >= 4 }
                .minByOrNull { it.second.correct.toDouble() / it.second.attempts }
                ?.takeIf { it.second.correct < it.second.attempts * 0.80 }?.first
        }
        if (seed == null && recommended != null && recommended != exercise) {
            TextButton(onClick = { exercise = recommended }, enabled = !playing) { Text("苦手を練習  ${recommended.label}") }
        }
        MenuField("種目", exercise.label, EarExercise.entries, EarExercise::label) { next ->
            if (!playing) exercise = next
        }
        if (seed != null) {
            Text(seed.name, style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { play(listOf(melody), false) }, enabled = !playing) { Text("基準旋律") }
                TextButton(onClick = clearSeed, enabled = !playing) { Text("通常練習へ") }
            }
            for ((index, tone) in melody.withIndex()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}  ${noteName(tone.note.roundToInt())}", Modifier.weight(1f))
                    for (direction in listOf(-1, 1)) {
                        TextButton(enabled = !playing, onClick = {
                            melody = melody.mapIndexed { i, item ->
                                if (i == index) item.copy(note = (item.note + direction).coerceIn(36f, 96f)) else item
                            }
                        }) { Text(if (direction < 0) "−半音" else "＋半音") }
                    }
                }
            }
        }
        val adaptive = exercise !in setOf(EarExercise.STEP)
        if (adaptive) MenuField("難易度", manual?.let { "$it cent" } ?: "自動  ${earDifficulties[history.level]} cent",
            listOf<Int?>(null) + earDifficulties, { it?.let { value -> "$value cent" } ?: "自動" }) {
            if (!playing) manual = it
        }
        Text(if (history.attempts == 0) "未回答" else "${history.correct} / ${history.attempts} 正解",
            style = MaterialTheme.typography.labelLarge)
        HorizontalDivider()
        Text(question.prompt, style = MaterialTheme.typography.titleMedium)
        if (exercise == EarExercise.MEMORY) Text("基準 → A → B", style = MaterialTheme.typography.bodySmall)
        Button(onClick = { if (playing) job?.cancel() else play(question.phrases, true) },
            modifier = Modifier.testTag("ear-play")) { Text(if (playing) "停止" else "問題を聴く") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        for ((index, option) in question.options.withIndex()) {
            OutlinedButton(
                onClick = {
                    answer = index
                    history = history.record(index == question.answer, question.pattern, manual == null && adaptive)
                    history.save(context, exercise)
                    addPracticeResult(context, seed?.projectId, index == question.answer)
                }, enabled = heard && answer == null && !playing, modifier = Modifier.fillMaxWidth(),
            ) { Text(option) }
        }
        answer?.let {
            Text(if (it == question.answer) "正解" else "正解は「${question.options[question.answer]}」です")
            Button(enabled = !playing, onClick = {
                question = earQuestion(exercise, manual ?: earDifficulties[history.level], melody, history.weak)
            }) { Text("次の問題") }
        }
    }
}
