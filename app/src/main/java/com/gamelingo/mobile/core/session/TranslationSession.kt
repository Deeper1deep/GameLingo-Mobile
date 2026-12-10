package com.gamelingo.mobile.core.session

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Lifecycle of a screen-capture/translation session. */
enum class SessionState {
    STOPPED,
    RUNNING,
    ERROR,
}

/**
 * A user-visible session notice the UI maps to an Arabic string. Distinct
 * from failures: the session keeps running, but the user must know the
 * translation path is not what they picked.
 */
enum class SessionNotice {
    /** ONLINE was selected without an API key or cloud consent. */
    ONLINE_NOT_CONFIGURED,

    /** Online translation failed and AUTO quietly used the on-device engine. */
    FELL_BACK_TO_LOCAL,

    /** At least one captured line ended without a translation (see the diagnostics screen). */
    TRANSLATION_LINES_LOST,
}

/**
 * Engine warm-up at session start (model load/download via ensureReady),
 * kept apart from [SessionState]: capture runs while this is WARMING, and a
 * FAILED warm-up does not end the session — the first line still goes
 * through the normal path, including any fallback engine.
 */
enum class EngineWarmupState {
    IDLE,
    WARMING,
    READY,
    FAILED,
}

/**
 * The reason a session went to ERROR. Kept apart from the session state
 * itself: the teardown that follows a failure flips the state back to
 * STOPPED, but the user must still see WHY the session died, so the reason
 * survives until the next start or an explicit dismiss.
 */
enum class SessionError {
    /** The consent intent extras never reached the capture service. */
    MISSING_CONSENT_DATA,

    /** startForeground failed before the projection handoff. */
    FOREGROUND_START_FAILED,

    /** getMediaProjection rejected the consent token (reused or revoked). */
    PROJECTION_REJECTED,

    /** Frame reads or OCR failed persistently, not once. */
    CAPTURE_PERSISTENT_FAILURE,

    /** The settings store could not be read inside the capture loop. */
    SETTINGS_UNAVAILABLE,

    /** The overlay permission was missing or revoked while running. */
    OVERLAY_PERMISSION_LOST,

    /** WindowManager refused the overlay view. */
    OVERLAY_WINDOW_FAILED,

    /**
     * The system ended the MediaProjection itself (token expired or consent
     * revoked). A genuine expiry: the session is over and needs a fresh
     * consent grant, not a silent retry.
     */
    PROJECTION_ENDED,
}

/**
 * Explicit per-request translation states. Replaces any single boolean: the
 * UI and the watchdog can always tell a queued line from a translating one,
 * a rate limit from an auth failure, and a recovery in progress.
 */
enum class RequestState {
    IDLE,
    QUEUED,
    TRANSLATING,
    SUCCESS,
    NETWORK_ERROR,
    RATE_LIMITED,
    AUTH_ERROR,
    TIMEOUT,
    LOCAL_FALLBACK,
    RECOVERING,

    /** A local engine failed to initialize (native load, bad model files). */
    ENGINE_INIT_FAILED,

    /** The selected local model is not installed on the device. */
    MODEL_MISSING,

    /** The engine returned an empty or unusable result. */
    EMPTY_RESULT,

    /**
     * The consumer was stuck in a call that would not cancel (wedged native
     * op): the worker stopped rather than risk two consumers on one engine.
     */
    ENGINE_STUCK,

    /** The provider answered but refused or truncated the line (safety block, MAX_TOKENS). */
    PROVIDER_REFUSED,

    /** Anything that did not fit a known class. */
    UNKNOWN,
}

/** Observable status of the translation worker (see TranslationWorker). */
data class WorkerStatus(
    val state: RequestState = RequestState.IDLE,
    val activeRequestId: Long? = null,
    val queueDepth: Int = 0,
    val lastSuccessAtMillis: Long = -1,
    val lastError: String? = null,
    val recoveryCount: Int = 0,
    /** Epoch millis the online rate-limit cooldown ends at; -1 when none is active. */
    val cooldownUntilMillis: Long = -1,
    /**
     * Stable code of the last REAL provider rate limit (never a local
     * cooldown refusal), with its provider wait. History, not current state:
     * it is kept after a success; the active cooldown is [cooldownUntilMillis].
     */
    val lastProviderLimit: String? = null,
    /** When that real limit was received; -1 when none. */
    val lastProviderLimitAtMillis: Long = -1,
    /** Lines that ended without a translation (overflow, too old, timeout, failure, retries used up). */
    val lostLines: Int = 0,
    /** Requests that carried several lines, and how many lines they carried in total. */
    val batchesSent: Int = 0,
    val batchedLines: Int = 0,
    /** Real network attempts to the provider in the last minute when this status was written. */
    val onlineRequestsLastMinute: Int = 0,
)

/**
 * True while the app is deliberately waiting out a provider rate limit
 * (an active, representable cooldown): a temporary pause, not a failure.
 */
fun WorkerStatus.waitingOnRateLimit(nowMillis: Long = System.currentTimeMillis()): Boolean =
    state == RequestState.RATE_LIMITED &&
        cooldownUntilMillis != Long.MAX_VALUE &&
        cooldownUntilMillis > nowMillis

/** One accepted OCR line, ready for the translation engine (Phase 4). */
data class OcrLine(
    val text: String,
    val capturedAtMillis: Long,
    /** Id of this text appearance (see TextPresenceTracker); 0 when untracked. */
    val subtitleId: Long = 0L,
    /** Session generation the line was captured in; 0 when untracked. */
    val generation: Long = 0L,
)

/** One finished translation, ready for the floating window (Phase 6). */
data class TranslatedLine(
    val original: String,
    val translated: String,
    val engineId: String,
    val fromCache: Boolean,
    val capturedAtMillis: Long,
    val subtitleId: Long = 0L,
    val generation: Long = 0L,
    /** Colours detected on the source words (empty unless the feature is on). */
    val sourceColors: List<com.gamelingo.mobile.core.color.SourceWordColor> = emptyList(),
    /** Where the original subtitle was on screen (fractions), when the capture knew it. */
    val sourceBox: com.gamelingo.mobile.core.overlay.NormalizedBox? = null,
    /** True for a translation shown AFTER its source left the screen; it is hidden again after [TranslationSessionBus.LATE_DISPLAY_MS]. */
    val late: Boolean = false,
)

/**
 * Process-wide bus connecting the capture service, the (future) translation engine
 * and the UI. The capture service publishes; the overlay and home screen subscribe.
 */
object TranslationSessionBus {
    private val _state = MutableStateFlow(SessionState.STOPPED)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _latestLine = MutableStateFlow<OcrLine?>(null)
    val latestLine: StateFlow<OcrLine?> = _latestLine.asStateFlow()

    /**
     * Lossless line stream for the translation pipeline. [latestLine] is a
     * StateFlow for the UI, where only the newest line matters; the
     * translation worker must see EVERY accepted line, so it collects this
     * buffered SharedFlow instead. Conflating worker input was dropping
     * subtitles under fast dialogue.
     */
    private val presence = com.gamelingo.mobile.core.text.TextPresenceTracker()

    /** How long a late translation stays on screen when nothing newer appeared. */
    const val LATE_DISPLAY_MS = 2_500L

    private val _ocrLines = MutableSharedFlow<OcrLine>(
        extraBufferCapacity = OCR_LINES_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val ocrLines: SharedFlow<OcrLine> = _ocrLines.asSharedFlow()

    /**
     * How many collectors are currently subscribed to [ocrLines]. The flow
     * does not replay, so a line emitted before the translation pipeline
     * subscribes would be lost; this lets startup (and tests) wait for the
     * collector instead of sleeping a fixed delay.
     */
    val ocrLineCollectors: StateFlow<Int> = _ocrLines.subscriptionCount

    /**
     * Monotonic session generation: bumped on every start AND stop. A
     * translation captured in generation N that finishes after the session
     * moved on compares its generation and drops the result instead of
     * publishing a stale line into the next session.
     */
    private val generationCounter = AtomicLong(0)

    /** The generation of the currently running (or just-stopped) session. */
    fun currentGeneration(): Long = generationCounter.get()

    private val _contextResetToken = MutableStateFlow(0L)

    /** Bumps each time the user asks to forget the remembered dialogue context. */
    val contextResetToken: StateFlow<Long> = _contextResetToken.asStateFlow()

    fun requestContextReset() { _contextResetToken.value = _contextResetToken.value + 1 }

    private val _translatedLine = MutableStateFlow<TranslatedLine?>(null)
    val translatedLine: StateFlow<TranslatedLine?> = _translatedLine.asStateFlow()

    /** Original text of the last line whose translation failed, or null. */
    private val _translationFailure = MutableStateFlow<String?>(null)
    val translationFailure: StateFlow<String?> = _translationFailure.asStateFlow()

    /** Latest user-visible notice (mode mismatch, silent fallback), or null. */
    private val _notice = MutableStateFlow<SessionNotice?>(null)
    val notice: StateFlow<SessionNotice?> = _notice.asStateFlow()

    /** Wall-clock start of the running session, or null when stopped. UI-only statistic. */
    private val _startedAtMillis = MutableStateFlow<Long?>(null)
    val startedAtMillis: StateFlow<Long?> = _startedAtMillis.asStateFlow()

    /** Lines translated since the session started. UI-only statistic. */
    private val _translatedCount = MutableStateFlow(0)
    val translatedCount: StateFlow<Int> = _translatedCount.asStateFlow()

    /**
     * Why the session last failed, or null. Survives [onSessionStopped]: the
     * teardown after a failure must not erase the explanation the user needs.
     * Cleared by the next [onSessionStarted] or by [dismissError].
     */
    private val _error = MutableStateFlow<SessionError?>(null)
    val error: StateFlow<SessionError?> = _error.asStateFlow()

    fun onSessionStarted() {
        com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics.beginSession()
        generationCounter.incrementAndGet()
        presence.reset()
        _error.value = null
        _engineWarmup.value = EngineWarmupState.IDLE
        if (_state.value != SessionState.RUNNING) {
            _startedAtMillis.value = System.currentTimeMillis()
            _translatedCount.value = 0
        }
        _state.value = SessionState.RUNNING
    }

    fun onSessionStopped() {
        com.gamelingo.mobile.core.diagnostics.LostLineDiagnostics.endSession()
        generationCounter.incrementAndGet()
        presence.reset()
        _state.value = SessionState.STOPPED
        _startedAtMillis.value = null
        _translatedCount.value = 0
        _latestLine.value = null
        _translatedLine.value = null
        _translationFailure.value = null
        _notice.value = null
        _engineWarmup.value = EngineWarmupState.IDLE
        _lateResults.value = 0
        _lateShown.value = 0
        _confidenceReadings.value = 0
        _confidenceKnown.value = 0
        _unstableRejected.value = 0
        _workerStatus.value = WorkerStatus()
    }

    /**
     * The translation area changed mid-session. Everything shown or in
     * flight belongs to the old area: bump the generation so any pending
     * translation is dropped as stale, forget the tracked appearance and
     * hide the current subtitle. The session itself keeps running.
     */
    fun onRegionChanged() {
        synchronized(lifecycleLock) {
            generationCounter.incrementAndGet()
            presence.reset()
            liveColors = null
            liveBox = null
            _latestLine.value = null
            _translatedLine.value = null
            _translationFailure.value = null
        }
    }

    /**
     * The capture geometry changed (rotation, display or captured-content
     * resize, failed surface swap). Everything shown or in flight was read
     * against the old geometry, so every pending translation and the visible
     * line (with its source box) are dropped. The session keeps running.
     */
    fun onGeometryChanged() = onRegionChanged()

    fun onSessionError(reason: SessionError) {
        _error.value = reason
        _state.value = SessionState.ERROR
    }

    /** Hides the current error reason; the state settles back to STOPPED. */
    fun dismissError() {
        _error.value = null
        if (_state.value == SessionState.ERROR) {
            _state.value = SessionState.STOPPED
        }
    }

    /**
     * Guards every transition of the subtitle lifecycle: registering an
     * appearance, accepting+publishing a result, clearing, failing. Without
     * one lock "is this result still wanted?" and "show it" were separate
     * steps a Clear or a newer line could slip between.
     */
    private val lifecycleLock = Any()

    /** Source-word colours of the live appearance, keyed by its subtitle id. */
    private var liveColors: Pair<Long, List<com.gamelingo.mobile.core.color.SourceWordColor>>? = null
    private var liveBox: Pair<Long, com.gamelingo.mobile.core.overlay.NormalizedBox>? = null

    fun onNewLine(
        text: String,
        capturedAtMillis: Long,
        sourceColors: List<com.gamelingo.mobile.core.color.SourceWordColor> = emptyList(),
        sourceBox: com.gamelingo.mobile.core.overlay.NormalizedBox? = null,
    ) {
        synchronized(lifecycleLock) {
            // Register the appearance BEFORE the line can reach the worker:
            // a result can then never arrive for a source nobody tracks.
            val subtitleId = presence.onLinePublished(text, capturedAtMillis)
            // A late translation of an older line must not sit over this newer one while it waits.
            if (_translatedLine.value?.late == true) _translatedLine.value = null
            val line = OcrLine(
                text = text,
                capturedAtMillis = capturedAtMillis,
                subtitleId = subtitleId,
                generation = generationCounter.get(),
            )
            _latestLine.value = line
            liveColors = if (sourceColors.isEmpty()) null else subtitleId to sourceColors
            liveBox = if (sourceBox == null) null else subtitleId to sourceBox
            // Buffered, DROP_OLDEST: a saturated buffer sheds the stalest line,
            // never the fresh one; tryEmit never blocks the capture loop.
            _ocrLines.tryEmit(line)
            _translationFailure.value = null
        }
    }

    /** True while [subtitleId] is the live appearance (always true for the untracked id 0). */
    fun isSubtitleActive(subtitleId: Long): Boolean =
        subtitleId == NO_ID || isAudioId(subtitleId) || presence.isActive(subtitleId)

    /**
     * A finished speech utterance, to be translated like a subtitle line. It
     * has its own negative id (never the screen-text presence tracker), so it
     * can neither replace the tracked on-screen line nor be hidden by the
     * on-screen-text heartbeat. The audio controller hides it after its display time.
     */
    fun onAudioLine(text: String, capturedAtMillis: Long, utteranceId: Long): Long {
        val id = AUDIO_ID_BASE - utteranceId
        synchronized(lifecycleLock) {
            _ocrLines.tryEmit(
                OcrLine(text = text, capturedAtMillis = capturedAtMillis, subtitleId = id, generation = generationCounter.get()),
            )
        }
        return id
    }

    /** Hides the audio line [subtitleId] if it is still the one shown. */
    fun clearAudioLine(subtitleId: Long) {
        synchronized(lifecycleLock) {
            if (_translatedLine.value?.subtitleId == subtitleId) _translatedLine.value = null
        }
    }

    /**
     * Shows a finished translation - unless its source is gone, was replaced
     * by a newer appearance, or belongs to another session. The check and the
     * publish are one atomic step.
     *
     * @param subtitleId the appearance the request was made for; [NO_ID] for
     * legacy callers, which fall back to matching by text.
     * @return true when the translation was published to the UI.
     */
    fun onTranslated(
        original: String,
        translated: String,
        engineId: String,
        fromCache: Boolean,
        capturedAtMillis: Long,
        subtitleId: Long = NO_ID,
        generation: Long = NO_ID,
    ): Boolean = synchronized(lifecycleLock) {
        if (generation != NO_ID && generation != generationCounter.get()) return false
        val accepted = if (isAudioId(subtitleId)) {
            true
        } else if (subtitleId != NO_ID) {
            presence.acceptSubtitle(subtitleId)
        } else {
            presence.acceptTranslation(original)
        }
        val lateOk = !accepted && !isAudioId(subtitleId) && subtitleId != NO_ID && presence.acceptLate(subtitleId)
        if (!accepted && !lateOk) {
            // Translated, but its source already left the screen or was replaced: not shown live (the
            // history still gets it). Counted so a "short sentence never showed" report can be told apart.
            _lateResults.update { it + 1 }
            return false
        }
        _translatedLine.value = TranslatedLine(
            original = original,
            translated = translated,
            engineId = engineId,
            fromCache = fromCache,
            capturedAtMillis = capturedAtMillis,
            subtitleId = subtitleId,
            generation = generation,
            sourceColors = liveColors?.takeIf { it.first == subtitleId }?.second.orEmpty(),
            sourceBox = liveBox?.takeIf { it.first == subtitleId }?.second,
            late = lateOk,
        )
        _translationFailure.value = null
        _translatedCount.update { it + 1 }
        if (lateOk) _lateShown.update { it + 1 }
        true
    }

    /**
     * One OCR pass read [text] (blank when it found nothing). Hides the
     * translation once the source is confirmed gone.
     *
     * @return true when the translation was just cleared: the capture side
     * must then forget its duplicate/stability memory so the same subtitle
     * reappearing is translated again.
     */
    fun onTextObserved(text: String, nowMillis: Long): Boolean = synchronized(lifecycleLock) {
        applyDecision(presence.observe(text, nowMillis))
    }

    /** The frame is identical to the previous one (OCR skipped). */
    fun onFrameUnchanged(nowMillis: Long): Boolean = synchronized(lifecycleLock) {
        applyDecision(presence.onUnchangedFrame(nowMillis))
    }

    /** Frame-less heartbeat: confirms an absence on a static screen. */
    fun onHeartbeat(nowMillis: Long): Boolean = synchronized(lifecycleLock) {
        applyDecision(presence.tick(nowMillis))
    }

    /**
     * True when the tracked line has gone too long without a real OCR pass,
     * so the capture loop must OCR this frame even if it looks unchanged
     * (battery saver would otherwise skip the very pass that could notice the
     * text is gone).
     */
    fun needsOcrVerification(nowMillis: Long): Boolean = presence.needsVerification(nowMillis)

    private fun applyDecision(decision: com.gamelingo.mobile.core.text.TextPresenceTracker.Decision): Boolean =
        when (decision) {
            is com.gamelingo.mobile.core.text.TextPresenceTracker.Decision.Clear -> {
                // The clear belongs to the appearance that disappeared: it may
                // remove that appearance's translation (or an older one), never
                // a translation of a newer line.
                val shownId = _translatedLine.value?.subtitleId ?: NO_ID
                if (shownId == NO_ID || shownId <= decision.subtitleId) {
                    _translatedLine.value = null
                }
                _translationFailure.value = null
                true
            }
            com.gamelingo.mobile.core.text.TextPresenceTracker.Decision.None -> false
        }

    /**
     * Records a failed translation for the overlay - unless the failing
     * request belongs to an appearance that is no longer live or to an old
     * session: a stale failure must never show over a newer line's result.
     */
    fun onTranslationFailed(
        original: String,
        subtitleId: Long = NO_ID,
        generation: Long = NO_ID,
    ) {
        synchronized(lifecycleLock) {
            if (generation != NO_ID && generation != generationCounter.get()) return
            if (subtitleId != NO_ID && !presence.isActive(subtitleId)) return
            _translationFailure.value = original
        }
    }

    fun onNotice(notice: SessionNotice) {
        _notice.value = notice
    }

    /** Latest translation-worker status (state, queue depth, recoveries). */
    private val _lateResults = MutableStateFlow(0)

    /** This session: translations that arrived after their line left the screen or was replaced (not shown live). */
    val lateResults: StateFlow<Int> = _lateResults.asStateFlow()

    private val _lateShown = MutableStateFlow(0)

    /** This session: late translations shown briefly because nothing newer was on screen. */
    val lateShown: StateFlow<Int> = _lateShown.asStateFlow()

    /** Hides a late translation once its display time is over (never anything newer). */
    fun clearLateLine(subtitleId: Long, generation: Long = NO_ID) = synchronized(lifecycleLock) {
        val current = _translatedLine.value
        if (current != null && current.late && current.subtitleId == subtitleId &&
            (generation == NO_ID || current.generation == generation)
        ) {
            _translatedLine.value = null
        }
    }

    /**
     * The overlay's timer for a late line: waits the display time, then hides exactly that line. It
     * can never remove a newer translation (flag, id and session are all checked), and the collector
     * cancels it when anything newer is emitted.
     */
    suspend fun holdLateLine(line: TranslatedLine) {
        if (!line.late) return
        kotlinx.coroutines.delay(LATE_DISPLAY_MS)
        clearLateLine(line.subtitleId, line.generation)
    }

    private val _confidenceReadings = MutableStateFlow(0)
    private val _confidenceKnown = MutableStateFlow(0)

    /** This session: readings that reached the stability gate, and how many carried a known OCR confidence. */
    val confidenceReadings: StateFlow<Int> = _confidenceReadings.asStateFlow()
    val confidenceKnown: StateFlow<Int> = _confidenceKnown.asStateFlow()

    fun onConfidenceSample(known: Boolean) {
        _confidenceReadings.update { it + 1 }
        if (known) _confidenceKnown.update { it + 1 }
    }

    private val _unstableRejected = MutableStateFlow(0)

    /** This session: OCR readings of short text held back because they were not seen in consecutive captures. */
    val unstableRejected: StateFlow<Int> = _unstableRejected.asStateFlow()

    fun onUnstableRejected() {
        _unstableRejected.update { it + 1 }
    }

    private val _workerStatus = MutableStateFlow(WorkerStatus())
    val workerStatus: StateFlow<WorkerStatus> = _workerStatus.asStateFlow()

    fun onWorkerStatus(status: WorkerStatus) {
        _workerStatus.value = status
    }

    private val _engineWarmup = MutableStateFlow(EngineWarmupState.IDLE)

    /** Warm-up progress of the selected engine for the running session. */
    val engineWarmup: StateFlow<EngineWarmupState> = _engineWarmup.asStateFlow()

    /**
     * Publishes a warm-up transition for session [generation]. A result from
     * a previous session (slow model load finishing after a restart) is
     * dropped instead of marking the new session ready/failed.
     */
    fun onEngineWarmup(state: EngineWarmupState, generation: Long) {
        if (generation != generationCounter.get()) return
        if (state != EngineWarmupState.IDLE && _state.value != SessionState.RUNNING) return
        _engineWarmup.value = state
    }

    /** Buffer for the lossless worker line stream (~10 s of fast dialogue). */
    private const val OCR_LINES_BUFFER = 64

    /** "No subtitle id / generation": legacy callers that do not track appearances. */
    const val NO_ID = 0L

    /** Ids at or below this belong to speech utterances. */
    const val AUDIO_ID_BASE = -1000L

    fun isAudioId(id: Long): Boolean = id <= AUDIO_ID_BASE
}
