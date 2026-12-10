package com.gamelingo.mobile.ui.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gamelingo.mobile.data.settings.AiMode
import com.gamelingo.mobile.data.settings.AppSettings
import com.gamelingo.mobile.data.settings.OverlayPosition
import com.gamelingo.mobile.data.settings.SettingsRepository
import com.gamelingo.mobile.data.settings.TextRegionPreset
import com.gamelingo.mobile.translate.TranslationRequest
import com.gamelingo.mobile.translate.local.EgyptianDictionaryHolder
import com.gamelingo.mobile.translate.local.LocalAiModelState
import com.gamelingo.mobile.translate.local.LocalEngineChain
import com.gamelingo.mobile.translate.local.LocalModelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Outcome of the settings-screen local translation test. */
data class LocalTestResult(
    val translatedText: String,
    val engineId: String,
    val elapsedMs: Long,
    val error: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: SettingsRepository,
    private val localModelManager: LocalModelManager,
    private val localEngineChain: LocalEngineChain,
    private val dictionaryHolder: EgyptianDictionaryHolder,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = repository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())

    fun setShowOriginalText(show: Boolean) =
        viewModelScope.launch { repository.setShowOriginalText(show) }

    fun setCaptureIntervalMs(intervalMs: Long) =
        viewModelScope.launch { repository.setCaptureIntervalMs(intervalMs) }

    fun setRestrictToTextRegion(restrict: Boolean) =
        viewModelScope.launch { repository.setRestrictToTextRegion(restrict) }

    fun setSmartTextDetection(enabled: Boolean) =
        viewModelScope.launch { repository.setSmartTextDetection(enabled) }

    fun setRegionPreset(preset: TextRegionPreset) =
        viewModelScope.launch { repository.setRegionPreset(preset) }

    fun setRegionTopFraction(fraction: Float) =
        viewModelScope.launch { repository.setRegionTopFraction(fraction) }

    fun setRegionBottomFraction(fraction: Float) =
        viewModelScope.launch { repository.setRegionBottomFraction(fraction) }

    fun setDedupEnabled(enabled: Boolean) =
        viewModelScope.launch { repository.setDedupEnabled(enabled) }

    fun setIgnoreUnstableText(ignore: Boolean) =
        viewModelScope.launch { repository.setIgnoreUnstableText(ignore) }

    fun setBatterySaverEnabled(enabled: Boolean) =
        viewModelScope.launch { repository.setBatterySaverEnabled(enabled) }

    fun setAiMode(mode: AiMode) =
        viewModelScope.launch { repository.setAiMode(mode) }

    fun setOnlineApiKey(key: String) =
        viewModelScope.launch { repository.setOnlineApiKey(key) }

    fun setCloudTranslationOptIn(enabled: Boolean) =
        viewModelScope.launch { repository.setCloudTranslationOptIn(enabled) }

    fun setAutoOnlineFallback(enabled: Boolean) =
        viewModelScope.launch { repository.setAutoOnlineFallback(enabled) }

    fun setLocalAiWifiOnly(enabled: Boolean) =
        viewModelScope.launch { repository.setLocalAiWifiOnly(enabled) }

    fun setGemmaHdOptIn(enabled: Boolean) =
        viewModelScope.launch { repository.setGemmaHdOptIn(enabled) }

    fun setArabicTranslationMode(mode: com.gamelingo.mobile.data.settings.ArabicTranslationMode) =
        viewModelScope.launch { repository.setArabicTranslationMode(mode) }

    /** Pin a term the user wants rendered their way (wins over the bundled dictionary). */
    fun addUserGlossaryTerm(
        en: String,
        ar: String,
        game: String = "",
        pronunciation: String = "",
        note: String = "",
    ) = viewModelScope.launch {
        val source = en.trim()
        val rendering = ar.trim()
        if (source.isEmpty() || rendering.isEmpty()) return@launch
        val current = repository.settings.first().userGlossaryTerms
            .filterNot { it.en.equals(source, ignoreCase = true) }
        repository.setUserGlossaryTerms(
            current + com.gamelingo.mobile.data.settings.UserGlossaryTerm(source, rendering, game.trim(), pronunciation.trim(), note.trim()),
        )
    }

    // ---- Per-game profiles ----

    /**
     * Creates a profile pinning the CURRENT global setup (region, dialect,
     * engine) so the user can then diverge it per game, and activates it.
     */
    fun createGameProfile(name: String) = viewModelScope.launch {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@launch
        val current = repository.settings.first()
        val profile = com.gamelingo.mobile.data.settings.GameProfile(
            id = "profile-${System.currentTimeMillis()}",
            name = trimmed,
            regionPreset = current.regionPreset.name,
            regionTopFraction = current.regionTopFraction,
            regionBottomFraction = current.regionBottomFraction,
            customRegionEnabled = current.customRegionEnabled,
            linkedRegionEncoded = current.linkedRegion?.encode(),
            arabicMode = current.arabicTranslationMode.name,
            aiMode = current.aiMode.name,
        )
        repository.setGameProfiles(current.gameProfiles + profile)
        repository.setActiveGameProfileId(profile.id)
    }

    /** Manual switching; the choice is persisted (last used profile is remembered). */
    fun setActiveGameProfile(id: String?) = viewModelScope.launch {
        repository.setActiveGameProfileId(id)
    }

    fun deleteGameProfile(id: String) = viewModelScope.launch {
        val current = repository.settings.first()
        repository.setGameProfiles(current.gameProfiles.filterNot { it.id == id })
    }

    fun setGameProfileCharacterNames(id: String, namesCsv: String) = viewModelScope.launch {
        val names = namesCsv.split(',', '،')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        updateGameProfile(id) { it.copy(characterNames = names) }
    }

    /** Adds a glossary term to one profile; it wins over global terms for that game. */
    fun addGameProfileTerm(id: String, en: String, ar: String) = viewModelScope.launch {
        val source = en.trim()
        val rendering = ar.trim()
        if (source.isEmpty() || rendering.isEmpty()) return@launch
        updateGameProfile(id) { profile ->
            profile.copy(
                glossaryTerms = profile.glossaryTerms
                    .filterNot { it.en.equals(source, ignoreCase = true) } +
                    com.gamelingo.mobile.data.settings.UserGlossaryTerm(source, rendering),
            )
        }
    }

    private suspend fun updateGameProfile(
        id: String,
        transform: (com.gamelingo.mobile.data.settings.GameProfile) ->
            com.gamelingo.mobile.data.settings.GameProfile,
    ) {
        val current = repository.settings.first()
        repository.setGameProfiles(
            current.gameProfiles.map { if (it.id == id) transform(it) else it },
        )
    }

    fun removeUserGlossaryTerm(en: String) = viewModelScope.launch {
        val current = repository.settings.first().userGlossaryTerms
            .filterNot { it.en.equals(en, ignoreCase = true) }
        repository.setUserGlossaryTerms(current)
    }

    // ---- Local AI engine section ----

    /** Per-model download/install state for the local AI cards. */
    val localAiStates: StateFlow<Map<String, LocalAiModelState>> = localModelManager.states

    private val _localModelSpecs = MutableStateFlow<List<LocalModelManager.ModelSpec>>(emptyList())

    /** Models known to the bundled manifest, in display order; loaded off the main thread. */
    val localModelSpecs: StateFlow<List<LocalModelManager.ModelSpec>> = _localModelSpecs.asStateFlow()

    private val _localAiVerifying = MutableStateFlow(false)

    /**
     * True while model states are being re-read from disk (which can hash a
     * pre-marker install) or a model is being deleted, so the settings UI can
     * show a visible "verifying" state instead of looking frozen/idle.
     */
    val localAiVerifying: StateFlow<Boolean> = _localAiVerifying.asStateFlow()

    private var refreshJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _localModelSpecs.value = runCatching { localModelManager.specs() }.getOrDefault(emptyList())
        }
    }

    /** Version of the active Egyptian dictionary. */
    fun dictionaryVersion(): Int = dictionaryHolder.get().version

    /** Off the main thread: a pre-marker install is hashed once on first read. */
    fun refreshLocalAiStates() {
        if (refreshJob?.isActive == true) return
        _localAiVerifying.value = true
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                if (_localModelSpecs.value.isEmpty()) {
                    _localModelSpecs.value = localModelManager.specs()
                }
                localModelManager.refreshStates()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // States stay as they were; the verifying indicator clears in
                // finally and a later refresh can retry.
            } finally {
                _localAiVerifying.value = false
            }
        }
    }

    /** Starts a consented model download; Wi-Fi preference comes from settings. */
    fun downloadLocalModel(modelId: String) = viewModelScope.launch(Dispatchers.IO) {
        // The manager hashes and cleans up large files on the caller's
        // thread after the download, so the whole call stays on IO. Reading
        // the already-collected settings StateFlow avoids leaking a new
        // stateIn collector into viewModelScope on every tap.
        val wifiOnly = settings.value.localAiWifiOnly
        try {
            localModelManager.download(modelId, preferWifi = wifiOnly)
            // Downloading the ~2GB HD model IS the opt-in: without this the
            // chain silently kept serving Marian and the user's local mode
            // stayed literal MSA despite the big model on disk (device
            // finding). The thermal/memory gates in the chain still apply,
            // and the switch in settings can turn it back off.
            if (modelId == com.gamelingo.mobile.translate.local.LocalModelManager.MODEL_TRANSLATEGEMMA) {
                repository.setGemmaHdOptIn(true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Failures surface through localAiStates (Failed with the reason).
        }
    }

    fun deleteLocalModel(modelId: String) = viewModelScope.launch(Dispatchers.IO) {
        _localAiVerifying.value = true
        try {
            localModelManager.deleteModel(modelId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Re-read the real on-disk state below instead of assuming.
            runCatching { localModelManager.refreshStates() }
        } finally {
            _localAiVerifying.value = false
        }
    }

    private val _localTestResult = MutableStateFlow<LocalTestResult?>(null)

    /** Result of the last settings-screen local translation test, if any. */
    val localTestResult: StateFlow<LocalTestResult?> = _localTestResult.asStateFlow()

    private val _localTestRunning = MutableStateFlow(false)
    val localTestRunning: StateFlow<Boolean> = _localTestRunning.asStateFlow()

    /**
     * Runs one fixed game line through the local chain and reports the real
     * engine id and wall-clock time, so the user can see both quality and speed
     * of what is actually installed. Never fakes a working local engine: with
     * no model installed the error says so plainly.
     */
    fun testLocalTranslation() = viewModelScope.launch {
        if (_localTestRunning.value) return@launch
        _localTestRunning.value = true
        try {
            val start = System.currentTimeMillis()
            val result = try {
                // May load/hash model files: never on the main thread.
                withContext(Dispatchers.IO) {
                    localEngineChain.translate(
                        TranslationRequest(text = "The heist went sideways, grab the money and run."),
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                _localTestResult.value = LocalTestResult(
                    translatedText = "",
                    engineId = "none",
                    elapsedMs = System.currentTimeMillis() - start,
                    error = error.message ?: error.javaClass.simpleName,
                )
                return@launch
            }
            _localTestResult.value = LocalTestResult(
                translatedText = result.translatedText,
                engineId = result.engineId,
                elapsedMs = System.currentTimeMillis() - start,
            )
        } finally {
            _localTestRunning.value = false
        }
    }

    fun setRequestTimeoutSec(seconds: Int) =
        viewModelScope.launch { repository.setRequestTimeoutSec(seconds) }

    fun setCacheEnabled(enabled: Boolean) =
        viewModelScope.launch { repository.setCacheEnabled(enabled) }

    fun setContextLines(lines: Int) =
        viewModelScope.launch { repository.setContextLines(lines) }

    fun setOverlayOpacity(opacity: Float) =
        viewModelScope.launch { repository.setOverlayOpacity(opacity) }

    fun setOverlayTextSizeSp(sizeSp: Int) =
        viewModelScope.launch { repository.setOverlayTextSizeSp(sizeSp) }

    fun setOverlayTextColor(argb: Long) =
        viewModelScope.launch { repository.setOverlayTextColor(argb) }

    fun setOverlayBackgroundColor(argb: Long) =
        viewModelScope.launch { repository.setOverlayBackgroundColor(argb) }

    /** Applies a whole appearance (editor "Apply" and preset taps). */
    fun applyAppearance(a: com.gamelingo.mobile.core.overlay.OverlayAppearance) {
        val s = a.sanitized()
        viewModelScope.launch {
            repository.setOverlayTextColor(s.textColor)
            repository.setOverlayBackgroundColor(s.backgroundColor)
            repository.setOverlayOpacity(s.opacity)
            repository.setOverlayTextSizeSp(s.textSizeSp)
            repository.setOverlayStyle(s.style)
        }
    }

    fun saveCustomPreset(a: com.gamelingo.mobile.core.overlay.OverlayAppearance?) =
        viewModelScope.launch { repository.setCustomOverlayPreset(a) }

    fun setIndependentRegions(enabled: Boolean) =
        viewModelScope.launch { repository.setIndependentRegions(enabled) }

    /** Explicit user reset: turns the custom area off and forgets its rectangles. */
    fun resetCustomRegions() = viewModelScope.launch {
        repository.setCustomRegionEnabled(false)
        repository.clearCustomRegions()
    }

    fun setCustomRegionEnabled(enabled: Boolean) =
        viewModelScope.launch { repository.setCustomRegionEnabled(enabled) }

    fun setCustomRegion(landscape: Boolean, region: com.gamelingo.mobile.core.region.NormalizedRegion?) =
        viewModelScope.launch { repository.setCustomRegion(landscape, region) }

    fun setTranslationPlacement(p: com.gamelingo.mobile.core.overlay.TranslationPlacement) =
        viewModelScope.launch { repository.setTranslationPlacement(p) }

    fun setShowRegionBorder(show: Boolean) =
        viewModelScope.launch { repository.setShowRegionBorder(show) }

    fun setRegionSensitivity(s: com.gamelingo.mobile.core.region.RegionSensitivity) =
        viewModelScope.launch { repository.setRegionSensitivity(s) }

    fun setRegionPreview(enabled: Boolean) =
        viewModelScope.launch { repository.setRegionPreview(enabled) }

    fun setPreserveSourceColors(enabled: Boolean) =
        viewModelScope.launch { repository.setPreserveSourceColors(enabled) }

    fun setOverlayPosition(position: OverlayPosition) =
        viewModelScope.launch { repository.setOverlayPosition(position) }
}
