package com.lucrativeworm.seekframe.ml.lite

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Kotlin tokenizer must split text exactly as Hugging Face `tokenizers` does, or the lite text
 * encoder sees different input from the one it was tested with. The fixture holds the reference
 * ids for Wikipedia and subtitle sentences in seven languages, plus edge cases.
 *
 * Needs the 2 MB vocabulary, which isn't in git: point SEEKFRAME_LITE_VOCAB at
 * seekframe-minilm-vocab.tsv to run it (skipped otherwise).
 */
@RunWith(RobolectricTestRunner::class)
class UnigramTokenizerTest {

    private val vocab = System.getenv("SEEKFRAME_LITE_VOCAB")?.let(::File)

    @Test
    fun `matches the reference tokenizer`() {
        assumeTrue("SEEKFRAME_LITE_VOCAB not set", vocab?.exists() == true)
        val tokenizer = UnigramTokenizer.load(vocab!!)
        val lines = javaClass.classLoader!!.getResourceAsStream("lite/tokenizer-fixture.jsonl")!!
            .bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
        var mismatches = 0
        for (line in lines) {
            val o = JSONObject(line)
            val text = o.getString("text")
            val expected = o.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
            val actual = tokenizer.encode(text)
            if (!expected.contentEquals(actual)) {
                if (mismatches++ < 5) println("MISMATCH: $text\n  want ${expected.toList()}\n  got  ${actual.toList()}")
            }
        }
        assertEquals("of ${lines.size} texts", 0, mismatches)
    }

    @Test
    fun `truncation keeps the end marker`() {
        val t = UnigramTokenizer(listOf("<s>", "<pad>", "</s>", "<unk>", "▁a"), floatArrayOf(0f, 0f, 0f, 0f, -1f))
        assertArrayEquals(intArrayOf(0, 4, 4, 2), t.encode("a a a a", maxTokens = 4))
        assertArrayEquals(intArrayOf(0, 2), t.encode(""))
    }

    @Test
    fun `unknown characters fuse into one unk per run`() {
        val t = UnigramTokenizer(listOf("<s>", "<pad>", "</s>", "<unk>", "▁", "a"), floatArrayOf(0f, 0f, 0f, 0f, -1f, -1f))
        assertArrayEquals(intArrayOf(0, 4, 3, 5, 2), t.encode("中文a"))
    }
}
