package com.gamelingo.mobile.core.capture

import com.gamelingo.mobile.core.text.TextNormalizer
import com.gamelingo.mobile.core.text.TextSimilarity

/**
 * Tracks where text appeared over recent frames. Subtitles change every few
 * seconds at roughly the same spot; watermarks and HUD labels sit identical
 * at one spot for a long time. That difference is the strongest signal for
 * telling them apart.
 *
 * Positions are bucketed on a coarse grid so a line that grows or shrinks a
 * little (subtitles are center-anchored) still maps to the same bucket.
 * Text identity is by similarity, not exact equality: a watermark whose
 * reading flickers by one letter is still the same static block, and two
 * stacked lines sharing a bucket do not overwrite each other.
 *
 * It also remembers which blocks were once ACCEPTED as the subtitle, so the
 * scorer can apply hysteresis: stillness alone must not push a line that
 * was already accepted below the acceptance threshold.
 */
class BlockDynamicsTracker(
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
) {

    // Position bucket -> recognized texts there, one map per processed frame.
    private val frames = ArrayDeque<Map<Long, List<String>>>()

    // Position bucket -> comparison key of the last block accepted there.
    private val acceptedByBucket = HashMap<Long, String>()

    /**
     * How subtitle-like [block] looks given recent history:
     * [DYNAMIC] = the text at this spot changed, [STATIC] = identical text at
     * this spot for [STATIC_FRAMES] or more, [NEUTRAL] = not enough history.
     * Between first sighting and [STATIC_FRAMES] the score decays gradually,
     * so a genuinely paused subtitle line is not buried immediately.
     */
    fun dynamicScore(block: RecognizedBlock): Float {
        if (frames.isEmpty()) return NEUTRAL
        val key = positionKey(block.rect)
        val previousFrames = frames.mapNotNull { it[key] }
        if (previousFrames.isEmpty()) return NEUTRAL
        val blockKey = TextNormalizer.comparisonKey(block.text)
        val changed = previousFrames.any { texts ->
            texts.none { sameText(it, blockKey) }
        }
        if (changed) return DYNAMIC
        val confirmed = previousFrames.size + 1 // including this frame
        if (confirmed >= STATIC_FRAMES) return STATIC
        return NEUTRAL - (NEUTRAL / STATIC_FRAMES) * confirmed
    }

    /** Records one processed frame. Call once per OCR run, after scoring. */
    fun offer(blocks: List<RecognizedBlock>) {
        val frame = HashMap<Long, MutableList<String>>()
        for (block in blocks) {
            frame.getOrPut(positionKey(block.rect)) { mutableListOf() } += block.text
        }
        frames.addLast(frame)
        while (frames.size > windowSize) frames.removeFirst()
    }

    /** Remembers that [block] was accepted as (part of) the subtitle. */
    fun rememberAccepted(block: RecognizedBlock) {
        if (acceptedByBucket.size > MAX_ACCEPTED_BUCKETS) acceptedByBucket.clear()
        acceptedByBucket[positionKey(block.rect)] = TextNormalizer.comparisonKey(block.text)
    }

    /** True when a similar block at this spot was accepted before. */
    fun wasAccepted(block: RecognizedBlock): Boolean {
        val accepted = acceptedByBucket[positionKey(block.rect)] ?: return false
        return sameText(accepted, TextNormalizer.comparisonKey(block.text))
    }

    fun reset() {
        frames.clear()
        acceptedByBucket.clear()
    }

    private fun sameText(previous: String, blockKey: String): Boolean {
        val previousKey = TextNormalizer.comparisonKey(previous)
        return previousKey == blockKey ||
            TextSimilarity.similarity(previousKey, blockKey) >= SAME_TEXT_SIMILARITY
    }

    private fun positionKey(rect: PixelRect): Long {
        val bx = (rect.left + rect.width / 2) / BUCKET_PX
        val by = (rect.top + rect.height / 2) / BUCKET_PX
        return (bx.toLong() shl 32) or (by.toLong() and 0xffffffffL)
    }

    companion object {
        const val NEUTRAL = 0.5f
        const val DYNAMIC = 1f
        const val STATIC = 0f

        /** Identical text at the same spot for this many frames counts as static. */
        const val STATIC_FRAMES = 8
        const val DEFAULT_WINDOW_SIZE = 10
        private const val BUCKET_PX = 96
        private const val SAME_TEXT_SIMILARITY = 0.8f
        private const val MAX_ACCEPTED_BUCKETS = 64
    }
}
