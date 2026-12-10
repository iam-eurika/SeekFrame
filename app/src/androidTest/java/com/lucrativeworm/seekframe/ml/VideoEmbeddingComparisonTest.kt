package com.lucrativeworm.seekframe.ml

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lucrativeworm.seekframe.data.Photo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * Compares ways of giving a video to EmbeddingGemma 2, on real videos with searches whose right
 * answers are known. It's a measurement, not a pass/fail check: it prints a report, and is skipped
 * when the model or the videos aren't on the phone. How to run it: "Comparing video indexing" in
 * the README.
 *
 * Pictures only: sound would blur what the number of frames does.
 */
@RunWith(AndroidJUnit4::class)
class VideoEmbeddingComparisonTest {

    private enum class Way(val label: String) {
        /** What the app does now: [VideoIndexer.indexFrames], one vector per new scene. */
        FRAMES("Single frames"),
        /** The frames the app's sound pass uses per window, without the sound. */
        CLIP_2("2-frame clips"),
        /** One frame a second, the model's own video sampling, in 5 second pieces. */
        CLIP_5("5-frame clips"),
        /** What passing the model an MP4 does: one frame a second, at most 32, for one vector. */
        WHOLE("Whole video"),
    }

    private class Moment(val video: String, val startMs: Long, val vector: FloatArray)

    /** [query] should find [video], between [startMs] and [endMs]. */
    private data class Answer(val video: String, val startMs: Long, val endMs: Long, val query: String)

    /** [videoRank] is where the first right video came; [jumped] whether it opened at the right time. */
    private data class Score(val videoRank: Int, val jumped: Boolean)

    private class Cost(var decodeMs: Long = 0, var embedMs: Long = 0, var vectors: Int = 0, var images: Int = 0)

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun compareWaysOfEmbeddingVideo() = runBlocking<Unit> {
        val model = listOfNotNull(
            File(DIR, BundledModel.FILE_NAME),
            context.getExternalFilesDir(null)?.let { File(it, BundledModel.FILE_NAME) },
            File(context.filesDir, "models/${BundledModel.FILE_NAME}"),
        ).firstOrNull { it.canRead() && it.length() > 0 }
        assumeTrue("${BundledModel.FILE_NAME} isn't on this phone", model != null)
        val list = File(DIR, "videos/queries.tsv")
        assumeTrue("No $list", list.canRead())

        val answers = parse(list.readLines())
        // Every file counts, with a search or not: the others are what the right one has to beat.
        val videos = File(DIR, "videos").listFiles().orEmpty().filter { it.name != list.name && !it.name.startsWith(".") }.sortedBy { it.name }
        val unknown = answers.map { it.video }.toSet() - videos.map { it.name }.toSet()
        assertTrue("queries.tsv names videos that aren't there: $unknown", unknown.isEmpty())
        assertTrue("queries.tsv has no searches", answers.isNotEmpty())

        val embedder = Embedder(context)
        try {
            embedder.load(ModelStore.Source.Bundled(model!!))
            // The first run of each input shape compiles and allocates; keep that out of the timings.
            val blank = Bitmap.createBitmap(THUMB, THUMB, Bitmap.Config.ARGB_8888)
            embedder.embedImage(blank, background = true)
            embedder.embedClipTagged(List(2) { blank })
            embedder.embedClipTagged(List(5) { blank })

            val moments = Way.entries.associateWith { ArrayList<Moment>() }
            val costs = Way.entries.associateWith { Cost() }
            val failures = LinkedHashMap<Way, String>()
            var totalMs = 0L
            videos.forEachIndexed { i, pushed ->
                // The media service may not read /data/local/tmp, but it can read our cache.
                val file = pushed.copyTo(File(context.cacheDir, "compare-${pushed.name}"), overwrite = true)
                try {
                    val durationMs = duration(file)
                    totalMs += durationMs
                    say("${pushed.name} (${durationMs / 1000} s), ${i + 1} of ${videos.size}")
                    // Start with a different way each time, so a warming phone doesn't slow the same one.
                    for (k in Way.entries.indices) {
                        val way = Way.entries[(i + k) % Way.entries.size]
                        if (way in failures) continue
                        try {
                            moments.getValue(way) += embed(way, embedder, file, pushed.name, durationMs, costs.getValue(way))
                        } catch (e: Exception) {
                            Log.e(TAG, "${way.label} failed on ${pushed.name}", e)
                            failures[way] = "${pushed.name}: ${e.message}"
                        }
                    }
                } finally {
                    file.delete()
                }
            }

            val searches = answers.groupBy { it.query }
            val vectors = searches.keys.associateWith { embedder.embedText(it) }
            val ways = Way.entries - failures.keys
            val scores = ways.associateWith { way ->
                searches.map { (query, right) -> score(moments.getValue(way), vectors.getValue(query), right) }
            }
            say(report(embedder, videos.size, totalMs, searches.keys.toList(), scores, costs))
            assertTrue("Some ways failed: $failures", failures.isEmpty())
        } finally {
            embedder.close()
        }
    }

    /** The scoring, on vectors where the answers are obvious. Needs no model. */
    @Test
    fun scoringFollowsTheBestMomentOfEachVideo() {
        val query = floatArrayOf(1f, 0f)
        val moments = listOf(
            Moment("a", 0, floatArrayOf(0.2f, 0f)),
            Moment("a", 10_000, floatArrayOf(0.8f, 0f)),
            Moment("b", 0, floatArrayOf(0.9f, 0f)),
            Moment("b", 5_000, floatArrayOf(0.85f, 0f)),
        )
        // b's two moments are both ahead of a's best, but it's still only one video ahead.
        assertEquals(Score(2, true), score(moments, query, listOf(Answer("a", 12_000, 14_000, "q"))))
        assertEquals(Score(2, false), score(moments, query, listOf(Answer("a", 0, 4_000, "q"))))
        // Several right answers: the first one found counts.
        val either = listOf(Answer("a", 0, 1_000, "q"), Answer("b", 0, 1_000, "q"))
        assertEquals(Score(1, true), score(moments, query, either))
        assertEquals(
            listOf(Answer("a.mp4", 62_500, 70_000, "a dog jumps")),
            parse(listOf("# video\tfrom\tto\tsearch", "", "a.mp4\t1:02.5\t70\ta dog jumps")),
        )
    }

    private suspend fun embed(way: Way, embedder: Embedder, file: File, name: String, durationMs: Long, cost: Cost): List<Moment> {
        val started = SystemClock.elapsedRealtime()
        var embedMs = 0L
        suspend fun timed(images: Int, work: suspend () -> Pair<FloatArray, String>): Pair<FloatArray, String> {
            val t = SystemClock.elapsedRealtime()
            return work().also {
                embedMs += SystemClock.elapsedRealtime() - t
                cost.images += images
            }
        }
        val out = LinkedHashMap<Long, Moment>()
        if (way == Way.FRAMES) {
            val video = Photo(id = 1, uri = Uri.fromFile(file).toString(), durationMs = durationMs)
            val decoded = VideoIndexer(context).indexFrames(
                video, resumeFrom = null, pace = {},
                embed = { frame -> timed(1) { embedder.embedImageTagged(frame, background = true) } },
                // A moment is saved again when it grows, so key by its start.
                commit = { list, _ -> list.forEach { out[it.startMs] = Moment(name, it.startMs, it.vector!!) } },
            )
            check(decoded) { "couldn't be decoded" }
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, Uri.fromFile(file))
                for ((start, times) in pieces(way, durationMs)) {
                    // Exact frames, not the nearest keyframe: keyframes can be seconds apart, which
                    // would hand the model the same picture several times.
                    val frames = times.mapNotNull {
                        retriever.getScaledFrameAtTime(it * 1000, MediaMetadataRetriever.OPTION_CLOSEST, THUMB, THUMB)
                    }
                    if (frames.isEmpty()) continue
                    val (vector, _) = timed(frames.size) { embedder.embedClipTagged(frames) }
                    frames.forEach { it.recycle() }
                    out[start] = Moment(name, start, vector)
                }
            } finally {
                retriever.release()
            }
            check(out.isNotEmpty()) { "couldn't be decoded" }
        }
        cost.embedMs += embedMs
        cost.decodeMs += SystemClock.elapsedRealtime() - started - embedMs
        cost.vectors += out.size
        return out.values.toList()
    }

    /** What to embed: where each piece starts, and the times of its frames. */
    private fun pieces(way: Way, durationMs: Long): List<Pair<Long, List<Long>>> {
        if (way == Way.WHOLE) {
            val seconds = (durationMs / 1000).coerceAtLeast(1).toInt()
            val count = minOf(seconds, MAX_WHOLE_FRAMES)
            return listOf(0L to List(count) { it * seconds / count * 1000L })
        }
        val offsets = if (way == Way.CLIP_2) {
            List(2) { VideoIndexer.WINDOW_MS * (2 * it + 1) / 4 }
        } else {
            List(5) { it * 1000L }
        }
        return (0L until durationMs.coerceAtLeast(1) step VideoIndexer.WINDOW_MS).mapNotNull { start ->
            val times = offsets.map { start + it }.filter { it < durationMs }
            when {
                times.isNotEmpty() -> start to times
                // A video too short for the first offset still needs a vector.
                start == 0L -> 0L to listOf(0L)
                else -> null
            }
        }
    }

    /** Ranks videos as the app does, each by its best moment, which is also where it opens. */
    private fun score(moments: List<Moment>, query: FloatArray, right: List<Answer>): Score {
        val ranked = moments.groupBy { it.video }.values
            .map { list -> list.map { it to VideoIndexer.dot(it.vector, query) }.maxBy { it.second } }
            .sortedByDescending { it.second }
            .map { it.first }
        val at = ranked.indexOfFirst { m -> right.any { it.video == m.video } }
        check(at >= 0) { "No vectors for ${right.map { it.video }}" }
        val opened = ranked[at]
        return Score(
            at + 1,
            // Opening up to one window early still plays into the moment.
            right.any { it.video == opened.video && opened.startMs in (it.startMs - VideoIndexer.WINDOW_MS)..it.endMs },
        )
    }

    private fun report(
        embedder: Embedder, videos: Int, totalMs: Long, queries: List<String>,
        scores: Map<Way, List<Score>>, costs: Map<Way, Cost>,
    ) = buildString {
        val minutes = totalMs / 60_000.0
        appendLine("$videos videos, ${"%.1f".format(Locale.US, minutes)} min, ${queries.size} searches, on ${embedder.backend}")
        appendLine()
        appendLine("%-14s %9s %9s %11s | %8s %8s %12s %12s".format("", "video 1st", "video top3", "right time", "vectors", "images", "decode s/min", "embed s/min"))
        for ((way, list) in scores) {
            val c = costs.getValue(way)
            fun of(n: Int) = "$n/${list.size}"
            appendLine(
                "%-14s %9s %10s %11s | %8d %8d %12.1f %12.1f".format(
                    Locale.US, way.label,
                    of(list.count { it.videoRank == 1 }), of(list.count { it.videoRank <= 3 }),
                    of(list.count { it.videoRank == 1 && it.jumped }),
                    c.vectors, c.images, c.decodeMs / 1000.0 / minutes, c.embedMs / 1000.0 / minutes,
                )
            )
        }
        appendLine()
        appendLine("Each search: the right video's place, * if it opened at the right time")
        appendLine(scores.keys.joinToString("") { "%-15s".format(it.label) } + "search")
        queries.forEachIndexed { i, query ->
            appendLine(scores.values.joinToString("") { "%-15s".format("${it[i].videoRank}${if (it[i].jumped) "*" else ""}") } + query)
        }
    }

    /** Lines of `video<TAB>from<TAB>to<TAB>search`, with times as seconds or m:ss; # starts a comment. */
    private fun parse(lines: List<String>): List<Answer> = lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { line ->
        val parts = line.split('\t').map { it.trim() }
        require(parts.size == 4) { "Expected video, from, to and search, separated by tabs: $line" }
        Answer(parts[0], millis(parts[1]), millis(parts[2]), parts[3])
    }

    private fun millis(time: String): Long =
        (time.split(':').fold(0.0) { total, part -> total * 60 + part.toDouble() } * 1000).toLong()

    private fun duration(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.fromFile(file))
            checkNotNull(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()) { "${file.name} has no length" }
        } finally {
            retriever.release()
        }
    }

    /** To logcat, and to the terminal `am instrument` runs in. */
    private fun say(text: String) {
        text.lines().forEach { Log.i(TAG, it) }
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(0, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$text") })
    }

    private companion object {
        const val TAG = "VideoComparison"
        const val DIR = "/data/local/tmp/aigallery"
        /** Same size as [VideoIndexer] decodes. */
        const val THUMB = 448
        const val MAX_WHOLE_FRAMES = 32
    }
}
