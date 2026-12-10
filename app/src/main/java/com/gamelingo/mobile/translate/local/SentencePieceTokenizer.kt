package com.gamelingo.mobile.translate.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure-Kotlin SentencePiece unigram tokenizer for the downloadable EN→AR Marian model.
 *
 * The model cannot ship the native sentencepiece library without an NDK build, so
 * this implements the same algorithm (unigram Viterbi with Metaspace
 * pre-tokenization) in Kotlin. Verified token-for-token against the reference
 * `transformers` MarianTokenizer output for the whole game-dialogue test set
 * (see SentencePieceTokenizerTest).
 *
 * Encoding: text -> pieces -> model input ids (+ EOS).
 * Decoding: model output ids -> pieces -> detokenized Arabic text.
 */
class SentencePieceTokenizer private constructor(
    private val pieces: Array<String>,
    private val scores: FloatArray,
    private val modelIds: IntArray,
    private val decodeTable: Array<String?>,
    private val byFirstChar: Map<Char, IntArray>,
    private val unkModelId: Int,
    private val eosModelId: Int,
    private val padModelId: Int,
) {

    /** The text encodes to more tokens than the model accepts; never silently cut. */
    class InputTooLongException(val tokenCount: Int, val maxTokens: Int) :
        Exception("local_input_too_long: $tokenCount tokens > $maxTokens")

    companion object {
        private const val METASPACE = '▁'
        private const val MAX_PIECE_CHARS = 32

        /** Hard encoder limit: inputs above this must be chunked, not truncated. */
        const val MAX_INPUT_TOKENS = 480
        /** Score given to the fallback one-char unknown transition. */
        private const val UNK_SCORE = -20f

        /** Parses the enar_tokenizer.json asset shipped inside the model bundle. */
        fun load(jsonText: String): SentencePieceTokenizer {
            val root = Json.parseToJsonElement(jsonText).jsonObject
            val enc = root.getValue("enc").jsonArray
            val dec = root.getValue("dec").jsonArray
            val n = enc.size
            val pieces = Array(n) { i -> enc[i].jsonArray[0].jsonPrimitive.content }
            val scores = FloatArray(n) { i -> enc[i].jsonArray[1].jsonPrimitive.float }
            val modelIds = IntArray(n) { i -> enc[i].jsonArray[2].jsonPrimitive.int }
            val decodeTable = Array(dec.size) { i ->
                val el = dec[i]
                if (el is JsonNull) null else el.jsonPrimitive.content
            }
            val groups = HashMap<Char, MutableList<Int>>()
            for (i in 0 until n) {
                val first = pieces[i].firstOrNull() ?: continue
                groups.getOrPut(first) { ArrayList() }.add(i)
            }
            return SentencePieceTokenizer(
                pieces = pieces,
                scores = scores,
                modelIds = modelIds,
                decodeTable = decodeTable,
                byFirstChar = groups.mapValues { it.value.toIntArray() },
                unkModelId = root.getValue("unk_id").jsonPrimitive.int,
                eosModelId = root.getValue("eos_id").jsonPrimitive.int,
                padModelId = root.getValue("pad_id").jsonPrimitive.int,
            )
        }
    }

    /**
     * Encodes [text] into model input ids, EOS-terminated, matching
     * MarianTokenizer. Throws [InputTooLongException] above
     * [MAX_INPUT_TOKENS] instead of silently dropping the tail of the line:
     * callers chunk long text on sentence boundaries (see [LocalTextChunker])
     * or fall back to another engine.
     */
    fun encode(text: String): IntArray {
        val tokens = viterbi(normalize(text))
        if (tokens.size > MAX_INPUT_TOKENS) {
            throw InputTooLongException(tokens.size, MAX_INPUT_TOKENS)
        }
        val out = IntArray(tokens.size + 1)
        for (i in tokens.indices) out[i] = tokens[i]
        out[tokens.size] = eosModelId
        return out
    }

    /** Token count [encode] would produce (without EOS); used to size chunks. */
    fun tokenCount(text: String): Int = viterbi(normalize(text)).size

    /** Decodes model output ids back to Arabic text. Stops at EOS/PAD. */
    fun decode(ids: IntArray): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id == eosModelId || id == padModelId) break
            when (val piece = decodeTable.getOrNull(id)) {
                null, "<s>" -> Unit
                "<unk>" -> sb.append('⁇')
                else -> sb.append(piece)
            }
        }
        return sb.toString().replace(METASPACE, ' ').trim()
    }

    /** Metaspace pre-tokenization: collapse whitespace, prefix the word marker. */
    private fun normalize(text: String): String {
        val collapsed = text.trim().replace(Regex("\\s+"), " ")
        return METASPACE + collapsed.replace(' ', METASPACE)
    }

    /**
     * Unigram Viterbi segmentation. Known pieces starting at each position compete
     * on cumulative score; an unknown single-char transition keeps the lattice
     * connected for characters the model never saw (emitted as the unk id, exactly
     * like the reference tokenizer maps uncovered pieces to <unk>).
     */
    private fun viterbi(text: String): List<Int> {
        val len = text.length
        val best = DoubleArray(len + 1) { Double.NEGATIVE_INFINITY }
        val back = IntArray(len + 1) { -1 }
        best[0] = 0.0
        for (i in 0 until len) {
            if (best[i] == Double.NEGATIVE_INFINITY) continue
            var matched = false
            val candidates = byFirstChar[text[i]]
            if (candidates != null) {
                for (pieceIdx in candidates) {
                    val piece = pieces[pieceIdx]
                    if (piece.length > MAX_PIECE_CHARS) continue
                    if (text.startsWith(piece, i)) {
                        matched = true
                        val end = i + piece.length
                        val score = best[i] + scores[pieceIdx]
                        if (score > best[end]) {
                            best[end] = score
                            back[end] = pieceIdx
                        }
                    }
                }
            }
            if (!matched) {
                val score = best[i] + UNK_SCORE
                if (score > best[i + 1]) {
                    best[i + 1] = score
                    back[i + 1] = Int.MIN_VALUE
                }
            }
        }
        val out = ArrayList<Int>()
        var pos = len
        while (pos > 0) {
            when (val pieceIdx = back[pos]) {
                -1 -> break
                Int.MIN_VALUE -> {
                    out.add(unkModelId)
                    pos -= 1
                }
                else -> {
                    out.add(modelIds[pieceIdx])
                    pos -= pieces[pieceIdx].length
                }
            }
        }
        out.reverse()
        return out
    }
}

/**
 * Pure sentence-boundary chunking for local engines with hard token budgets.
 * Long input is split BEFORE it can hit an input/output limit, so no part of
 * a line is ever silently cut: sentences are packed greedily up to [limit]
 * (measured by [measure], e.g. tokenizer tokens or chars), an over-long
 * sentence falls back to clause punctuation, then words, and only a single
 * over-long word is hard-split. Chunk order and wording are preserved
 * (whitespace between chunks is normalized to one space on rejoin).
 */
object LocalTextChunker {

    private val SENTENCE_END = charArrayOf('.', '!', '?', '…', '؟', '\n')
    private val CLAUSE_END = charArrayOf(',', ';', ':', '،', '؛', '—', '–')

    /** Splits [text] into sentences, keeping terminal punctuation attached. */
    fun splitSentences(text: String): List<String> = splitKeeping(text, SENTENCE_END)

    /**
     * Chunks [text] so every chunk measures at most [limit] under [measure].
     * Empty/blank input yields no chunks; input already within [limit] is
     * returned as one chunk, unchanged apart from trimming.
     */
    fun chunk(text: String, limit: Int, measure: (String) -> Int = { it.length }): List<String> {
        require(limit > 0) { "chunk limit must be positive" }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (measure(trimmed) <= limit) return listOf(trimmed)
        val pieces = ArrayList<String>()
        for (sentence in splitSentences(trimmed)) {
            if (measure(sentence) <= limit) {
                pieces.add(sentence)
            } else {
                pieces.addAll(splitOversized(sentence, limit, measure))
            }
        }
        // Greedy pack: neighbouring pieces share a chunk while they fit, so a
        // long paragraph costs as few inferences as the budget allows.
        val chunks = ArrayList<String>()
        var current = StringBuilder()
        for (piece in pieces) {
            val candidate = if (current.isEmpty()) piece else "$current $piece"
            if (current.isNotEmpty() && measure(candidate) > limit) {
                chunks.add(current.toString())
                current = StringBuilder(piece)
            } else {
                current = StringBuilder(candidate)
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        return chunks
    }

    private fun splitOversized(text: String, limit: Int, measure: (String) -> Int): List<String> {
        val out = ArrayList<String>()
        for (clause in splitKeeping(text, CLAUSE_END)) {
            if (measure(clause) <= limit) {
                out.add(clause)
                continue
            }
            var current = StringBuilder()
            for (word in clause.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                if (measure(word) > limit) {
                    if (current.isNotEmpty()) {
                        out.add(current.toString())
                        current = StringBuilder()
                    }
                    out.addAll(hardSplit(word, limit, measure))
                    continue
                }
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (current.isNotEmpty() && measure(candidate) > limit) {
                    out.add(current.toString())
                    current = StringBuilder(word)
                } else {
                    current = StringBuilder(candidate)
                }
            }
            if (current.isNotEmpty()) out.add(current.toString())
        }
        return out
    }

    /** Last resort for one unbreakable token: split by measured size. */
    private fun hardSplit(word: String, limit: Int, measure: (String) -> Int): List<String> {
        val out = ArrayList<String>()
        var start = 0
        while (start < word.length) {
            var end = start + 1
            while (end < word.length && measure(word.substring(start, end + 1)) <= limit) end++
            out.add(word.substring(start, end))
            start = end
        }
        return out
    }

    /** Splits after each char in [enders] (plus closing quotes/brackets), trimmed. */
    private fun splitKeeping(text: String, enders: CharArray): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            if (text[i] in enders) {
                var end = i + 1
                while (end < text.length && text[end] in "\"')]}»") end++
                // A '.' between digits (3.5) or inside an ellipsis run is not
                // a boundary unless followed by space/end.
                val boundary = end >= text.length || text[end].isWhitespace()
                if (boundary) {
                    text.substring(start, end).trim().takeIf { it.isNotEmpty() }?.let(out::add)
                    start = end
                    i = end
                    continue
                }
            }
            i++
        }
        text.substring(start).trim().takeIf { it.isNotEmpty() }?.let(out::add)
        return out
    }
}
