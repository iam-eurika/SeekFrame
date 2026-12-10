package com.lucrativeworm.seekframe.data

import androidx.exifinterface.media.ExifInterface
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** When the photo was taken, in epoch milliseconds, or null if its EXIF doesn't say. */
fun ExifInterface.takenAt(): Long? = time(
    ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
)

/** When the picture was last changed according to its EXIF, in epoch milliseconds, or null. */
fun ExifInterface.changedAt(): Long? = time(
    ExifInterface.TAG_DATETIME, ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_OFFSET_TIME,
)

private val EXIF_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

/**
 * EXIF times are wall-clock times. Newer cameras add the UTC offset; without one, the phone's own
 * time zone is the best guess. Cameras with no clock set write zeros or blanks, which don't parse.
 */
private fun ExifInterface.time(tag: String, subSecTag: String, offsetTag: String): Long? {
    // Some software writes the date with dashes.
    val text = getAttribute(tag)?.trim()?.replace('-', ':') ?: return null
    val local = runCatching { LocalDateTime.parse(text, EXIF_TIME) }.getOrNull() ?: return null
    val offset = getAttribute(offsetTag)?.trim()?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
    val millis = getAttribute(subSecTag)?.trim()?.takeWhile { it in '0'..'9' }?.take(3)?.padEnd(3, '0')?.toLong() ?: 0L
    return local.atZone(offset ?: ZoneId.systemDefault()).toInstant().toEpochMilli() + millis
}
