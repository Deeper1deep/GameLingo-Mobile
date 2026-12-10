package com.gamelingo.mobile.core.text

/**
 * Prevents the same sentence from being translated twice. Identity is the
 * normalizer's comparison key plus a similarity margin, so punctuation and
 * single-letter OCR flicker ("nice" vs "nlce") do not defeat it and re-run
 * translation for the line already on screen.
 *
 * A similar-but-not-identical reading is NOT automatically the same line:
 *  - a change in the numbers or the negation ("Level 5" -> "Level 6",
 *    "go" -> "do not go") is a different line and is delivered at once
 *    (the stability tracker has already held its first sighting);
 *  - a clearly longer continuation (a typewriter line that finished
 *    growing) is delivered at once;
 *  - any other correction is delivered once it has stabilised, i.e. the
 *    same corrected reading arrived twice in a row. Alternating flicker
 *    never stabilises, so it never re-delivers, and a reading that was
 *    already delivered recently is never delivered again, so two readings
 *    alternating in pairs cannot ping-pong translations.
 *
 * Only an EXACT repeat (or [touch], an unchanged frame) slides the expiry
 * window. A similar non-matching reading does not renew it: if the text on
 * screen really settled into a different reading, that reading must not be
 * suppressed forever by its own sightings.
 */
class Deduplicator(
    private val similarityThreshold: Float = TextStabilityTracker.DEFAULT_SIMILARITY_THRESHOLD,
    private val expiryMs: Long = DEFAULT_EXPIRY_MS,
    private val exactDuplicateWindowMs: Long = EXACT_DUPLICATE_WINDOW_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var lastDeliveredKey: String? = null
    private var lastDeliveredAt: Long = 0L

    /** A similar correction seen once; delivered if the next reading confirms it. */
    private var pendingKey: String? = null

    /** Recently delivered keys, so alternating readings cannot ping-pong. */
    private val deliveredHistory = ArrayDeque<Pair<String, Long>>()

    /** @return true when this text is new or changed since the last delivery. */
    fun shouldDeliver(raw: String): Boolean {
        val key = TextNormalizer.comparisonKey(raw)
        if (key.isEmpty()) return false
        val previous = lastDeliveredKey
        val now = clock()
        // Time expiry: games repeat lines after scene changes or retries.
        // A sentence identical to the last delivery is only a duplicate while
        // it is recent; past the expiry it is a genuine repeat and must
        // translate again instead of being blocked forever.
        if (previous == null) {
            return deliver(key, now)
        }
        if (now - lastDeliveredAt >= expiryMs) {
            // Exact repeat of a line delivered earlier in this scene, with
            // other lines in between, inside the exact-duplicate window:
            // device log showed the identical line twice in one minute
            // (31-59s apart, past the 30s expiry). That is the same
            // on-screen text re-read, not a genuine repeat. A repeat of
            // the LAST line after expiry, or anything past the window,
            // is genuine (scene change / retry) and delivers.
            val exactRepeat = key != previous && deliveredHistory.any { (seen, at) ->
                seen == key && now - at < exactDuplicateWindowMs
            }
            if (exactRepeat) {
                pendingKey = null
                return false
            }
            return deliver(key, now)
        }
        if (key == previous) {
            // Still exactly the delivered text on screen: keep the window
            // sliding so a line that stays visible (an objective, a tutorial
            // hint) is not re-delivered every [expiryMs].
            lastDeliveredAt = now
            pendingKey = null
            return false
        }
        if (deliveredHistory.any { (seen, at) -> seen == key && now - at < expiryMs }) {
            // This exact reading was already translated a moment ago; the
            // screen is flickering between two readings of one line.
            pendingKey = null
            return false
        }
        // Near-duplicate of ANY recently delivered line, not just the last:
        // a static banner/credits frame interleaved with real dialogue
        // produced 4-5 OCR variants seconds apart ("Sara Forbes" /
        // "Sana Forbes" / "daniel smich"), each defeating last-line dedup
        // because a different line had been delivered in between. A variant
        // this close to a recent delivery, with no number/negation change
        // and no clear typewriter growth, is the same on-screen text.
        val nearDuplicate = deliveredHistory.any { (seen, at) ->
            seen != previous && now - at < NEAR_DUPLICATE_WINDOW_MS &&
                TextSimilarity.similarity(key, seen) >= NEAR_DUPLICATE_THRESHOLD &&
                !MeaningfulTextChange.numbersOrNegationChanged(seen, key) &&
                !MeaningfulTextChange.clearlyLonger(seen, key)
        }
        if (nearDuplicate) {
            pendingKey = null
            return false
        }
        if (TextSimilarity.similarity(key, previous) < similarityThreshold) {
            return deliver(key, now)
        }
        // Similar to the delivered line, but not identical. The expiry
        // window is deliberately NOT renewed here.
        if (MeaningfulTextChange.numbersOrNegationChanged(previous, key) ||
            MeaningfulTextChange.clearlyLonger(previous, key)
        ) {
            return deliver(key, now)
        }
        val pending = pendingKey
        if (pending != null &&
            (key == pending ||
                (TextSimilarity.similarity(key, pending) >= similarityThreshold &&
                    !MeaningfulTextChange.numbersOrNegationChanged(pending, key) &&
                    !MeaningfulTextChange.clearlyLonger(pending, key)))
        ) {
            // The correction stabilised: two consecutive readings agree on
            // the new text, so it replaces the delivered one.
            return deliver(key, now)
        }
        pendingKey = key
        return false
    }

    private fun deliver(key: String, now: Long): Boolean {
        lastDeliveredKey = key
        lastDeliveredAt = now
        pendingKey = null
        deliveredHistory.addLast(key to now)
        while (deliveredHistory.size > HISTORY_SIZE) deliveredHistory.removeFirst()
        return true
    }

    /**
     * The screen did not change since the last delivery, so the delivered text
     * is still on screen: keep it counted as recent.
     */
    fun touch() {
        if (lastDeliveredKey != null) lastDeliveredAt = clock()
    }

    fun reset() {
        lastDeliveredKey = null
        lastDeliveredAt = 0L
        pendingKey = null
        deliveredHistory.clear()
    }

    companion object {
        /** How long an identical repeat counts as a duplicate of the last line. */
        const val DEFAULT_EXPIRY_MS = 30_000L

        /** Window for fuzzy near-duplicate suppression across interleaved lines. */
        const val NEAR_DUPLICATE_WINDOW_MS = 60_000L

        /**
         * Window in which an EXACT repeat (with other lines delivered in
         * between) is still the same on-screen text, even past
         * [DEFAULT_EXPIRY_MS]. Longer than a subtitle's lifetime, shorter
         * than a scene change, so genuine later repeats still deliver.
         */
        const val EXACT_DUPLICATE_WINDOW_MS = 90_000L

        /**
         * Deliberately high: genuine fast dialogue lines differ far more
         * than OCR variants of one banner. Number/negation changes and
         * typewriter growth bypass it regardless of similarity.
         */
        const val NEAR_DUPLICATE_THRESHOLD = 0.85f
        private const val HISTORY_SIZE = 24
    }
}

/**
 * Changes inside an otherwise similar line that change its meaning, shared
 * by the deduplicator, the stability tracker and the presence tracker.
 * Inputs are comparison keys (lowercase, letters/digits/spaces), so
 * "don't" arrives as "dont".
 */
internal object MeaningfulTextChange {

    private val NEGATIONS = setOf(
        "no", "not", "never", "none", "nobody", "nothing", "nowhere",
        "neither", "nor", "dont", "doesnt", "didnt", "cant", "cannot",
        "wont", "isnt", "arent", "wasnt", "werent", "havent", "hasnt",
        "hadnt", "shouldnt", "wouldnt", "couldnt", "aint",
    )

    private val NUMBER_WORDS = setOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven",
        "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen",
        "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty",
        "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
        "hundred", "thousand", "million", "first", "second", "third",
    )

    private fun tokens(key: String): List<String> =
        key.split(' ').filter { it.isNotEmpty() }

    /** Digit runs plus number words, in order: "level 5" -> ["5"]. */
    private fun numbers(key: String): List<String> {
        val out = ArrayList<String>()
        for (token in tokens(key)) {
            if (token in NUMBER_WORDS) out += token
            var run = StringBuilder()
            for (ch in token) {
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

    private fun negations(key: String): List<String> =
        tokens(key).filter { it in NEGATIONS }

    /** True when the numbers or the negation differ between two similar keys. */
    fun numbersOrNegationChanged(a: String, b: String): Boolean =
        numbers(a) != numbers(b) || negations(a) != negations(b)

    /**
     * True when [new] continues [old] (typewriter growth) by a clear margin:
     * at least a few characters and a quarter again as long. Small growth is
     * handled by the stabilised-correction path instead of delivering at once.
     */
    fun clearlyLonger(old: String, new: String): Boolean {
        if (new.length <= old.length) return false
        val added = new.length - old.length
        if (added < MIN_CLEAR_GROWTH_CHARS) return false
        if (added * 4 < old.length) return false
        return new.startsWith(old) ||
            TextSimilarity.similarity(old, new) >= TextStabilityTracker.DEFAULT_SIMILARITY_THRESHOLD
    }

    /**
     * True when one key is a grown/shrunk prefix of the other by at least a
     * few characters: a typewriter line still revealing itself (or OCR
     * dropping its tail), not a settled line.
     */
    fun prefixLengthChange(a: String, b: String): Boolean {
        if (a == b) return false
        val shorter = if (a.length < b.length) a else b
        val longer = if (a.length < b.length) b else a
        return longer.length - shorter.length >= MIN_PREFIX_CHANGE_CHARS &&
            longer.startsWith(shorter)
    }

    private const val MIN_CLEAR_GROWTH_CHARS = 8
    private const val MIN_PREFIX_CHANGE_CHARS = 3
}
