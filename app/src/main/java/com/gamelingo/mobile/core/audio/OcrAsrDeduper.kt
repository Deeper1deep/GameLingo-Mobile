package com.gamelingo.mobile.core.audio

/**
 * Stops the same dialogue being translated twice when it arrives both as
 * on-screen text (OCR) and as recognised speech (ASR).
 *
 * The comparison is SEQUENTIAL (longest common subsequence over the token
 * order), not a word-set overlap: the same words in a different order are
 * a different line. And three kinds of token are protected — a near match
 * that differs in any of them is never a duplicate, however similar the
 * rest is, because suppressing it would silently drop the corrected line:
 *  - negation ("we should go" vs "we should not go"),
 *  - numbers ("level 5" vs "level 6", "five" vs "six"),
 *  - names (a capitalised mid-sentence token on either side must appear
 *    on the other; ASR casing is unreliable, so the check is on the
 *    normalised token, not on its case there).
 *
 * A line with too few words is never treated as a duplicate (short
 * interjections repeat legitimately).
 */
class OcrAsrDeduper(private val windowMillis: Long = 6_000L, private val minWords: Int = 3) {

    private data class Token(val normalized: String, val nameLike: Boolean)

    private data class Seen(val tokens: List<Token>, val atMillis: Long, val fromAudio: Boolean)

    private val recent = ArrayDeque<Seen>()

    fun words(text: String): Set<String> =
        tokens(text).map { it.normalized }.toSet()

    /** True when [text] from this source duplicates a line from the OTHER source just before. */
    @Synchronized
    fun isDuplicate(text: String, fromAudio: Boolean, nowMillis: Long): Boolean {
        while (recent.isNotEmpty() && nowMillis - recent.first().atMillis > windowMillis) recent.removeFirst()
        val incoming = tokens(text)
        val dup = incoming.size >= minWords && recent.any {
            it.fromAudio != fromAudio && it.tokens.size >= minWords &&
                isSameLine(it.tokens, incoming)
        }
        recent.addLast(Seen(incoming, nowMillis, fromAudio))
        if (recent.size > 32) recent.removeFirst()
        return dup
    }

    private fun tokens(text: String): List<Token> =
        TOKEN_REGEX.findAll(text).mapIndexed { index, match ->
            val raw = match.value
            Token(
                normalized = raw.lowercase().replace("'", ""),
                // A capitalised token that is not sentence-initial and not
                // an ALL-CAPS label reads as a name. The first token is
                // excluded: it is capitalised by position (and a speaker
                // label like "Roman:" must not block dedupe of the line).
                nameLike = index > 0 && raw.first().isUpperCase() &&
                    raw.any { it.isLowerCase() },
            )
        }.filter { it.normalized.isNotEmpty() }.toList()

    private fun isSameLine(a: List<Token>, b: List<Token>): Boolean {
        if (negations(a) != negations(b)) return false
        if (numbers(a) != numbers(b)) return false
        if (!namesPreserved(a, b) || !namesPreserved(b, a)) return false
        val lcs = longestCommonSubsequence(
            a.map { it.normalized },
            b.map { it.normalized },
        )
        val dice = 2.0 * lcs / (a.size + b.size)
        return dice >= SEQUENCE_SIMILARITY
    }

    private fun negations(tokens: List<Token>): List<String> =
        tokens.map { it.normalized }.filter { it in NEGATIONS }

    /** Digit runs plus number words, in order. */
    private fun numbers(tokens: List<Token>): List<String> {
        val out = ArrayList<String>()
        for (token in tokens) {
            if (token.normalized in NUMBER_WORDS) out += token.normalized
            var run = StringBuilder()
            for (ch in token.normalized) {
                if (ch.isDigit()) {
                    run.append(ch)
                } else if (run.isNotEmpty()) {
                    out += run.toString()
                    run = StringBuilder()
                }
            }
            if (run.isNotEmpty()) out += run.toString()
        }
        return out
    }

    /** Every name-like token of [from] must appear (normalised) in [into]. */
    private fun namesPreserved(from: List<Token>, into: List<Token>): Boolean {
        val available = into.map { it.normalized }.toMutableList()
        for (token in from) {
            if (!token.nameLike) continue
            if (!available.remove(token.normalized)) return false
        }
        return true
    }

    /** Classic two-row LCS over token sequences; lines here are short. */
    private fun longestCommonSubsequence(a: List<String>, b: List<String>): Int {
        var previous = IntArray(b.size + 1)
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            for (j in 1..b.size) {
                current[j] = if (a[i - 1] == b[j - 1]) {
                    previous[j - 1] + 1
                } else {
                    maxOf(previous[j], current[j - 1])
                }
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.size]
    }

    private companion object {
        const val SEQUENCE_SIMILARITY = 0.85
        val TOKEN_REGEX = Regex("[\\p{L}\\p{N}']+")

        val NEGATIONS = setOf(
            "no", "not", "never", "none", "nobody", "nothing", "nowhere",
            "neither", "nor", "dont", "doesnt", "didnt", "cant", "cannot",
            "wont", "isnt", "arent", "wasnt", "werent", "havent", "hasnt",
            "hadnt", "shouldnt", "wouldnt", "couldnt", "aint",
        )

        val NUMBER_WORDS = setOf(
            "zero", "one", "two", "three", "four", "five", "six", "seven",
            "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen",
            "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty",
            "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
            "hundred", "thousand", "million", "first", "second", "third",
        )
    }
}
