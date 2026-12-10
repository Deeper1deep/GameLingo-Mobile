package com.gamelingo.mobile.translate.local

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.gamelingo.mobile.data.settings.SettingsRepository
import com.gamelingo.mobile.translate.MlKitTranslationEngine
import com.gamelingo.mobile.translate.TranslationEngine
import com.gamelingo.mobile.translate.TranslationRequest
import com.gamelingo.mobile.translate.TranslationResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Picks the best verified local engine. Default (balanced) order: Marian
 * INT8 (primary, MSA + dictionary) -> ML Kit (general last-resort fallback).
 * TranslateGemma 4B HD is an ADVANCED, manually selected engine: it joins
 * the chain at the front ONLY when the user explicitly opted in
 * ([SettingsRepository] `gemmaHdOptIn`, default off) AND the device is
 * cool enough at that moment. The model being on disk is never by itself a
 * reason to load a 4B-parameter model on a thermally constrained mid-range
 * SoC. Offline mode touches the network for NOTHING: every candidate runs
 * on-device.
 *
 * A higher engine that fails mid-session degrades visibly to the next one
 * for that line only (the history entry keeps the real engine id); a
 * missing model is a skip, not an error. Circuit breaker: a DETERMINISTIC
 * failure (native [Error], init failure, declared insufficient memory)
 * poisons the engine, while a transient [Exception] is retried on the next
 * line. Poison is NOT forever: it clears when the model on disk changes
 * (delete/re-download bumps the model generation), after
 * [POISON_TTL_MS], or on [resetForNewSession] - a fixed model or a new
 * session must never stay banned by an old failure. ML Kit results get the safe
 * dictionary pass so a fallback keeps as much of the Egyptian style as the
 * terminology layer can guarantee without inventing wording.
 */
@Singleton
class LocalEngineChain internal constructor(
    private val translateGemmaEngine: LocalAiCandidate,
    private val marianEngine: LocalAiCandidate,
    private val mlKitEngine: TranslationEngine,
    private val gemmaOptIn: () -> Boolean,
    private val thermalHot: () -> Boolean,
    private val dictionaryHolder: EgyptianDictionaryHolder? = null,
    private val understanding: () -> com.gamelingo.mobile.core.understanding.EnglishUnderstanding =
        { com.gamelingo.mobile.core.understanding.EnglishUnderstanding.empty() },
    /** Model generation lookup (LocalModelManager); poison clears when it moves. */
    private val modelGeneration: (String) -> Long = { 0L },
    /** Injectable clock for poison expiry; tests drive it manually. */
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : TranslationEngine, LocalAiRouter {

    /** Hilt entry point: the real engines, live settings and the device thermal state. */
    @Inject
    constructor(
        translateGemmaEngine: TranslateGemmaEngine,
        marianEngine: LocalAiTranslationEngine,
        @Named("mlkit") mlKitEngine: TranslationEngine,
        settingsRepository: SettingsRepository,
        modelManager: LocalModelManager,
        dictionaryHolder: EgyptianDictionaryHolder,
        understandingHolder: com.gamelingo.mobile.core.understanding.EnglishUnderstandingHolder,
        @ApplicationContext context: Context,
    ) : this(
        translateGemmaEngine as LocalAiCandidate,
        marianEngine as LocalAiCandidate,
        mlKitEngine,
        gemmaOptIn = settingsRepository.gemmaOptInFlag(),
        thermalHot = { context.isThermallyConstrained() },
        dictionaryHolder = dictionaryHolder,
        understanding = { understandingHolder.get() },
        modelGeneration = { modelId -> modelManager.generation(modelId) },
    )

    override val engineId: String = ENGINE_ID

    /** Poison record: when it happened and which model generation caused it. */
    private class Poison(val atMs: Long, val generation: Long)

    @Volatile
    private var gemmaPoison: Poison? = null

    @Volatile
    private var marianPoison: Poison? = null

    /**
     * Clears poison that no longer applies: the model changed on disk
     * (generation moved - delete/re-download/update) or the poison aged past
     * [POISON_TTL_MS]. Returns true when the engine is still poisoned.
     */
    private fun stillPoisoned(poison: Poison?, modelId: String): Boolean {
        if (poison == null) return false
        if (modelGeneration(modelId) != poison.generation) return false
        if (nowMs() - poison.atMs >= POISON_TTL_MS) return false
        return true
    }

    private fun gemmaPoisoned(): Boolean {
        if (!stillPoisoned(gemmaPoison, LocalModelManager.MODEL_TRANSLATEGEMMA)) {
            gemmaPoison = null
            return false
        }
        return true
    }

    private fun marianPoisoned(): Boolean {
        if (!stillPoisoned(marianPoison, LocalModelManager.MODEL_MARIAN)) {
            marianPoison = null
            return false
        }
        return true
    }

    private fun poisonGemma() {
        gemmaPoison = Poison(nowMs(), modelGeneration(LocalModelManager.MODEL_TRANSLATEGEMMA))
    }

    private fun poisonMarian() {
        marianPoison = Poison(nowMs(), modelGeneration(LocalModelManager.MODEL_MARIAN))
    }

    /**
     * New-session boundary: forget every poisoned engine so a fresh session
     * retries the best local engine instead of inheriting the last session's
     * deterministic failure. Callers starting a translation session should
     * call this once; TTL and model-generation clearing cover the rest.
     */
    override fun resetForNewSession() {
        gemmaPoison = null
        marianPoison = null
    }

    private fun gemmaUsable(): Boolean =
        !gemmaPoisoned() && gemmaOptIn() && !thermalHot() && translateGemmaEngine.isAvailable()

    private fun marianUsable(): Boolean = !marianPoisoned() && marianEngine.isAvailable()

    /** True when at least one usable local AI model is verified on disk. */
    override fun hasLocalAiModel(): Boolean = gemmaUsable() || marianUsable()

    /** Engine id the next line would actually use; the cache keys on this. */
    override fun plannedLocalEngineId(): String = when {
        gemmaUsable() -> TranslateGemmaEngine.ENGINE_ID
        marianUsable() -> LocalAiTranslationEngine.ENGINE_ID
        else -> MlKitTranslationEngine.ENGINE_ID
    }

    /**
     * Warms the engine the next line would actually use, in chain order: a
     * deterministic warm-up failure poisons that engine and warms the next
     * one instead, exactly like [translate] degrades. ML Kit is last; its
     * failure (e.g. download needs Wi-Fi consent) propagates as the visible,
     * displayable error. Does NOT reset poison: warm-up may run more than
     * once per session, and [resetForNewSession] is the session boundary.
     */
    override suspend fun ensureReady() {
        if (gemmaUsable()) {
            try {
                translateGemmaEngine.ensureReady()
                return
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (isDeterministic(failure)) poisonGemma()
            }
        }
        if (marianUsable()) {
            try {
                marianEngine.ensureReady()
                return
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (isDeterministic(failure)) poisonMarian()
            }
        }
        mlKitEngine.ensureReady()
    }

    /** Failures that cannot fix themselves by the next line: poison the engine for the session. */
    private fun isDeterministic(failure: Throwable): Boolean =
        failure is Error ||
            failure is LocalAiTranslationEngine.EngineInitException ||
            failure is TranslateGemmaEngine.EngineInitException ||
            failure is TranslateGemmaEngine.InsufficientMemoryException

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        // Throwable, not Exception: native engines fail with Errors
        // (UnsatisfiedLinkError, OutOfMemoryError) that must degrade to the
        // next engine, never kill the process. Cancellation still propagates.
        if (gemmaUsable()) {
            try {
                return enforceTerminology(request, translateGemmaEngine.translate(request))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (isDeterministic(failure)) poisonGemma()
            }
        }
        if (marianUsable()) {
            try {
                return enforceTerminology(
                    request,
                    correctLiteralIdiom(request, marianEngine.translate(request)),
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (isDeterministic(failure)) poisonMarian()
            }
        }
        return enforceTerminology(
            request,
            correctLiteralIdiom(request, polishMlKit(request, mlKitEngine.translate(request))),
        )
    }

    /**
     * Terminology is a promise on every local engine, not only the
     * prompt-capable one: speaker labels and pinned terms are enforced
     * post-hoc (see [LocalTerminologyEnforcer]).
     */
    private fun enforceTerminology(
        request: TranslationRequest,
        result: TranslationResult,
    ): TranslationResult {
        val enforced = runCatching {
            LocalTerminologyEnforcer.enforce(request, result.translatedText)
        }.getOrNull() ?: return result
        if (enforced == result.translatedText) return result
        return result.copy(translatedText = enforced)
    }

    /**
     * Literal engines never see the understanding hints. Their safety net:
     * when the whole source line IS one known non-literal expression, the
     * established rendering replaces the word-for-word output and the engine
     * id is tagged "+idiom" so history shows the correction honestly.
     * Whole-line replacement only - partial spans inside a sentence are too
     * easy to corrupt, so those stay untouched.
     */
    private fun correctLiteralIdiom(
        request: TranslationRequest,
        result: TranslationResult,
    ): TranslationResult {
        val rendering = runCatching {
            understanding().exactLineRendering(request.text, request.arabicMode)
        }.getOrNull() ?: return result
        if (rendering == result.translatedText) return result
        return result.copy(translatedText = rendering, engineId = "${result.engineId}+idiom")
    }

    /**
     * The ML Kit fallback answers in generic/MSA Arabic. In Egyptian mode,
     * run the safe dictionary pass over it so the fallback keeps as much of
     * the Egyptian style as the terminology layer guarantees, and mark the
     * engine id honestly ("+dict") when the pass changed the wording. In MSA
     * mode the generic output already matches the requested register, so it
     * passes through untouched - no Egyptian term can leak into it.
     */
    private fun polishMlKit(request: TranslationRequest, result: TranslationResult): TranslationResult {
        if (request.arabicMode != com.gamelingo.mobile.data.settings.ArabicTranslationMode.EGYPTIAN_ARABIC) {
            return result
        }
        val holder = dictionaryHolder ?: return result
        val polished = runCatching {
            holder.get().toEgyptian(request.text, result.translatedText)
        }.getOrNull() ?: return result
        if (polished == result.translatedText) return result
        return result.copy(translatedText = polished, engineId = "${result.engineId}+dict")
    }

    override fun close() {
        // ML Kit is owned by its own binding and shared with the hybrid engine;
        // closing it here too would double-close the same instance.
        translateGemmaEngine.close()
        marianEngine.close()
    }

    companion object {
        const val ENGINE_ID = "local-chain"

        /** Poison expiry: a deterministic failure is retried after this long. */
        const val POISON_TTL_MS = 15L * 60L * 1000L
    }
}

/**
 * Live view of the Gemma HD opt-in flag: a collector keeps a volatile copy of
 * the persisted setting so the per-line routing decision never touches
 * DataStore. Default false until the first emission arrives.
 */
private fun SettingsRepository.gemmaOptInFlag(): () -> Boolean {
    val optedIn = java.util.concurrent.atomic.AtomicBoolean(false)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch {
        // A failing settings read must not freeze the flag forever: keep the
        // last known value and resubscribe after a pause.
        while (true) {
            try {
                settings.collect { optedIn.set(it.gemmaHdOptIn) }
                return@launch
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                kotlinx.coroutines.delay(5_000L)
            }
        }
    }
    return { optedIn.get() }
}

/**
 * True when the device reports a thermal state where loading a 4B model would
 * throttle it into uselessness (SEVERE or worse). API 29+ only; below that the
 * platform cannot tell us, so the opt-in alone decides.
 */
private fun Context.isThermallyConstrained(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    val powerManager = getSystemService(PowerManager::class.java) ?: return false
    return powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
}
