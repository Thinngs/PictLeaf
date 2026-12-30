package com.eidric.imagetopdf.ui.scanner

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Respond to the space left after system bars, header and any apply error.
 * Keep the preview outside the scroll container so dragging a corner never
 * competes with vertical scrolling, even in split screen.
 */
@Composable
internal fun EditorWorkspace(
    activeTab: Int,
    tabs: @Composable () -> Unit,
    preview: @Composable () -> Unit,
    controls: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val previewPadding = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
        val controlPanel: @Composable (Modifier) -> Unit = { bounds ->
            key(activeTab) {
                Column(
                    bounds.fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    controls()
                }
            }
        }
        if (maxWidth >= 840.dp || (maxWidth >= 600.dp && maxWidth > maxHeight)) {
            val panelWidth = (maxWidth * 0.38f).coerceIn(280.dp, 376.dp)
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).then(previewPadding)) { preview() }
                Column(Modifier.width(panelWidth)) {
                    tabs()
                    controlPanel(Modifier.weight(1f))
                }
            }
        } else {
            val controlsLimit = minOf(320.dp, maxHeight * 0.45f)
            Column(Modifier.fillMaxSize()) {
                tabs()
                Box(Modifier.weight(1f).fillMaxWidth().then(previewPadding)) { preview() }
                controlPanel(Modifier.heightIn(max = controlsLimit))
            }
        }
    }
}
