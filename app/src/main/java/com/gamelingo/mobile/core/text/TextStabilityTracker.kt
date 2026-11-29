package com.gamelingo.mobile.core.text

/**
 * Watches raw OCR output and says when a line is stable enough to translate.
 *
 * A line becomes accepted once its comparison key stayed similar across
 * [requiredReadings] consecutive captures. Similarity (not exact equality)
 * is deliberate: OCR flickers on low-quality video text ("nice" -> "nlce"),
 * and exact matching would keep resetting the counter, delaying or dropping
 * lines that were actually stable on screen.
 *
 * Deliberately tiny and allocation-free-ish: it runs on every capture frame.
 */
class TextStabilityTracker(
    private val requiredReadings: Int = DEFAULT_REQUIRED_READINGS,
    private val similarityThreshold: Float = DEFAULT_SIMILARITY_THRESHOLD,
    private val confidentLength: Int = DEFAULT_CONFIDENT_LENGTH,
) {

    private var lastKey: String? = null
    private var consecutive: Int = 0

    /**
     * @return true when this reading completes enough similar readings in a
     * row, meaning the text is stable enough to translate.
     *
     * Latency vs flicker: a full subtitle line (key of at least
     * [confidentLength] characters) is accepted on its FIRST reading. Long
     * lines are almost never OCR noise, and waiting a whole extra capture
     * interval was the single biggest delay between a subtitle appearing and
     * its translation starting. Short fragments (single-word barks) still
     * need [requiredReadings] sightings: they are exactly where OCR flicker
     * lives.
     */
    fun offer(raw: String, confidence: Float? = null): Boolean {
        val key = TextNormalizer.comparisonKey(raw)
        if (key.isEmpty()) {
            reset()
            return false
        }
        val previous = lastKey
        if (previous != null &&
            TextSimilarity.similarity(key, previous) >= similarityThreshold
        ) {
            consecutive += 1
            // Track the freshest reading so drift never builds up.
            lastKey = key
        } else {
            lastKey = key
            consecutive = 1
        }
        val needed = if (key.length >= confidentLength || credibleSingleRead(key, confidence)) 1 else requiredReadings
        return consecutive >= needed
    }

    /**
     * A short line seen once is still accepted when the recogniser itself is confident AND the text
     * looks like real words (so a sentence that is on screen for under two captures is not lost).
     * Garbage or low-confidence reads keep needing two readings. Unknown confidence = old rule.
     */
    private fun credibleSingleRead(key: String, confidence: Float?): Boolean {
        if (confidence == null || confidence < SINGLE_READ_MIN_CONFIDENCE) return false
        if (key.length < SINGLE_READ_MIN_CHARS) return false
        val letters = key.count { it.isLetter() }
        if (letters * 100 < key.length * 80) return false
        if (key.any { it.isDigit() } && key.any { it.isLetter() }) return false
        if (!key.any { it in "aeiouyAEIOUY" } && key.all { it.code < 128 }) return false
        return !Regex("(.)\\1{2,}").containsMatchIn(key)
    }

    /** Clears the current run; called when the session restarts. */
    fun reset() {
        lastKey = null
        consecutive = 0
    }

    companion object {
        const val DEFAULT_REQUIRED_READINGS = 2
        const val DEFAULT_SIMILARITY_THRESHOLD = 0.8f
        const val DEFAULT_CONFIDENT_LENGTH = 20

        /** Provisional thresholds: not tuned on the phone. */
        const val SINGLE_READ_MIN_CONFIDENCE = 0.85f
        const val SINGLE_READ_MIN_CHARS = 4
    }
}
