package com.metrolist.desktop.ui.components

import com.metrolist.desktop.storage.Mp3Exporter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.ui.components.PlayerMenuAction
import com.metrolist.shared.ui.icons.MetrolistIcons

/** Item "Baixar MP3" do menu de cada música. */
internal fun mp3DownloadMenuAction(
    song: SongItem,
    onDismiss: () -> Unit,
): PlayerMenuAction? {
    if (!Mp3Exporter.canExport(song)) return null
    val step = Mp3Exporter.inProgress[song.id]
    return PlayerMenuAction(
        icon = MetrolistIcons.Outlined.Download,
        title = step ?: "Baixar MP3",
        description = if (step == null) "Salva em Música\\Metrolist no seu computador" else null,
        enabled = step == null,
        isLoading = step != null,
        onClick = {
            Mp3Exporter.export(song)
            onDismiss()
        },
    )
}
