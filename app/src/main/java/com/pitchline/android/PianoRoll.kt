package com.pitchline.android

import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.roundToInt

val pitchNames = listOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
fun noteName(midi: Int) = "${pitchNames[Math.floorMod(midi, 12)]}${Math.floorDiv(midi, 12) - 1}"

enum class RollTool(val title: String) {
    SELECT("選択"), MULTI("複数"), RANGE("範囲"), DRAW("描画"),
}

data class Viewport(val left: Float, val top: Float, val pixelsPerSecond: Float, val rowHeight: Float) {
    fun time(x: Float, keyboard: Float) = left + (x - keyboard) / pixelsPerSecond
    fun pitch(y: Float, timeline: Float) = top - (y - timeline) / rowHeight + 0.5f
}

private class RollPaths {
    var viewport: Viewport? = null
    val series = mutableMapOf<String, Path>()
}

@Composable
fun rememberRollViewport(project: Project): MutableState<Viewport?> = rememberSaveable(
    project.id, project.analysisKey,
    stateSaver = listSaver(
        save = { if (it == null) listOf(-1f) else listOf(it.left, it.top, it.pixelsPerSecond, it.rowHeight) },
        restore = { if (it.size == 4) Viewport(it[0], it[1], it[2], it[3]) else null },
    ),
) { mutableStateOf(null) }

enum class StudioGraph(val label: String, val axis: String) {
    PITCH("ピッチ", "音高"), ERROR("セント偏差", "cent"), WAVE("波形", "振幅"), LEVEL("音量", "dBFS"),
    SPECTROGRAM("スペクトログラム", "Hz"),
}

@Composable
fun PianoRoll(
    editor: EditorState,
    playhead: State<Long>,
    model: MainModel,
    tool: RollTool,
    snap: Boolean,
    wave: Boolean,
    loop: IntRange?,
    enabled: Boolean,
    compact: Boolean,
    viewportState: MutableState<Viewport?>,
    mode: StudioMode,
    graph: StudioGraph,
    showRaw: Boolean,
    selectedTrack: String?,
    keyAdjusted: Boolean,
    focus: PracticeRegion?,
    modifier: Modifier = Modifier,
) {
    val project = editor.project
    val analysis = editor.analysis
    val notes = project.history.notes
    val editable = mode == StudioMode.EDIT
    val comparison = mode == StudioMode.COMPARISON
    val primary = if (mode == StudioMode.ANALYSIS) editor.inspection ?: analysis else analysis
    val chosen = editor.comparison.tracks.firstOrNull { it.id == selectedTrack }
    val duration = project.info.seconds.toFloat()
    val frameSeconds = analysis.hop.toFloat() / project.info.rate
    val center = remember(project.id, project.analysisKey) {
        val values = notes.map { it.center }.sorted()
        values.getOrElse((values.size * 0.66).toInt()) { 67f }
    }
    val current by rememberUpdatedState(editor)
    val timeRange by rememberUpdatedState(loop)
    val target by produceState<Target?>(null, analysis, notes, project.info.rate, editable) {
        value = if (editable && notes.any { it.controls != Controls() || it.drawing.isNotEmpty() }) withContext(Dispatchers.Default) {
            targetCurve(analysis, notes, project.info.rate)
        } else null
    }
    val keyboard = 49.dp
    val timeline = if (wave && !compact) 49.dp else if (wave) 40.dp else 28.dp
    var viewport by viewportState
    LaunchedEffect(focus) {
        if (focus != null) viewport = viewport?.copy(left = (focus.start.toFloat() - 0.25f).coerceAtLeast(0f))
            ?: Viewport((focus.start.toFloat() - 0.25f).coerceAtLeast(0f), center + 3, 100f, 25f)
    }
    var draggingRange by remember(project.id) { mutableStateOf<IntRange?>(null) }
    val paints = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("monospace", Typeface.NORMAL) }
    }
    fun defaultViewport(span: Float, row: Float): Viewport {
        val initial = notes.firstOrNull()?.start?.times(frameSeconds)?.minus(0.25f)?.coerceAtLeast(0f) ?: 0f
        return Viewport(initial.coerceAtMost((duration - span).coerceAtLeast(0f)), (center + 3).coerceAtMost(105f), 1f, row)
    }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val keyWidth = with(LocalDensity.current) { keyboard.toPx() }
    val visiblePixels = (canvasSize.width - keyWidth).coerceAtLeast(1f)
    val visibleSpan = viewport?.let { visiblePixels / it.pixelsPerSecond } ?: minOf(5f, maxOf(duration, 1.5f))
    val visibleStart = viewport?.left ?: defaultViewport(visibleSpan, 1f).left
    val tileStep = (visibleSpan / 8).coerceAtLeast(0.04f)
    val tile = SpectrogramTile(floor(visibleStart / tileStep).toDouble() * tileStep,
        visibleSpan.toDouble() + tileStep, visiblePixels.toInt().coerceIn(100, 420))
    val paths = remember(primary, analysis, editor.trackAnalyses, editor.comparison, chosen, target, graph,
        canvasSize, compact, wave, showRaw, keyAdjusted) { RollPaths() }
    val chosenClock = chosen?.sync(project.analysisKey)
    val spectrum by produceState<SpectrogramFrame?>(null, graph, project.id, project.analysisKey, tile,
        comparison, editor.comparison.baseVisible, chosen?.id, chosen?.visible, chosen?.color, chosenClock) {
        value = if (graph == StudioGraph.SPECTROGRAM && canvasSize.width > 0) {
            delay(110)
            try {
                model.spectrogram(editor, tile, comparison, chosen)
            } catch (error: CancellationException) {
                throw error
            } catch (_: java.io.IOException) {
                SpectrogramFrame(tile, emptyList())
            }
        } else null
    }

    Canvas(modifier
        .onSizeChanged { canvasSize = it }
        .semantics { contentDescription = if (graph == StudioGraph.SPECTROGRAM) "時間軸スペクトログラム" else "ピアノロール、${notes.size} 音" }
        .pointerInput(project.id, project.analysisKey, tool, snap, wave, compact, enabled, editable, graph) {
            if (!enabled) return@pointerInput
            val key = keyboard.toPx()
            val ruler = timeline.toPx()
            val width = (size.width - key).coerceAtLeast(1f)
            fun fallback() = defaultViewport(minOf(5f, maxOf(duration, 1.5f)), (if (compact) 23.dp else 25.dp).toPx())
                .copy(pixelsPerSecond = width / minOf(5f, maxOf(duration, 1.5f)))
            fun restricted(view: Viewport) = view.copy(
                left = view.left.coerceIn(0f, (duration - width / view.pixelsPerSecond).coerceAtLeast(0f)),
                top = view.top.coerceIn(37f, 110f),
            )
            fun hit(point: Offset, v: Viewport): Note? {
                if (!editable || point.x < key || point.y < ruler) return null
                val t = v.time(point.x, key) / frameSeconds
                val pitch = v.pitch(point.y, ruler)
                return current.project.history.notes.firstOrNull {
                    t >= it.start && t < it.end && abs(pitch - it.displayMidi) < 0.59f
                }
            }

            var lastTap = 0L
            var lastPoint = Offset.Unspecified
            awaitEachGesture {
                val start = awaitFirstDown(requireUnconsumed = false)
                val original = viewport ?: fallback()
                val pressed = hit(start.position, original)
                val firstFrame = (original.time(start.position.x, key) / frameSeconds).roundToInt().coerceIn(0, analysis.f0.lastIndex)
                val drawNote = if (editable && tool == RollTool.DRAW && start.position.x >= key && start.position.y >= ruler)
                    current.project.history.notes.firstOrNull { firstFrame in it.start until it.end } else null
                val samples = linkedMapOf<Int, CurvePoint>()
                fun point(where: Offset, note: Note): CurvePoint {
                    val f = (original.time(where.x, key) / frameSeconds).roundToInt().coerceIn(note.start, note.end - 1)
                    return CurvePoint(f, original.pitch(where.y, ruler).coerceIn(27f, 112f))
                }
                if (drawNote != null) samples[firstFrame] = point(start.position, drawNote)
                var mode = ""
                var moving = false
                var total = Offset.Zero
                var latest = start.position
                do {
                    val event = awaitPointerEvent()
                    val primary = event.changes.firstOrNull { it.id == start.id }
                    if (event.changes.count { it.pressed } > 1) {
                        if (moving && mode != "pinch") model.finishGesture()
                        draggingRange = null
                        mode = "pinch"
                        moving = true
                        val old = viewport ?: original
                        val zoom = event.calculateZoom().coerceIn(0.55f, 1.8f)
                        val pan = event.calculatePan()
                        val focal = event.calculateCentroid(useCurrent = false)
                        if (focal != Offset.Unspecified) {
                            val pps = (old.pixelsPerSecond * zoom).coerceIn(width / maxOf(duration, 2f), width / 0.55f)
                            val row = (old.rowHeight * zoom).coerceIn(10.dp.toPx(), 58.dp.toPx())
                            viewport = restricted(Viewport(
                                old.time(focal.x, key) - (focal.x + pan.x - key) / pps,
                                old.pitch(focal.y, ruler) + (focal.y + pan.y - ruler) / row - 0.5f, pps, row,
                            ))
                        }
                        event.changes.forEach { it.consume() }
                    } else if (primary?.pressed == true && mode != "pinch") {
                        total += primary.position - latest
                        latest = primary.position
                        if (!moving && total.getDistance() >= viewConfiguration.touchSlop) {
                            moving = true
                            mode = when {
                                tool == RollTool.RANGE && start.position.x >= key -> "range"
                                drawNote != null -> "draw"
                                start.position.x >= key && start.position.y < ruler -> "seek"
                                pressed != null && abs(total.y) > abs(total.x) * 1.05f -> "transpose"
                                else -> "pan"
                            }
                            if (mode == "draw" || mode == "transpose") {
                                val edit = requireNotNull(if (mode == "draw") drawNote else pressed)
                                if (edit.id !in current.selected) model.select(edit.id, tool == RollTool.MULTI)
                                model.beginGesture()
                            }
                        }
                        if (moving) {
                            val at = original.time(latest.x, key).coerceIn(0f, duration)
                            when (mode) {
                                "pan" -> viewport = restricted(original.copy(left = original.left - total.x / original.pixelsPerSecond,
                                    top = original.top + total.y / original.rowHeight))
                                "seek" -> Unit
                                "transpose" -> model.moveGesture((-total.y / original.rowHeight).roundToInt(), snap)
                                "range" -> {
                                    val last = (at / frameSeconds).roundToInt().coerceIn(0, analysis.f0.lastIndex)
                                    draggingRange = minOf(firstFrame, last)..maxOf(firstFrame, last)
                                }
                                "draw" -> {
                                    val note = requireNotNull(drawNote)
                                    val value = point(latest, note)
                                    samples[value.frame] = value
                                    model.draw(note.id, samples.values)
                                }
                            }
                            primary.consume()
                        }
                    }
                } while (event.changes.any { it.pressed })
                val releaseTime = original.time(latest.x, key).coerceIn(0f, duration)
                when {
                    moving && (mode == "transpose" || mode == "draw") -> model.finishGesture()
                    moving && mode == "seek" -> model.seek((releaseTime * project.info.rate).toLong())
                    moving && mode == "range" -> {
                        draggingRange?.let(model::selectRange)
                        draggingRange = null
                    }
                    !moving && start.position.x >= key -> {
                        val now = SystemClock.uptimeMillis()
                        val note = pressed
                        val doubleTap = note != null && now - lastTap <= viewConfiguration.doubleTapTimeoutMillis &&
                            lastPoint != Offset.Unspecified && (lastPoint - latest).getDistance() < 28.dp.toPx()
                        if (doubleTap) {
                            val length = ((note.end - note.start) * frameSeconds * 2.2f).coerceIn(0.65f, 4f)
                            val pps = width / length
                            viewport = restricted(Viewport((note.start + note.end) * frameSeconds / 2 - length / 2,
                                note.displayMidi + (size.height - ruler) / (2 * original.rowHeight), pps, original.rowHeight))
                            model.select(note.id, false)
                            model.seek((note.start.toLong() * analysis.hop))
                            lastTap = 0
                        } else {
                            if (editable && start.position.y >= ruler) {
                                if (drawNote != null) {
                                    model.select(drawNote.id, false)
                                    model.beginGesture()
                                    model.draw(drawNote.id, samples.values)
                                    model.finishGesture()
                                } else model.select(note?.id, tool == RollTool.MULTI)
                            }
                            model.seek((releaseTime * project.info.rate).toLong())
                            lastTap = now
                            lastPoint = latest
                        }
                    }
                }
            }
        }
    ) {
        val key = keyboard.toPx()
        val ruler = timeline.toPx()
        if (size.width <= key || size.height <= ruler) return@Canvas
        val width = size.width - key
        val span = minOf(5f, maxOf(duration, 1.5f))
        val v = viewport ?: defaultViewport(span, (if (compact) 23.dp else 25.dp).toPx())
            .copy(pixelsPerSecond = width / span)
        fun x(t: Float) = key + (t - v.left) * v.pixelsPerSecond
        fun y(note: Float) = ruler + (v.top - note + 0.5f) * v.rowHeight
        fun label(value: String, xx: Float, yy: Float, tint: Int, font: Float) {
            paints.color = tint
            paints.textSize = font
            drawContext.canvas.nativeCanvas.drawText(value, xx, yy, paints)
        }
        val right = v.left + width / v.pixelsPerSecond
        val lowest = floor(v.pitch(size.height, ruler) - 1).toInt()
        val highest = ceil(v.top + 1).toInt()
        drawRect(Color(0xFF14171B))
        if (graph == StudioGraph.PITCH) clipRect(top = ruler) {
            for (pitch in lowest..highest) {
                val black = Math.floorMod(pitch, 12) in listOf(1, 3, 6, 8, 10)
                val top = y(pitch + 0.5f)
                if (black) drawRect(Color(0xFF101318), Offset(key, top), Size(width, v.rowHeight))
                drawLine(if (pitch % 12 == 0) Color(0xFF353940) else Color(0xFF24282F),
                    Offset(key, top), Offset(size.width, top), strokeWidth = 1f)
                drawRect(if (black) Color(0xFF2A2C33) else Color(0xFFCDD0D4), Offset(0f, top), Size(key, v.rowHeight - 1f))
                label(noteName(pitch), 9.dp.toPx(), top + v.rowHeight * 0.68f,
                    if (black) 0xFFAAAFBB.toInt() else 0xFF32363E.toInt(), 10.dp.toPx().coerceAtMost(v.rowHeight * 0.63f))
            }
        }
        val tick = listOf(0.1f, 0.25f, 0.5f, 1f, 2f, 5f, 10f, 30f, 60f, 120f, 300f, 600f, 1800f)
            .firstOrNull { it * v.pixelsPerSecond >= 58.dp.toPx() } ?: 3600f
        val firstTick = floor(v.left / tick).toInt()
        val lastTick = ceil(right / tick).toInt()
        clipRect(left = key) {
            drawRect(Color(0xFF202329), Offset(key, 0f), Size(width, ruler))
            if (wave) {
                val waveform = primary.waveform
                val first = (v.left / duration * waveform.size).toInt().coerceIn(0, waveform.lastIndex)
                val last = ceil(right / duration * waveform.size).toInt().coerceIn(first, waveform.lastIndex)
                val skip = ((last - first) / width).toInt().coerceAtLeast(1)
                val baseline = ruler - 10.dp.toPx()
                for (i in first..last step skip) {
                    val xx = x(i.toFloat() / waveform.size * duration)
                    val amplitude = waveform[i].coerceIn(0f, 1f) * 9.dp.toPx()
                    drawLine(Color(0xFF607471), Offset(xx, baseline - amplitude), Offset(xx, baseline + amplitude), 1.dp.toPx())
                }
            }
            if (graph == StudioGraph.SPECTROGRAM) {
                val rendered = spectrum?.takeIf { it.tile == tile }
                if (rendered == null || rendered.lanes.isEmpty()) {
                    label(if (rendered == null) "解析中…" else "表示できる音源がありません",
                        key + 10.dp.toPx(), ruler + 28.dp.toPx(), 0xFFCBCDD2.toInt(), 12.dp.toPx())
                } else {
                    val laneHeight = (size.height - ruler) / rendered.lanes.size
                    val left = x(rendered.tile.origin.toFloat())
                    val rightEdge = x((rendered.tile.origin + rendered.tile.duration).toFloat())
                    clipRect(top = ruler) {
                        rendered.lanes.forEachIndexed { index, lane ->
                            val top = ruler + laneHeight * index
                            drawImage(lane.bitmap, dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                                dstSize = IntSize((rightEdge - left).roundToInt().coerceAtLeast(1), laneHeight.roundToInt().coerceAtLeast(1)))
                            drawLine(Color(lane.color), Offset(key, top), Offset(size.width, top), 2.dp.toPx())
                            for (hz in listOf(125, 500, 2000, 8000)) {
                                val y = top + laneHeight * (1f - spectrogramBandPosition(hz.toFloat()))
                                drawLine(Color(0x406B707B), Offset(key, y), Offset(size.width, y))
                                label(if (hz >= 1000) "${hz / 1000}k" else "$hz",
                                    key + 4.dp.toPx(), (y + 10.dp.toPx()).coerceAtMost(top + laneHeight - 2.dp.toPx()),
                                    0xFFF4F5F6.toInt(), 9.dp.toPx())
                            }
                        }
                    }
                }
            }
            for (i in firstTick..lastTick) {
                val seconds = i * tick
                val xx = x(seconds)
                drawLine(Color(0xFF353940), Offset(xx, 0f), Offset(xx, size.height), 1f)
                label(timeLabel(seconds.toDouble(), tick < 1f), xx + 5.dp.toPx(), 16.dp.toPx(), 0xFFB4BAC4.toInt(), 10.dp.toPx())
            }
            val range = draggingRange ?: timeRange
            if (range != null) {
                val xx = x(range.first * frameSeconds)
                val end = x((range.last + 1) * frameSeconds)
                drawRect(Color(0x225CC8BA), Offset(xx, 0f), Size((end - xx).coerceAtLeast(0f), size.height))
                drawLine(Color(0xFF69C9B9), Offset(xx, 0f), Offset(end, 0f), 3.dp.toPx())
            }
            clipRect(top = ruler) {
                val firstFrame = (v.left / frameSeconds).toInt().coerceAtLeast(0)
                val endFrame = ceil(right / frameSeconds).toInt().coerceAtMost(analysis.f0.lastIndex)
                if (editable) {
                    val visibleStart = notes.lowerBound(firstFrame)
                    var lastX = Float.NEGATIVE_INFINITY
                    for (index in visibleStart until notes.size) {
                        val note = notes[index]
                        if (note.start > endFrame + 1) break
                        val xx = x(note.start * frameSeconds)
                        if (xx - lastX < 1 && note.id !in editor.selected) continue
                        lastX = xx
                        val yy = y(note.displayMidi) - v.rowHeight * 0.32f
                        val ww = (x(note.end * frameSeconds) - xx - 1).coerceAtLeast(2f)
                        val hh = v.rowHeight * 0.64f
                        val selected = note.id in editor.selected
                        drawRoundRect(if (selected) Color(0xFFE6A16D) else Color(0xFFAA704A),
                            Offset(xx, yy), Size(ww, hh), CornerRadius(4.dp.toPx()))
                        if (selected) drawLine(Color(0xFFFFD5A3), Offset(xx + 2f, yy + 1f), Offset(xx + ww - 2f, yy + 1f), 1f)
                        if (ww > 37.dp.toPx() && hh > 13.dp.toPx()) {
                            label(noteName(note.displayMidi.roundToInt()), xx + 5.dp.toPx(), yy + hh * 0.75f,
                                0xFF29170E.toInt(), 9.dp.toPx())
                        }
                    }
                }
                if (paths.viewport != v) {
                    paths.viewport = v
                    paths.series.clear()
                }
                fun series(
                    id: String, tint: Color, step: Double, ordinate: (Float) -> Float,
                    valueAt: (Int, Double) -> Float,
                ) {
                    val path = paths.series.getOrPut(id) {
                        val result = Path()
                        val low = maxOf(0, floor(v.left / step).toInt() - 1)
                        val high = minOf(ceil(duration / step).toInt(), ceil(right / step).toInt() + 1)
                        val bucket = ceil((high - low) / width.toDouble()).toInt().coerceAtLeast(1)
                        decimateCurve(low, high, bucket, { valueAt(it, it * step) }) { index, value, newRun ->
                            val xx = x((index * step).toFloat())
                            val yy = ordinate(value)
                            if (newRun) {
                                result.moveTo(xx, yy)
                                result.lineTo(xx + 0.6f, yy)
                            } else result.lineTo(xx, yy)
                        }
                        result
                    }
                    drawPath(path, tint, style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
                }
                val primaryStep = primary.hop.toDouble() / project.info.rate
                val editStep = analysis.hop.toDouble() / project.info.rate
                fun pitch(hz: Float) = if (hz > 0) midi(hz) else Float.NaN
                val baseColor = if (comparison) referenceColor else Color(0xFFE4E7EB)
                val showBase = !comparison || editor.comparison.baseVisible
                when (graph) {
                    StudioGraph.PITCH -> {
                        if (showBase) series("base", baseColor, primaryStep, ::y) { i, _ -> pitch(primary.f0.getOrElse(i) { 0f }) }
                        if (showRaw && mode == StudioMode.ANALYSIS) primary.rawF0?.let { values ->
                            series("raw", Color(0xFFD7AE78), primaryStep, ::y) { i, _ ->
                                if (primary.engine.usesRmvpe && primary.f0.getOrElse(i) { 0f } <= 0f) Float.NaN
                                else pitch(values.getOrElse(i) { 0f })
                            }
                        }
                        if (comparison) {
                            for (track in editor.comparison.tracks.filter(VocalTrack::visible)) {
                                val trackAnalysis = editor.trackAnalyses[track.id] ?: continue
                                val sync = track.sync(project.analysisKey)
                                val keyShift = if (keyAdjusted) (sync.confirmedKeyCents ?: 0) / 100f else 0f
                                series(track.id, Color(track.color), 0.004, ::y) { _, t ->
                                    pitch(trackAnalysis.pitchAt(sync.pitchTime(t), track.info.rate)) - keyShift
                                }
                            }
                        }
                        if (editable) target?.takeIf { it.changed }?.let { edited ->
                            series("target", Color(0xFF68E4CE), editStep, ::y) { i, _ ->
                                val value = edited.midi.getOrElse(i) { Float.NaN }
                                val source = pitch(analysis.f0.getOrElse(i) { 0f })
                                if (value.isFinite() && (abs(value - source) >= 0.002f || edited.formant[i] != 0f)) value else Float.NaN
                            }
                        }
                    }
                    StudioGraph.ERROR -> {
                        val middle = (size.height + ruler) / 2
                        val height = (size.height - ruler) * 0.46f
                        fun ordinate(cents: Float) = middle - height * cents.coerceIn(-200f, 200f) / 200
                        for (cents in listOf(-200, -100, 0, 100, 200)) {
                            val yy = ordinate(cents.toFloat())
                            drawLine(Color(0xFF353940), Offset(key, yy), Offset(size.width, yy), 1f)
                            label(cents.toString(), key + 3.dp.toPx(), yy - 2.dp.toPx(), 0xFFB4BAC4.toInt(), 9.dp.toPx())
                        }
                        val take = chosen?.let { editor.trackAnalyses[it.id] }
                        if (chosen != null && chosen.visible && take != null) {
                            val sync = chosen.sync(project.analysisKey)
                            series(chosen.id, Color(chosen.color), 0.004, ::ordinate) { _, t ->
                                100 * (pitch(take.pitchAt(sync.pitchTime(t), chosen.info.rate)) -
                                    pitch(primary.pitchAt(t, project.info.rate))) - if (keyAdjusted) sync.confirmedKeyCents ?: 0 else 0
                            }
                        }
                    }
                    StudioGraph.SPECTROGRAM -> Unit
                    StudioGraph.WAVE, StudioGraph.LEVEL -> {
                        val height = (size.height - ruler) * 0.9f
                        val bottom = size.height - (size.height - ruler) * 0.05f
                        fun amplitude(a: Analysis, info: AudioInfo, t: Double): Float {
                            if (t < 0 || t >= info.seconds) return Float.NaN
                            return if (graph == StudioGraph.WAVE) a.waveform[(t / info.seconds * a.waveform.size).toInt()]
                                else a.rms?.getOrNull((t * info.rate / a.hop).roundToInt()) ?: Float.NaN
                        }
                        fun ordinate(value: Float): Float {
                            val scaled = if (graph == StudioGraph.WAVE) value.coerceIn(0f, 1f)
                                else (1f + log10(value.coerceAtLeast(0.0001f)) / 4f).coerceIn(0f, 1f)
                            return bottom - scaled * height
                        }
                        if (showBase) series("base", baseColor, primaryStep, ::ordinate) { _, t -> amplitude(primary, project.info, t) }
                        if (comparison) for (track in editor.comparison.tracks.filter(VocalTrack::visible)) {
                            val data = editor.trackAnalyses[track.id] ?: continue
                            val sync = track.sync(project.analysisKey)
                            series(track.id, Color(track.color), data.hop.toDouble() / track.info.rate, ::ordinate) { _, t ->
                                amplitude(data, track.info, sync.audioTime(t))
                            }
                        }
                        val marks = if (graph == StudioGraph.WAVE) listOf("0", "0.5", "1") else listOf("−80", "−40", "0")
                        marks.forEachIndexed { index, mark ->
                            val yy = bottom - height * index / 2f
                            drawLine(Color(0xFF353940), Offset(key, yy), Offset(size.width, yy), 1f)
                            label(mark, key + 3.dp.toPx(), yy - 2.dp.toPx(), 0xFFB4BAC4.toInt(), 9.dp.toPx())
                        }
                    }
                }
            }
            val head = x(playhead.value.toFloat() / project.info.rate)
            drawLine(Color(0xFFFFD9A5), Offset(head, 0f), Offset(head, size.height), 1.dp.toPx())
        }
        drawRect(Color(0xFF252830), size = Size(key, ruler))
        label(graph.axis, 9.dp.toPx(), (ruler / 2 + 4.dp.toPx()), 0xFFB4BAC4.toInt(), 10.dp.toPx())
        drawLine(Color(0xFF454952), Offset(key, 0f), Offset(key, size.height), 1.dp.toPx())
        drawLine(Color(0xFF454952), Offset(0f, ruler), Offset(size.width, ruler), 1.dp.toPx())
    }
}

private fun List<Note>.lowerBound(frame: Int): Int {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) / 2
        if (this[mid].end < frame) low = mid + 1 else high = mid
    }
    return low
}

fun timeLabel(seconds: Double, fractions: Boolean = false): String {
    val total = (seconds.coerceAtLeast(0.0) * 100).toLong()
    return if (fractions) "%02d:%02d.%02d".format(total / 6000, total / 100 % 60, total % 100)
    else "%02d:%02d".format(total / 6000, total / 100 % 60)
}
