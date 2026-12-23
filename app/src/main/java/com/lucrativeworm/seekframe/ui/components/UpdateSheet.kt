package com.lucrativeworm.seekframe.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.lucrativeworm.seekframe.update.Updater
import com.lucrativeworm.seekframe.ui.theme.Motion
import com.lucrativeworm.seekframe.ui.theme.Theme

/**
 * "A new version is ready." Offers the release's APK for this phone with Download or Ignore.
 * Download closes the sheet; progress and the install step live in [UpdateProgress] on home.
 * Ignore skips that version for good; tapping outside only hides the sheet until next launch.
 */
@Composable
fun UpdateSheet(
    release: Updater.Release?,
    installed: String,
    onDownload: () -> Unit,
    onIgnore: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Theme.colors
    val t = Theme.type
    val visible = release != null
    // Keep the last content on screen while the sheet slides away.
    var last by remember { mutableStateOf(release) }
    if (release != null) last = release
    val shown = last

    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(tween(200)), exit = fadeOut(tween(160))) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)).pointerInput(Unit) { detectTapGestures { onDismiss() } })
        }
        AnimatedVisibility(
            visible,
            enter = slideInVertically(Motion.glide()) { it },
            exit = slideOutVertically(tween(180)) { it },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    .background(c.raised)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .navigationBarsPadding()
                    .padding(horizontal = 22.dp, vertical = 20.dp),
            ) {
                if (shown == null) return@Column
                Txt("SeekFrame ${shown.version} is available", t.title, c.ink)
                Spacer(Modifier.height(8.dp))
                Txt(
                    "You have $installed. The update is a ${mb(shown.apkBytes)} download from GitHub. You can keep using the app while it downloads. Your photos, search data and settings stay as they are.",
                    t.body, c.inkSoft,
                )
                val notes = remember(shown.notes) { cleanNotes(shown.notes) }
                if (notes.isNotBlank()) {
                    Spacer(Modifier.height(14.dp))
                    Box(
                        Modifier.fillMaxWidth().heightIn(max = 180.dp).clip(RoundedCornerShape(14.dp))
                            .background(c.sunken).verticalScroll(rememberScrollState()).padding(14.dp),
                    ) { Txt(notes, t.caption, c.inkSoft) }
                }
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SheetAction("Ignore", primary = false, modifier = Modifier.weight(1f), onClick = onIgnore)
                    SheetAction("Download update", primary = true, modifier = Modifier.weight(1f), onClick = onDownload)
                }
            }
        }
    }
}

/**
 * The app update on home, for whoever draws it. [state] ticks throughout a download, so it's held
 * as a State and only read by the composables that show it.
 */
class HomeUpdate(
    private val updater: State<Updater.State>,
    val onDownload: () -> Unit,
    val onCancel: () -> Unit,
    val onInstall: () -> Unit,
    val onDismiss: () -> Unit,
) {
    val state: Updater.State get() = updater.value

    /** A few words for the compact header, or null when there's nothing going on. */
    val brief: String? get() = when (val s = state) {
        is Updater.State.Downloading -> "Updating ${(s.fraction * 100).toInt()}%"
        is Updater.State.Ready -> "Update ready"
        else -> null
    }
}

private val Updater.State.Downloading.fraction: Float
    get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f

/** The update's download at the top of home: progress, then Install, or Try again if it failed. */
@Composable
fun UpdateProgress(update: HomeUpdate, modifier: Modifier = Modifier) {
    val c = Theme.colors
    val t = Theme.type
    val state = update.state
    val visible = state is Updater.State.Downloading || state is Updater.State.Ready || state is Updater.State.Failed
    // Keep the last content on screen while the card folds away.
    var last by remember { mutableStateOf(state) }
    if (visible) last = state
    AnimatedVisibility(
        visible,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut(tween(160)) + shrinkVertically(Motion.glide()),
    ) {
        Column(
            modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.raised)
                .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        ) {
            val shown = last
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    when (shown) {
                        is Updater.State.Downloading -> {
                            Txt("Downloading SeekFrame ${shown.release.version}", t.label, maxLines = 1)
                            Txt("${mb(shown.bytes)} of ${mb(shown.total)}", t.caption, c.inkSoft)
                        }
                        is Updater.State.Ready -> {
                            Txt("SeekFrame ${shown.release.version} is ready", t.label, maxLines = 1)
                            Txt("If Android asks, allow installs from SeekFrame", t.caption, c.inkSoft)
                        }
                        is Updater.State.Failed -> {
                            Txt("The update didn't download", t.label, maxLines = 1)
                            Txt(shown.message, t.caption, c.safelight)
                        }
                        else -> {}
                    }
                }
                when (shown) {
                    is Updater.State.Ready -> CardAction("Install", update.onInstall)
                    is Updater.State.Failed -> CardAction("Try again", update.onDownload)
                    else -> {}
                }
                val downloading = shown is Updater.State.Downloading
                IconButton(
                    Glyph.Close,
                    if (downloading) "Cancel update download" else "Dismiss",
                    tint = c.inkSoft,
                    onClick = if (downloading) update.onCancel else update.onDismiss,
                )
            }
            if (shown is Updater.State.Downloading) {
                val fraction by animateFloatAsState(shown.fraction, tween(250), label = "update")
                Box(Modifier.padding(end = 10.dp, bottom = 10.dp).fillMaxWidth().height(4.dp).clip(CircleShape).background(c.sunken)) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(CircleShape).background(c.safelight))
                }
            }
        }
    }
}

@Composable
private fun CardAction(label: String, onClick: () -> Unit) {
    val c = Theme.colors
    Box(
        Modifier.padding(start = 10.dp).squish(onClick = onClick).clip(CircleShape).background(c.safelight)
            .padding(horizontal = 16.dp, vertical = 9.dp),
    ) { Txt(label, Theme.type.label, c.onSafelight, maxLines = 1) }
}

@Composable
private fun SheetAction(label: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = Theme.colors
    Box(
        modifier.squish(pressedScale = 0.95f, onClick = onClick).clip(RoundedCornerShape(16.dp))
            .background(if (primary) c.safelight else c.sunken).padding(vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Txt(label, Theme.type.label, if (primary) c.onSafelight else c.ink) }
}

private fun mb(bytes: Long): String = "%.0f MB".format(bytes / 1_048_576.0)

/** GitHub's generated notes, minus markdown noise and the trailing changelog link. */
private fun cleanNotes(md: String): String = md.lines()
    .filterNot { it.startsWith("**Full Changelog**") }
    .map { line ->
        line.replace(Regex("^#+\\s*"), "")
            .replace(Regex("^\\s*[*-]\\s+"), "• ")
            .replace(Regex("\\s+by @\\S+ in https://\\S+"), "")
            .replace("**", "")
    }
    .joinToString("\n")
    .replace(Regex("\n{3,}"), "\n\n")
    .trim()
