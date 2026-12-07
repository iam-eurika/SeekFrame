package com.lucrativeworm.seekframe.ml.lite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Cactus's Mirage vision model (Apache 2.0, 21.6 MB): reads a picture and says what's in it, as
 * JSON with the scene, objects, actions and any text it can read. Runs through Cactus's runtime
 * (src/main/cpp), which Cactus ships for arm64 phones only.
 *
 * The runtime keeps one model loaded for the whole process, so this is an object. Not thread-safe:
 * [com.lucrativeworm.seekframe.ml.Embedder] serialises every call.
 */
object Mirage {

    private const val TAG = "Mirage"

    /** Whether this phone can run Mirage at all: an arm64 build of the app with the runtime linked. */
    val supported: Boolean by lazy {
        if (Build.SUPPORTED_64_BIT_ABIS.none { it == "arm64-v8a" }) return@lazy false
        runCatching { System.loadLibrary("seekframe_lite"); nativeAvailable() }
            .onFailure { Log.w(TAG, "Cactus runtime unavailable", it) }
            .getOrDefault(false)
    }

    private var loaded: String? = null

    /** [threads] 0 leaves it to Cactus: the phone's fast cores, at most 4. */
    fun load(file: File, threads: Int = 0) {
        check(supported) { "Mirage needs an arm64 phone" }
        if (loaded == file.absolutePath) return
        if (threads > 0) nativeSetThreads(threads)
        nativeLoad(file.absolutePath)
        loaded = file.absolutePath
    }

    /** Mirage's reading of [bitmap]. Transparent parts (a lifted cutout) are shown on white. */
    fun describe(bitmap: Bitmap): JSONObject {
        checkNotNull(loaded) { "Mirage not loaded" }
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        flatten(bitmap).getPixels(pixels, 0, w, 0, 0, w, h)
        val rgb = ByteArray(w * h * 3)
        for (i in pixels.indices) {
            val p = pixels[i]
            rgb[i * 3] = (p shr 16).toByte()
            rgb[i * 3 + 1] = (p shr 8).toByte()
            rgb[i * 3 + 2] = p.toByte()
        }
        // Descriptions always in English, so every photo's text lives in one language; the
        // multilingual encoder matches queries in other languages against it.
        val json = nativeDescribe(rgb, w, h, "{}", "en")
        return JSONObject(String(json, Charsets.UTF_8))
    }

    private fun flatten(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha() && bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        return out
    }

    @JvmStatic private external fun nativeAvailable(): Boolean
    @JvmStatic private external fun nativeLoad(path: String)
    @JvmStatic private external fun nativeSetThreads(threads: Int)
    @JvmStatic private external fun nativeDescribe(rgb: ByteArray, width: Int, height: Int, options: String, language: String?): ByteArray
}
