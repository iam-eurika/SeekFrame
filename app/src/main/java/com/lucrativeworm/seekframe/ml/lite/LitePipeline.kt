package com.lucrativeworm.seekframe.ml.lite

import android.graphics.Bitmap
import java.io.File

/**
 * Lite search: Mirage reads each picture into words, and a small multilingual text encoder turns
 * those words, and every search, into vectors in one space. About a fifth of EmbeddingGemma 2's
 * download; it can't hear, and "similar" compares what two pictures show rather than how they look.
 */
class LitePipeline private constructor(private val encoder: TextEncoder) : AutoCloseable {

    fun embedText(text: String): FloatArray = encoder.embed(text)

    fun embedImage(bitmap: Bitmap): FloatArray = encoder.embed(describe(bitmap))

    /** Mirage's reading of [bitmap] as the sentence that gets embedded. */
    fun describe(bitmap: Bitmap): String = Description.toText(Mirage.describe(bitmap))

    override fun close() = encoder.close()

    companion object {
        fun load(mirage: File, encoder: File, vocab: File): LitePipeline {
            // Cactus picks the phone's fast cores itself (at most 4). Measured on a Snapdragon 732G
            // (2 fast + 6 slow cores): its default took ~1 s a photo, forcing 4 threads ~2 s.
            Mirage.load(mirage)
            return LitePipeline(TextEncoder(encoder, vocab, threads = 2))
        }
    }
}
