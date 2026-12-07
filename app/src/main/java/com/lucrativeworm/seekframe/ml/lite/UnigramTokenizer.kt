package com.lucrativeworm.seekframe.ml.lite

import java.io.File
import java.text.Normalizer

/**
 * SentencePiece Unigram tokenizer, matching Hugging Face `tokenizers` for the XLM-R vocabulary the
 * lite text encoder uses: NFKC normalisation, split on whitespace, "▁" before every word, then the
 * most likely segmentation of each word (Viterbi). Characters the vocabulary can't spell become one
 * `<unk>` per run.
 *
 * The vocabulary file has one `piece<TAB>score` per line; the line number is the token id.
 */
class UnigramTokenizer(pieces: List<String>, scores: FloatArray) {

    private val ids = HashMap<String, Int>(pieces.size * 2)
    private val scores: FloatArray = scores
    private val maxPieceChars: Int
    private val unkScore: Float

    init {
        var longest = 1
        pieces.forEachIndexed { id, p ->
            ids[p] = id
            longest = maxOf(longest, p.codePointCount(0, p.length))
        }
        maxPieceChars = longest
        // Same penalty as `tokenizers`: worse than any real piece, so <unk> is a last resort.
        unkScore = (scores.minOrNull() ?: 0f) - UNK_PENALTY
    }

    /** Token ids for [text] wrapped in `<s>` … `</s>`, at most [maxTokens] long in all. */
    fun encode(text: String, maxTokens: Int = Int.MAX_VALUE): IntArray {
        val body = ArrayList<Int>()
        for (word in words(normalize(text))) segment(META + word, body)
        val keep = minOf(body.size, maxOf(0, maxTokens - 2))
        return IntArray(keep + 2).also { out ->
            out[0] = BOS
            for (i in 0 until keep) out[i + 1] = body[i]
            out[keep + 1] = EOS
        }
    }

    private fun words(text: String): List<String> = text.split(WHITESPACE).filter { it.isNotEmpty() }

    /** Best segmentation of one word into [out]: Viterbi over code points. */
    private fun segment(word: String, out: MutableList<Int>) {
        val starts = IntArray(word.codePointCount(0, word.length) + 1)
        run {
            var i = 0; var k = 0
            while (i < word.length) { starts[k++] = i; i += Character.charCount(word.codePointAt(i)) }
            starts[k] = word.length
        }
        val n = starts.size - 1
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }.also { it[0] = 0f }
        val fromPos = IntArray(n + 1) { -1 }
        val fromId = IntArray(n + 1) { -1 }
        for (i in 0 until n) {
            if (best[i] == Float.NEGATIVE_INFINITY) continue
            var single = false
            val limit = minOf(n, i + maxPieceChars)
            for (j in i + 1..limit) {
                val id = ids[word.substring(starts[i], starts[j])] ?: continue
                if (j == i + 1) single = true
                val s = best[i] + scores[id]
                if (s > best[j]) { best[j] = s; fromPos[j] = i; fromId[j] = id }
            }
            if (!single) {
                val s = best[i] + unkScore
                if (s > best[i + 1]) { best[i + 1] = s; fromPos[i + 1] = i; fromId[i + 1] = UNK }
            }
        }
        val path = ArrayList<Int>()
        var j = n
        while (j > 0) { path += fromId[j]; j = fromPos[j] }
        path.reverse()
        // Runs of unknown characters within a word become a single <unk>, as `tokenizers` does.
        var previousUnk = false
        for (id in path) {
            if (id != UNK || !previousUnk) out += id
            previousUnk = id == UNK
        }
    }

    companion object {
        const val BOS = 0
        const val PAD = 1
        const val EOS = 2
        const val UNK = 3
        private const val META = "▁"
        private const val UNK_PENALTY = 10f
        private val WHITESPACE = Regex("\\s+")

        fun load(file: File): UnigramTokenizer {
            val pieces = ArrayList<String>(120_000)
            val scores = ArrayList<Float>(120_000)
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val tab = line.lastIndexOf('\t')
                    require(tab >= 0) { "Bad vocabulary line: $line" }
                    pieces += line.substring(0, tab)
                    scores += line.substring(tab + 1).toFloat()
                }
            }
            return UnigramTokenizer(pieces, scores.toFloatArray())
        }

        /**
         * SentencePiece's "nmt_nfkc": NFKC, control characters dropped, tabs and line breaks read
         * as spaces.
         */
        fun normalize(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in Normalizer.normalize(text, Normalizer.Form.NFKC)) {
                when {
                    ch == '\t' || ch == '\n' || ch == '\r' -> sb.append(' ')
                    ch.code < 0x20 || ch.code == 0x7F -> {}
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}
