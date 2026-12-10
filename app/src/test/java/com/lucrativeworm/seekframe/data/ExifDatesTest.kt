package com.lucrativeworm.seekframe.data

import androidx.exifinterface.media.ExifInterface
import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class ExifDatesTest {

    private val zone = TimeZone.getDefault()

    @Before fun setUp() = TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
    @After fun tearDown() = TimeZone.setDefault(zone)

    private fun exif(vararg tags: Pair<String, String>) = mockk<ExifInterface> {
        every { getAttribute(any()) } answers { tags.toMap()[firstArg()] }
    }

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    @Test
    fun `uses the camera's offset and fraction of a second`() {
        val e = exif(
            ExifInterface.TAG_DATETIME_ORIGINAL to "2026:07:01 12:00:00",
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL to "+02:00",
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL to "5",
        )
        assertEquals(ms("2026-07-01T10:00:00.500Z"), e.takenAt())
        assertNull("only the original time is set", e.changedAt())
    }

    @Test
    fun `without an offset the time is the phone's local time`() {
        assertEquals(ms("2026-07-01T03:00:00Z"), exif(ExifInterface.TAG_DATETIME_ORIGINAL to "2026:07:01 12:00:00").takenAt())
        assertEquals(ms("2026-07-01T03:00:00Z"), exif(ExifInterface.TAG_DATETIME to "2026-07-01 12:00:00").changedAt())
    }

    @Test
    fun `unset clocks and nonsense are ignored`() {
        assertNull(exif().takenAt())
        assertNull(exif(ExifInterface.TAG_DATETIME_ORIGINAL to "0000:00:00 00:00:00").takenAt())
        assertNull(exif(ExifInterface.TAG_DATETIME_ORIGINAL to "    :  :     :  :  ").takenAt())
    }
}
