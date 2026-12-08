package com.lucrativeworm.seekframe.ui.components

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lucrativeworm.seekframe.R
import com.lucrativeworm.seekframe.ml.EmbedderLoader
import com.lucrativeworm.seekframe.ui.theme.GalleryTheme
import com.lucrativeworm.seekframe.ui.theme.Theme
import kotlin.math.exp
import kotlin.math.min

/**
 * The launch splash: logo and name over ink, with the loading bar at the bottom, covering the app
 * while EmbeddingGemma 2 is read into memory so the gallery opens with search ready instead of a
 * "needs the model" message. The runtimes report no progress, so the
 * bar is paced by how long the last load took, holds short of the end until the load really
 * finishes, then fills and fades away.
 */
@Composable
fun ModelLoadingOverlay(visible: Boolean, load: EmbedderLoader.Load?) {
    AnimatedVisibility(visible = visible, enter = androidx.compose.animation.EnterTransition.None, exit = fadeOut(tween(320, delayMillis = 180))) {
        // Always the ink palette, so it carries straight on from the system splash (ink too).
        GalleryTheme(dark = true) {
            val c = Theme.colors
            val t = Theme.type
            val fraction = remember { Animatable(0f) }
            var seen by remember { mutableStateOf(false) }

            LaunchedEffect(load) {
                if (load == null) {
                    // Finished (or there was nothing to load): fill the bar on the way out.
                    if (seen) fraction.animateTo(1f, tween(180))
                    return@LaunchedEffect
                }
                seen = true
                while (true) {
                    withFrameMillis { }
                    val elapsed = (SystemClock.elapsedRealtime() - load.startedAt).coerceAtLeast(0)
                    fraction.snapTo(maxOf(fraction.value, paced(elapsed, load.expectedMs)))
                }
            }

            Box(
                Modifier
                    .fillMaxSize()
                    .background(c.canvas)
                    // Nothing underneath is usable yet.
                    .pointerInput(Unit) { awaitEachGesture { awaitPointerEvent().changes.forEach { it.consume() } } }
                    .safeDrawingPadding()
                    .padding(horizontal = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    // The launcher icon, drawn the way the launcher does: the adaptive foreground
                    // (108dp with a 72dp safe zone) over its ink tile, cropped to a rounded square.
                    Box(
                        Modifier
                            .size(96.dp)
                            .clip(RoundedCornerShape(26.dp))
                            .background(colorResource(R.color.ic_launcher_background)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painterResource(R.drawable.ic_launcher_foreground),
                            contentDescription = null,
                            modifier = Modifier.requiredSize(144.dp),
                        )
                    }
                    Spacer(Modifier.height(20.dp))
                    Txt(stringResource(R.string.app_name), t.display)
                }
                // The bar sits at the foot of the screen, clear of the centred logo.
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier
                            .widthIn(max = 220.dp)
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(c.raised),
                    ) {
                        Box(
                            Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(fraction.value)
                                .clip(RoundedCornerShape(2.dp))
                                .background(c.safelight),
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Txt(
                        if (seen) "Loading the search model…" else "Getting ready…",
                        t.caption.copy(textAlign = TextAlign.Center), c.inkSoft,
                    )
                }
            }
        }
    }
}

/**
 * Up to 90% over the expected time, then creeps toward 98% without ever claiming to be done:
 * only the real end of the load fills the bar.
 */
private fun paced(elapsedMs: Long, expectedMs: Long): Float {
    val expected = expectedMs.coerceAtLeast(500).toFloat()
    val x = elapsedMs / expected
    return if (x <= 1f) 0.9f * x
    else min(0.98f, 0.9f + 0.08f * (1f - exp(-(x - 1f))))
}
