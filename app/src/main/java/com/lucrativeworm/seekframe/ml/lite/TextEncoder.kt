package com.lucrativeworm.seekframe.ml.lite

import java.io.File

/**
 * The lite text encoder: paraphrase-multilingual-MiniLM-L12-v2 with its vocabulary cut to Latin
 * script (the languages Mirage reads and writes) and its weights in int8. Turns a query, or
 * Mirage's account of a picture, into one normalised 384-number vector.
 *
 * Runs in our own small native library (src/main/cpp/minilm), which reads the int8 ONNX file and
 * does the same arithmetic as ONNX Runtime did, at a fraction of its 36 MB.
 *
 * Not thread-safe: [com.lucrativeworm.seekframe.ml.Embedder] serialises every call.
 */
class TextEncoder(model: File, vocab: File, threads: Int) : AutoCloseable {

    private val tokenizer = UnigramTokenizer.load(vocab)
    private var handle: Long = nativeLoad(model.absolutePath, threads)

    /** Mean of the last hidden states over every token, at unit length. */
    fun embed(text: String): FloatArray {
        check(handle != 0L) { "TextEncoder closed" }
        return nativeEmbed(handle, tokenizer.encode(text, MAX_TOKENS))
    }

    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private companion object {
        // Long enough for a busy picture's objects plus a receipt's worth of text.
        const val MAX_TOKENS = 256

        init {
            System.loadLibrary("seekframe_lite")
        }

        @JvmStatic external fun nativeLoad(path: String, threads: Int): Long
        @JvmStatic external fun nativeEmbed(handle: Long, ids: IntArray): FloatArray
        @JvmStatic external fun nativeClose(handle: Long)
    }
}
