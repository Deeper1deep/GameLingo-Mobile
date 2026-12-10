package com.gamelingo.mobile.core.capture

import kotlin.math.abs

/**
 * Picks the block that is most likely the real subtitle line out of everything
 * the OCR engine saw in a frame, and rejects watermarks, logos and HUD labels.
 *
 * Signals, in order of strength:
 *  - temporal: subtitles change every few seconds; corner watermarks sit
 *    identical forever (via [BlockDynamicsTracker]);
 *  - position: subtitles sit bottom-center; blocks parked in a screen corner
 *    are penalised, but only hard when they also look like a watermark
 *    (short / ALL-CAPS). A sentence-like line in a corner is real dialogue
 *    in plenty of games and must not be crushed for its position alone;
 *  - shape: a subtitle is sentence-like (several words, mixed case), a
 *    watermark is usually a short ALL-CAPS token;
 *  - size: a subtitle line has a plausible height relative to the frame.
 *
 * A static block is damped, never fully silenced: a genuinely paused subtitle
 * line still wins over nothing, and hysteresis (via
 * [BlockDynamicsTracker.wasAccepted]) keeps a line that was already accepted
 * at or above [MIN_SCORE] however still it sits. Blocks below [MIN_SCORE]
 * are rejected, so a frame with only junk yields no line instead of
 * translating a watermark.
 */
object SubtitleBlockScorer {

    const val MIN_SCORE = 0.25f

    /**
     * "Obviously corrupted" needs two independent signals, never confidence alone
     * (stylised but readable subtitles can score low): the recogniser's own
     * confidence is known AND below [LOW_CONFIDENCE], AND the text itself looks
     * like garbage ([looksGarbled]). ML Kit documents 0 as "unavailable", so
     * unknown confidence is null and never counts. Raw OCR output is untouched.
     */
    const val LOW_CONFIDENCE = 0.5f

    fun isReadable(block: RecognizedBlock): Boolean {
        val c = block.confidence ?: return true
        return !(c < LOW_CONFIDENCE && looksGarbled(block.text))
    }

    /** Mostly symbols, or hardly any letters/digits: not words in any language. */
    fun looksGarbled(text: String): Boolean {
        val chars = text.filter { !it.isWhitespace() }
        if (chars.isEmpty()) return true
        val wordChars = chars.count { it.isLetterOrDigit() }
        return wordChars.toFloat() / chars.length < 0.6f
    }

    /** Weight of the temporal signal: static blocks keep [STATIC_KEEP] of their score. */
    private const val STATIC_KEEP = 0.5f

    /** Corner zone: block centers beyond these fractions count as corner-parked. */
    private const val CORNER_X_LOW = 0.15f
    private const val CORNER_X_HIGH = 0.85f
    private const val CORNER_Y_LOW = 0.15f
    private const val CORNER_Y_HIGH = 0.82f
    /** Corner penalty for watermark-shaped text (short or ALL-CAPS). */
    private const val CORNER_KEEP_WATERMARK = 0.35f

    /** Corner penalty for sentence-like text: position alone is weak evidence. */
    private const val CORNER_KEEP_SENTENCE = 0.65f

    /** Shape score at/above which text counts as sentence-like. */
    private const val SENTENCE_SHAPE = 0.7f

    /** Plausible subtitle-line height as a fraction of frame height. */
    private const val MIN_HEIGHT_FRACTION = 0.01f
    private const val MAX_HEIGHT_FRACTION = 0.05f

    fun score(
        block: RecognizedBlock,
        frameWidth: Int,
        frameHeight: Int,
        dynamics: BlockDynamicsTracker,
    ): Float {
        if (block.text.isBlank()) return 0f
        val cx = (block.rect.left + block.rect.width / 2f) / frameWidth
        val cy = (block.rect.top + block.rect.height / 2f) / frameHeight

        val centerBias = 1f - abs(cx - 0.5f) * 2f
        val bottomBias = cy.coerceIn(0f, 1f)
        val shape = shapeScore(block.text)
        val heightFraction = block.rect.height.toFloat() / frameHeight
        val size = if (heightFraction in MIN_HEIGHT_FRACTION..MAX_HEIGHT_FRACTION) 1f else 0.4f

        val base = 0.45f * centerBias + 0.25f * bottomBias + 0.15f * shape + 0.15f * size

        val inCorner =
            (cx < CORNER_X_LOW || cx > CORNER_X_HIGH) &&
                (cy < CORNER_Y_LOW || cy > CORNER_Y_HIGH)
        val cornerKeep = if (shape >= SENTENCE_SHAPE) CORNER_KEEP_SENTENCE else CORNER_KEEP_WATERMARK
        val afterCorner = if (inCorner) base * cornerKeep else base

        val dynamic = dynamics.dynamicScore(block)
        return afterCorner * (STATIC_KEEP + (1f - STATIC_KEEP) * dynamic)
    }

    /**
     * @return the highest-scoring block at or above [MIN_SCORE], preferring the
     * lower one on ties, or null when the frame has no plausible subtitle.
     */
    fun selectBest(
        blocks: List<RecognizedBlock>,
        frameWidth: Int,
        frameHeight: Int,
        dynamics: BlockDynamicsTracker,
    ): RecognizedBlock? {
        val winner = blocks
            .filter(::isReadable)
            .map { block ->
                val raw = score(block, frameWidth, frameHeight, dynamics)
                // Hysteresis: stillness (or a corner) must not push a line
                // that was already accepted below the acceptance threshold.
                // Watermark-shaped text gets no hysteresis, so a watermark
                // accepted once by mistake still decays away.
                val effective = if (raw < MIN_SCORE && dynamics.wasAccepted(block) &&
                    shapeScore(block.text) >= SENTENCE_SHAPE
                ) {
                    MIN_SCORE
                } else {
                    raw
                }
                block to effective
            }
            .filter { (_, score) -> score >= MIN_SCORE }
            .maxWithOrNull(
                compareBy<Pair<RecognizedBlock, Float>> { (_, score) -> score }
                    .thenBy { (block, _) -> block.rect.top },
            )
            ?.first
        if (winner != null) dynamics.rememberAccepted(winner)
        return winner
    }

    /**
     * @return the winning block's text merged with the lines that continue the
     * same subtitle, top to bottom, or null when the frame has no plausible
     * subtitle. Subtitles often wrap onto two stacked lines; selecting only the
     * single best block used to silently drop the other line.
     */
    fun selectSubtitle(
        blocks: List<RecognizedBlock>,
        frameWidth: Int,
        frameHeight: Int,
        dynamics: BlockDynamicsTracker,
    ): String? {
        val winner = selectBest(blocks, frameWidth, frameHeight, dynamics) ?: return null
        val group = mutableListOf(winner)
        // Grow the group until nothing adjacent is left, so a rare three-line
        // subtitle still comes through whole.
        var grew = true
        while (grew) {
            grew = false
            for (block in blocks) {
                if (block in group || block.text.isBlank() || !isReadable(block)) continue
                if (group.any { continuesSameSubtitle(block, it) }) {
                    group.add(block)
                    grew = true
                }
            }
        }
        group.forEach { dynamics.rememberAccepted(it) }
        return OcrReadingOrder.joinText(group)
    }

    /**
     * A block continues the same subtitle when it sits directly above or below
     * [line] (about one line gap at most), shares its horizontal center and has
     * a comparable height. A corner watermark fails the alignment check even
     * when it shares the subtitle's bottom band.
     */
    private fun continuesSameSubtitle(candidate: RecognizedBlock, line: RecognizedBlock): Boolean {
        val heightRatio =
            candidate.rect.height.toFloat() / line.rect.height.toFloat()
        if (heightRatio < 0.5f || heightRatio > 2f) return false

        val verticalOverlap = minOf(candidate.rect.bottom, line.rect.bottom) -
            maxOf(candidate.rect.top, line.rect.top)
        val minHeight = minOf(candidate.rect.height, line.rect.height)
        if (verticalOverlap > minHeight / 2) {
            // Same geometric line, side by side: only merge fragments that
            // nearly touch (a line the recogniser split in two), never two
            // columns or a HUD label sitting next to the subtitle.
            val horizontalGap = maxOf(
                candidate.rect.left - line.rect.right,
                line.rect.left - candidate.rect.right,
            )
            return horizontalGap <= minHeight * SAME_LINE_MAX_GAP_HEIGHTS
        }

        // Stacked lines: require real horizontal alignment, not just nearby
        // centers. Wrapped dialogue shares a left edge, a right edge or a
        // center, so the narrower line overlaps the wider one substantially;
        // a corner watermark or an offset HUD label does not.
        val horizontalOverlap = minOf(candidate.rect.right, line.rect.right) -
            maxOf(candidate.rect.left, line.rect.left)
        val minWidth = minOf(candidate.rect.width, line.rect.width)
        val candidateCx = candidate.rect.left + candidate.rect.width / 2f
        val lineCx = line.rect.left + line.rect.width / 2f
        val centerOffset = abs(candidateCx - lineCx)
        val aligned = horizontalOverlap >= minWidth * MIN_OVERLAP_FRACTION ||
            centerOffset <= maxOf(candidate.rect.width, line.rect.width) * MAX_CENTER_OFFSET_FRACTION
        if (!aligned) return false

        val gap = maxOf(
            candidate.rect.top - line.rect.bottom,
            line.rect.top - candidate.rect.bottom,
        )
        // Small overlaps are fine (OCR boxes touch); a gap larger than one
        // line height means a separate text block.
        return gap <= line.rect.height * MAX_LINE_GAP_HEIGHTS
    }

    /** Same-row fragments merge only within this many line heights of each other. */
    private const val SAME_LINE_MAX_GAP_HEIGHTS = 1.5f

    /** Stacked lines must overlap horizontally by at least this much of the narrower line... */
    private const val MIN_OVERLAP_FRACTION = 0.35f

    /** ...or share a center within this fraction of the wider line. */
    private const val MAX_CENTER_OFFSET_FRACTION = 0.25f

    /** Largest vertical gap between stacked lines of one subtitle, in line heights. */
    private const val MAX_LINE_GAP_HEIGHTS = 1.0f

    /** Sentence-like text scores high; short ALL-CAPS tokens look like watermarks. */
    private fun shapeScore(text: String): Float {
        val words = text.trim().split(Regex("\\s+"))
            .filter { word -> word.any(Char::isLetterOrDigit) }
        var score = when {
            words.size >= 3 -> 1f
            words.size == 2 -> 0.7f
            words.size == 1 -> 0.4f
            else -> 0f
        }
        val hasLetters = text.any { it.isLetter() }
        val allCaps = hasLetters && text.none { it.isLowerCase() }
        if (allCaps && text.length <= 20) score *= 0.5f
        return score
    }
}

/**
 * Geometric reading order for recognized blocks: blocks are grouped into
 * lines by vertical overlap, lines are ordered top to bottom, and blocks
 * inside a line left to right. The recogniser's own block order is not a
 * reading order (it follows its internal segmentation), so joining blocks
 * in arrival order can scramble a two-column or wrapped subtitle.
 */
object OcrReadingOrder {

    /** [blocks] sorted into reading order (line by line, left to right). */
    fun sorted(blocks: List<RecognizedBlock>): List<RecognizedBlock> =
        lines(blocks).flatten()

    /** The blocks' texts joined in reading order. */
    fun joinText(blocks: List<RecognizedBlock>): String =
        sorted(blocks).joinToString(" ") { it.text.trim() }

    /**
     * Groups [blocks] into geometric lines. Two blocks share a line when
     * their vertical spans overlap by at least half the shorter height
     * (a superscript or a slightly offset fragment still joins its line);
     * lines come back top first, blocks inside a line left first.
     */
    fun lines(blocks: List<RecognizedBlock>): List<List<RecognizedBlock>> {
        val byTop = blocks
            .filter { it.text.isNotBlank() }
            .sortedWith(compareBy<RecognizedBlock> { it.rect.top }.thenBy { it.rect.left })
        val lines = mutableListOf<MutableList<RecognizedBlock>>()
        for (block in byTop) {
            val line = lines.lastOrNull()
            if (line != null && line.any { sameLine(it, block) }) {
                line += block
            } else {
                lines += mutableListOf(block)
            }
        }
        return lines
            .map { line -> line.sortedBy { it.rect.left } }
            .sortedBy { line -> line.minOf { it.rect.top } }
    }

    private fun sameLine(a: RecognizedBlock, b: RecognizedBlock): Boolean {
        val overlap = minOf(a.rect.bottom, b.rect.bottom) - maxOf(a.rect.top, b.rect.top)
        val minHeight = minOf(a.rect.height, b.rect.height)
        return minHeight > 0 && overlap * 2 >= minHeight
    }
}
