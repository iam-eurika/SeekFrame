package com.lucrativeworm.seekframe.ui.components

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.ui.unit.dp
import com.lucrativeworm.seekframe.ml.EmbedderLoader
import com.lucrativeworm.seekframe.ui.theme.Theme
import kotlin.math.exp
import kotlin.math.min

/**
 * Covers the app at launch while EmbeddingGemma 2 is read into memory, so the gallery opens with
 * search ready instead of a "needs the model" message. The runtimes report no progress, so the
 * bar is paced by how long the last load took, holds short of the end until the load really
 * finishes, then fills and fades away.
 */
@Composable
fun ModelLoadingOverlay(visible: Boolean, load: EmbedderLoader.Load?) {
    AnimatedVisibility(visible = visible, enter = androidx.compose.animation.EnterTransition.None, exit = fadeOut(tween(320, delayMillis = 180))) {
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
            Column(Modifier.fillMaxWidth()) {
                Txt("Loading the search model", t.title)
                Spacer(Modifier.height(6.dp))
                Txt(
                    if (seen) "Reading EmbeddingGemma 2 into memory so you can search by meaning."
                    else "Getting ready…",
                    t.caption, c.inkSoft,
                )
                Spacer(Modifier.height(18.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(c.sunken),
                ) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction.value)
                            .clip(RoundedCornerShape(3.dp))
                            .background(c.safelight),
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
