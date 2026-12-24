package com.comsat.audio.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.comsat.audio.captions.CaptionLine
import com.comsat.audio.captions.CaptionPhase
import com.comsat.audio.captions.CaptionState
import kotlin.math.ceil

@Composable
internal fun CaptionConsent(onEnable: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ENABLE ATC CAPTIONS?") },
        text = {
            Text(
                "The first use downloads the OpenATC English speech model (about 137 MB). " +
                    "Recognition runs on this device while the player is visible. " +
                    "No microphone or audio upload. Captions can contain mistakes.",
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = { TextButton(onClick = onEnable) { Text("ENABLE") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("CANCEL") } }
    )
}

@Composable
internal fun AtcCaptions(
    state: CaptionState,
    atcActive: Boolean,
    compact: Boolean,
    onEnable: () -> Unit,
    onRetry: () -> Unit
) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    var history by rememberSaveable(state.lines.isEmpty()) { mutableStateOf(false) }
    if (confirm) {
        CaptionConsent(
            onEnable = {
                confirm = false
                onEnable()
            },
            onDismiss = { confirm = false }
        )
    }
    if (!state.enabled) {
        if (atcActive && !compact) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                TextButton(onClick = { confirm = true }) {
                    Text("ATC CAPTIONS", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        return
    }

    val status = when (state.phase) {
        CaptionPhase.DOWNLOADING -> "ATC · DOWNLOADING ${state.percent}%"
        CaptionPhase.ERROR -> "CAPTIONS UNAVAILABLE · RETRY"
        else -> when {
            state.lines.isNotEmpty() -> null
            state.phase == CaptionPhase.LISTENING -> "ATC · LISTENING"
            atcActive -> "ATC · PREPARING"
            else -> "ATC · STANDBY"
        }
    }
    if (history && state.lines.isNotEmpty()) {
        CaptionHistory(state.lines, onDismiss = { history = false })
    }
    if (compact && !atcActive && state.lines.isEmpty()) return

    val colors = MaterialTheme.colorScheme
    val failed = state.phase == CaptionPhase.ERROR
    val accent = if (failed) colors.error else colors.primary
    val style = MaterialTheme.typography.labelSmall.copy(
        letterSpacing = 0.25.sp,
        lineHeight = 12.sp,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)
    )
    // Android rounds a paragraph's line height up to a whole pixel.
    val rowHeight = with(LocalDensity.current) { ceil(style.lineHeight.toPx()).toDp() }
    BoxWithConstraints(Modifier.fillMaxWidth().clipToBounds(), contentAlignment = Alignment.BottomStart) {
        // Leave the upper portion of even a shallow spectrum visible.
        val rows = if (!compact) 4 else if (maxHeight >= rowHeight * 4) 2 else 1
        if (compact && maxHeight < rowHeight * 2) return@BoxWithConstraints
        val action = when {
            failed -> Modifier.clickable(role = Role.Button, onClickLabel = "Retry captions", onClick = onRetry)
            status == null -> Modifier.clickable(role = Role.Button, onClickLabel = "Show ATC history") {
                history = true
            }
            else -> Modifier
        }
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).then(action),
            contentAlignment = Alignment.BottomStart
        ) {
            Box(
                modifier = Modifier.fillMaxWidth().height(rowHeight * rows).clipToBounds()
                    .background(colors.background.copy(alpha = if (compact) 0.84f else 0.62f))
                    .drawBehind { drawRect(accent.copy(alpha = 0.65f), size = Size(2.dp.toPx(), size.height)) }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.BottomStart
            ) {
                if (status != null) {
                    Text(
                        status, style = style, color = accent,
                        maxLines = rows, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterStart)
                    )
                } else {
                    // Grow the new transmission from its top edge. The column stays
                    // anchored at the bottom, pushing earlier wrapped lines upward.
                    Column(Modifier.fillMaxWidth().wrapContentHeight(Alignment.Bottom, unbounded = true)) {
                        val latest = state.lines.last().id
                        for (line in state.lines.takeLast(rows + 1)) {
                            key(line.id) {
                                val visible = remember {
                                    MutableTransitionState(line.id != latest).apply { targetState = true }
                                }
                                AnimatedVisibility(
                                    visibleState = visible,
                                    enter = expandVertically(animationSpec = tween(360), expandFrom = Alignment.Top)
                                ) {
                                    Text(
                                        line.text, style = style,
                                        color = if (line.id == latest) accent else colors.onSurface.copy(alpha = 0.76f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptionHistory(lines: List<CaptionLine>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ATC CAPTIONS") },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom)
            ) {
                items(lines.asReversed(), key = { it.id }) { line ->
                    Text(
                        line.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (line.id == lines.last().id) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("CLOSE") } }
    )
}
