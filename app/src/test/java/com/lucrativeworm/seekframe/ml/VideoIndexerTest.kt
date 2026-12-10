package com.lucrativeworm.seekframe.ml

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.test.core.app.ApplicationProvider
import com.lucrativeworm.seekframe.data.MomentKind
import com.lucrativeworm.seekframe.data.Photo
import com.lucrativeworm.seekframe.data.VideoMoment
import com.lucrativeworm.seekframe.data.VideoMoment_
import com.lucrativeworm.seekframe.testing.TestDb
import com.lucrativeworm.seekframe.testing.axis
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.objectbox.kotlin.boxFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Which scenes of a video end up in the database, with decoding and the model faked. */
@RunWith(RobolectricTestRunner::class)
class VideoIndexerTest {

    @get:Rule val db = TestDb()

    private val moments get() = db.store.boxFor<VideoMoment>()
    private val photos get() = db.store.boxFor<Photo>()
    private val indexer = VideoIndexer(ApplicationProvider.getApplicationContext())

    @Before fun setUp() {
        mockkConstructor(MediaMetadataRetriever::class)
        every { anyConstructed<MediaMetadataRetriever>().setDataSource(any<Context>(), any()) } returns Unit
        every { anyConstructed<MediaMetadataRetriever>().release() } returns Unit
        every { anyConstructed<MediaMetadataRetriever>().getScaledFrameAtTime(any(), any(), any(), any()) } answers {
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        }
    }

    @After fun tearDown() = unmockkConstructor(MediaMetadataRetriever::class)

    /** Frames look alike here, so one is embedded every 10 s; [vector] decides what is a new scene. */
    private suspend fun index(video: Photo, resumeFrom: VideoMoment? = null, vector: () -> FloatArray) =
        indexer.indexFrames(
            video, resumeFrom,
            pace = {},
            embed = { vector() to "m" },
            commit = { list, doneMs ->
                video.framesDoneMs = doneMs
                moments.put(list)
                photos.put(video)
            },
        )

    private fun video(durationMs: Long) =
        Photo(uri = "content://v/1", isVideo = true, durationMs = durationMs).also { photos.put(it) }

    private fun saved() = moments.query().order(VideoMoment_.startMs).build().use { it.find() }

    @Test
    fun `every scene is saved, back to back`() = runBlocking<Unit> {
        var n = 0
        assertTrue(index(video(60_000)) { axis(n++) })

        val all = saved()
        assertEquals(listOf(0L, 10_000L, 20_000L, 30_000L, 40_000L, 50_000L), all.map { it.startMs })
        assertEquals(listOf(10_000L, 20_000L, 30_000L, 40_000L, 50_000L, 60_000L), all.map { it.endMs })
        assertTrue(all.all { it.kind == MomentKind.FRAME })
    }

    @Test
    fun `an unchanging video is one moment`() = runBlocking<Unit> {
        assertTrue(index(video(60_000)) { axis(0) })
        assertEquals(listOf(0L to 60_000L), saved().map { it.startMs to it.endMs })
    }

    @Test
    fun `a stopped pass keeps its scenes and resumes without doubling them`() = runBlocking<Unit> {
        val video = video(200_000)
        var n = 0
        val stopped = runCatching { index(video) { if (n == 12) throw CancellationException("stopped") else axis(n++) } }
        assertTrue(stopped.exceptionOrNull() is CancellationException)
        assertTrue("progress was saved part-way", video.framesDoneMs in 1 until 200_000)
        val before = saved()
        assertTrue(before.size > 1)

        assertTrue(index(video, resumeFrom = before.last()) { axis(n++) })

        val all = saved()
        assertEquals(all.size, all.map { it.startMs }.distinct().size)
        assertEquals(0L, all.first().startMs)
        assertEquals(200_000L, all.last().endMs)
        all.zipWithNext { a, b -> assertEquals("no gaps or overlaps", a.endMs, b.startMs) }
    }
}
