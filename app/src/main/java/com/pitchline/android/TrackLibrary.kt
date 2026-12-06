package com.pitchline.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

data class LibraryTrack(val project: Project, val track: VocalTrack?)

@Composable
fun TrackLibrary(
    projects: List<Project>, model: MainModel, references: Boolean, enabled: Boolean, open: (String, String?) -> Unit,
) {
    val entries by produceState<List<LibraryTrack>?>(null, projects, references) {
        value = model.libraryTracks(projects, references)
    }
    val tracks = entries
    if (tracks?.isEmpty() == true) {
        Text(if (references) "参考音源はまだありません。" else "比較プロジェクトの録音はまだありません。",
            style = MaterialTheme.typography.bodySmall)
    }
    for (entry in tracks.orEmpty()) {
        val track = entry.track
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Column(Modifier.weight(1f)) {
                Text(track?.name ?: entry.project.name, style = MaterialTheme.typography.titleSmall)
                Text(if (track == null) "分離ボーカル  ·  ${timeLabel(entry.project.info.seconds)}"
                    else "${entry.project.name}  ·  ${track.role.label}  ·  ${timeLabel(track.info.seconds)}",
                    style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = { open(entry.project.id, track?.id) }, enabled = enabled) {
                Text("スタジオで開く")
            }
        }
    }
}
