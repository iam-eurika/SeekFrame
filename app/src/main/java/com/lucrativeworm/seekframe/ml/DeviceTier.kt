package com.lucrativeworm.seekframe.ml

import android.app.ActivityManager
import android.content.Context

/**
 * Whether this phone is better served by lite search than by EmbeddingGemma 2 (a 740M-parameter
 * model that wants a couple of GB of memory while it indexes). Only decides what the download card
 * recommends; the user can always pick the other.
 */
object DeviceTier {

    /** Phones sold with 6 GB or less report a little under that as total memory. */
    private const val LOW_END_BYTES = 6_500_000_000L

    fun recommendsLite(context: Context): Boolean {
        if (!LiteModel.supported) return false
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        return info.totalMem in 1 until LOW_END_BYTES
    }
}
