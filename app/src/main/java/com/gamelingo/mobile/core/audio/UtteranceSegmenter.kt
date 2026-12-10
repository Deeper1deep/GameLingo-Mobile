package com.gamelingo.mobile.core.audio

/**
 * Energy-based voice activity detection and utterance segmentation over
 * 16-bit mono PCM frames. Pure Kotlin: no Android, no model, no network.
 *
 * It decides only WHERE speech starts and ends. It does not recognise words;
 * a separate speech recogniser is needed for that, and none is bundled.
 * Energy VAD cannot tell speech from loud music or effects, so game audio
 * with a heavy score will produce false segments. That is a known limit.
 *
 * Two latency/completeness measures:
 *  - Pre-roll: the last [preRollMillis] of audio before the VAD fires is
 *    kept in a ring and handed over with [Event.Started], so the quiet
 *    onset of a word (below the VAD threshold) still reaches the recogniser
 *    instead of being clipped.
 *  - Adaptive threshold: the noise floor is tracked from non-voiced frames
 *    and the voiced threshold follows it (bounded), so quiet speech in a
 *    quiet scene is caught and a gradually rising ambient bed does not hold
 *    an utterance open forever. An abrupt loud bed still false-starts once;
 *    energy alone cannot tell it from speech.
 */
class UtteranceSegmenter(
    private val sampleRate: Int = 16_000,
    private val frameMillis: Int = 30,
    /** RMS (0..32767) above which a frame counts as voiced, before adaptation. */
    private val voicedRms: Double = 900.0,
    /**
     * Shortest voiced burst kept as speech. 120 ms keeps a real short word
     * ("No!", "Go!") that the old 240 ms floor silently dropped, while a
     * click of a frame or two is still discarded before the recogniser.
     */
    private val minSpeechMillis: Int = 120,
    /** Silence that closes an utterance. */
    private val hangoverMillis: Int = 450,
    private val maxUtteranceMillis: Int = 12_000,
    /** Audio kept before the VAD fires and prepended to the utterance. */
    private val preRollMillis: Int = DEFAULT_PRE_ROLL_MILLIS,
) {
    sealed interface Event {
        /**
         * Speech started. [preRoll] is the audio just before the first
         * voiced frame, oldest first; feed it to the recogniser before the
         * current frame so the word onset is not clipped.
         */
        data class Started(
            val utteranceId: Long,
            val atMillis: Long,
            val preRoll: List<ShortArray> = emptyList(),
        ) : Event
        /** A still-growing utterance, for partial recognition. */
        data class Partial(val utteranceId: Long, val pcm: ShortArray, val atMillis: Long) : Event
        data class Finished(val utteranceId: Long, val pcm: ShortArray, val startMillis: Long, val endMillis: Long) : Event
    }

    /** True while an utterance is being collected. */
    val isActive: Boolean get() = activeId != 0L

    val frameSamples: Int get() = sampleRate * frameMillis / 1000

    /** The voiced threshold right now, after noise-floor adaptation. */
    val voicedThreshold: Double
        get() {
            val floor = noiseFloor ?: return voicedRms
            return (floor * NOISE_FLOOR_FACTOR + NOISE_FLOOR_MARGIN)
                .coerceIn(voicedRms / 3.0, voicedRms * 5.0)
        }

    private var nextId = 1L
    private var activeId = 0L
    private var startMillis = 0L
    private var voicedMillis = 0
    private var silenceMillis = 0
    private var lastPartialAt = 0L
    private var buffer = ShortArray(0)
    private var used = 0

    /** Smoothed RMS of non-voiced frames; null until the first one. */
    private var noiseFloor: Double? = null

    /** Ring of the most recent non-voiced frames, for pre-roll. */
    private val preRoll = ArrayDeque<ShortArray>()
    private val preRollFrames: Int
        get() = if (frameMillis > 0) preRollMillis / frameMillis else 0

    fun rms(frame: ShortArray): Double {
        if (frame.isEmpty()) return 0.0
        var sum = 0.0
        for (v in frame) sum += v.toDouble() * v.toDouble()
        return Math.sqrt(sum / frame.size)
    }

    /** Feed one frame (any length; time advances by [frameMillis]). Returns events it caused. */
    fun accept(frame: ShortArray, nowMillis: Long): List<Event> {
        val out = ArrayList<Event>(2)
        val level = rms(frame)
        val voiced = level >= voicedThreshold
        if (!voiced) updateNoiseFloor(level)
        if (activeId == 0L) {
            if (!voiced) {
                rememberPreRoll(frame)
                return out
            }
            activeId = nextId++
            val pre = preRoll.toList()
            preRoll.clear()
            startMillis = nowMillis - pre.size * frameMillis
            voicedMillis = 0
            silenceMillis = 0
            lastPartialAt = nowMillis
            used = 0
            for (preFrame in pre) append(preFrame)
            out += Event.Started(activeId, startMillis, pre)
        }
        append(frame)
        if (voiced) { voicedMillis += frameMillis; silenceMillis = 0 } else silenceMillis += frameMillis
        val length = nowMillis - startMillis + frameMillis
        if (silenceMillis >= hangoverMillis || length >= maxUtteranceMillis) {
            val id = activeId
            val pcm = buffer.copyOf(used)
            val enough = voicedMillis >= minSpeechMillis
            activeId = 0L
            used = 0
            if (enough) out += Event.Finished(id, pcm, startMillis, nowMillis + frameMillis)
        } else if (voiced && nowMillis - lastPartialAt >= PARTIAL_EVERY_MILLIS && voicedMillis >= minSpeechMillis) {
            lastPartialAt = nowMillis
            out += Event.Partial(activeId, buffer.copyOf(used), nowMillis)
        }
        return out
    }

    private fun rememberPreRoll(frame: ShortArray) {
        if (preRollFrames <= 0) return
        // Copy: the caller may reuse its frame buffer.
        preRoll.addLast(frame.copyOf())
        while (preRoll.size > preRollFrames) preRoll.removeFirst()
    }

    private fun updateNoiseFloor(level: Double) {
        val floor = noiseFloor
        // Asymmetric: fall fast toward quiet (so a pause re-arms the VAD for
        // quiet speech), rise slowly (so speech itself, arriving before any
        // silence was heard, does not immediately become the "floor" and
        // mask itself; a gradually rising ambient bed is still tracked).
        noiseFloor = when {
            floor == null -> level
            level < floor -> floor + NOISE_FLOOR_FALL_ALPHA * (level - floor)
            else -> floor + NOISE_FLOOR_RISE_ALPHA * (level - floor)
        }
    }

    private fun append(frame: ShortArray) {
        if (used + frame.size > buffer.size) buffer = buffer.copyOf(maxOf(buffer.size * 2, used + frame.size, 4096))
        System.arraycopy(frame, 0, buffer, used, frame.size)
        used += frame.size
    }

    companion object {
        const val PARTIAL_EVERY_MILLIS = 1_000L

        /** About nine 30 ms frames: enough for a word onset, not a sentence. */
        const val DEFAULT_PRE_ROLL_MILLIS = 270

        private const val NOISE_FLOOR_FACTOR = 2.0
        private const val NOISE_FLOOR_MARGIN = 150.0
        private const val NOISE_FLOOR_RISE_ALPHA = 0.02
        private const val NOISE_FLOOR_FALL_ALPHA = 0.1
    }
}
