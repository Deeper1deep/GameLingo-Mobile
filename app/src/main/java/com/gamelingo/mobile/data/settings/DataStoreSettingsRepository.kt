package com.gamelingo.mobile.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "gamelingo_settings",
)

/**
 * The encrypted API key lives in its own DataStore file, excluded from cloud
 * backup and device transfer (res/xml/backup_rules.xml, data_extraction_rules.xml):
 * its ciphertext is bound to this device's Keystore and is useless (and a
 * needless leak surface) anywhere else. "gamelingo_settings" is excluded too:
 * until the one-time migration below has run it may still hold a legacy
 * plaintext key, and a backup must never be the copy that leaks it.
 */
private val Context.secretsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "gamelingo_secrets",
)

@Singleton
class DataStoreSettingsRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val apiKeyCipher: ApiKeyCipher,
) : SettingsRepository {

    private val dataStore = context.settingsDataStore
    private val secretStore = context.secretsDataStore
    private val migrationDone = java.util.concurrent.atomic.AtomicBoolean(false)

    // Serializes migration against an explicit save/clear of the key, so a
    // migration that read the legacy value can never resurrect a key the user
    // just cleared, nor overwrite one they just saved.
    private val apiKeyMutex = Mutex()
    private val migrationFailures = java.util.concurrent.atomic.AtomicLong(0)

    /** Diagnostic count of failed migration attempts (never carries key material). */
    internal fun apiKeyMigrationFailureCount(): Long = migrationFailures.get()

    // flowOn(IO) is load-bearing: the map resolves the API key, which can
    // touch the Android Keystore. That work must never run on a collector's
    // thread: the overlay service and Compose screens collect on the main
    // thread, and a blocking keystore call there froze the app on session
    // start (v0.2.0 hotfix).
    override val settings: Flow<AppSettings> = combine(dataStore.data, secretStore.data) { prefs, secrets ->
        val region = SettingsConstraints.clampRegionFractions(
            top = prefs[KEY_REGION_TOP] ?: SettingsConstraints.DEFAULT_REGION_TOP,
            bottom = prefs[KEY_REGION_BOTTOM] ?: SettingsConstraints.DEFAULT_REGION_BOTTOM,
        )
        AppSettings(
            showOriginalText = prefs[KEY_SHOW_ORIGINAL] ?: true,
            preserveSourceColors = prefs[KEY_PRESERVE_COLORS] ?: false,
            overlayStyle = com.gamelingo.mobile.core.overlay.OverlayStyle.decodeOrDefault(prefs[KEY_OVERLAY_STYLE]),
            customOverlayPreset = com.gamelingo.mobile.core.overlay.OverlayAppearance.decodeOrNull(prefs[KEY_CUSTOM_PRESET]),
            captureIntervalMs = SettingsConstraints.clampCaptureIntervalMs(
                prefs[KEY_CAPTURE_INTERVAL_MS] ?: SettingsConstraints.DEFAULT_CAPTURE_INTERVAL_MS,
            ),
            restrictToTextRegion = prefs[KEY_RESTRICT_TO_REGION] ?: true,
            smartTextDetection = prefs[KEY_SMART_TEXT_DETECTION] ?: true,
            regionPreset = parseEnumOrDefault(
                prefs[KEY_REGION_PRESET],
                TextRegionPreset.LOWER_THIRD,
            ),
            regionTopFraction = region.top,
            regionBottomFraction = region.bottom,
            customRegionEnabled = prefs[KEY_CUSTOM_REGION_ON] ?: false,
            linkedRegion = com.gamelingo.mobile.core.region.NormalizedRegion
                .decodeOrNull(prefs[KEY_CUSTOM_REGION_LINKED]),
            independentRegions = prefs[KEY_REGION_INDEPENDENT] ?: false,
            customRegions = com.gamelingo.mobile.core.region.OrientedRegions(
                portrait = com.gamelingo.mobile.core.region.NormalizedRegion.decodeOrNull(prefs[KEY_CUSTOM_REGION_PORTRAIT]),
                landscape = com.gamelingo.mobile.core.region.NormalizedRegion.decodeOrNull(prefs[KEY_CUSTOM_REGION_LANDSCAPE]),
            ),
            translationPlacement = com.gamelingo.mobile.core.overlay.TranslationPlacement
                .decodeWithDiagnostic(prefs[KEY_TRANSLATION_PLACEMENT]).let { (placement, why) ->
                    if (why != null) android.util.Log.w("TranslationPlacement", why)
                    placement
                },
            showRegionBorder = prefs[KEY_REGION_BORDER] ?: true,
            regionSensitivity = parseEnumOrDefault(
                prefs[KEY_REGION_SENSITIVITY],
                com.gamelingo.mobile.core.region.RegionSensitivity.BALANCED,
            ),
            regionPreview = prefs[KEY_REGION_PREVIEW] ?: false,
            dedupEnabled = prefs[KEY_DEDUP] ?: true,
            ignoreUnstableText = prefs[KEY_IGNORE_UNSTABLE] ?: true,
            batterySaverEnabled = prefs[KEY_BATTERY_SAVER] ?: true,
            aiMode = parseEnumOrDefault(prefs[KEY_AI_MODE], AiMode.AUTO),
            onlineApiKey = resolveApiKey(prefs, secrets),
            cloudTranslationOptIn = prefs[KEY_CLOUD_OPT_IN] ?: false,
            autoOnlineFallback = prefs[KEY_AUTO_ONLINE_FALLBACK] ?: false,
            localAiWifiOnly = prefs[KEY_LOCAL_AI_WIFI_ONLY] ?: true,
            // Unset = on: the model only exists on disk because the user
            // deliberately downloaded ~2GB, and silently serving Marian
            // instead made local mode literal MSA (device finding). An
            // explicit off in settings is stored and preserved; the chain's
            // thermal/memory gates still protect weak devices, and with no
            // model installed this flag changes nothing.
            gemmaHdOptIn = prefs[KEY_GEMMA_HD_OPT_IN] ?: true,
            arabicTranslationMode = parseEnumOrDefault(
                prefs[KEY_ARABIC_TRANSLATION_MODE],
                ArabicTranslationMode.EGYPTIAN_ARABIC,
            ),
            userGlossaryTerms = com.gamelingo.mobile.data.settings.parseUserGlossary(prefs[KEY_USER_GLOSSARY]),
            gameProfiles = parseGameProfiles(prefs[KEY_GAME_PROFILES]),
            activeGameProfileId = prefs[KEY_ACTIVE_GAME_PROFILE],
            requestTimeoutSec = SettingsConstraints.clampTimeoutSec(
                prefs[KEY_TIMEOUT_SEC] ?: SettingsConstraints.DEFAULT_TIMEOUT_SEC,
            ),
            cacheEnabled = prefs[KEY_CACHE_ENABLED] ?: true,
            contextLines = SettingsConstraints.clampContextLines(
                prefs[KEY_CONTEXT_LINES] ?: SettingsConstraints.DEFAULT_CONTEXT_LINES,
            ),
            overlayOpacity = SettingsConstraints.clampOverlayOpacity(
                prefs[KEY_OVERLAY_OPACITY] ?: SettingsConstraints.DEFAULT_OVERLAY_OPACITY,
            ),
            overlayTextSizeSp = SettingsConstraints.clampOverlayTextSizeSp(
                prefs[KEY_OVERLAY_TEXT_SIZE] ?: SettingsConstraints.DEFAULT_OVERLAY_TEXT_SIZE_SP,
            ),
            overlayTextColor = prefs[KEY_OVERLAY_TEXT_COLOR]
                ?: com.gamelingo.mobile.core.model.OverlayColors.DEFAULT_TEXT,
            overlayBackgroundColor = prefs[KEY_OVERLAY_BG_COLOR]
                ?: com.gamelingo.mobile.core.model.OverlayColors.DEFAULT_BACKGROUND,
            overlayPosition = parseEnumOrDefault(
                prefs[KEY_OVERLAY_POSITION],
                OverlayPosition.BOTTOM,
            ),
        )
    }.flowOn(Dispatchers.IO)

    override suspend fun setShowOriginalText(show: Boolean) {
        dataStore.edit { it[KEY_SHOW_ORIGINAL] = show }
    }

    override suspend fun setCaptureIntervalMs(intervalMs: Long) {
        dataStore.edit {
            it[KEY_CAPTURE_INTERVAL_MS] = SettingsConstraints.clampCaptureIntervalMs(intervalMs)
        }
    }

    override suspend fun setRestrictToTextRegion(restrict: Boolean) {
        dataStore.edit { it[KEY_RESTRICT_TO_REGION] = restrict }
    }

    override suspend fun setCustomRegionEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_CUSTOM_REGION_ON] = enabled }
    }

    override suspend fun setLinkedRegion(region: com.gamelingo.mobile.core.region.NormalizedRegion?) {
        val clean = region?.sanitizedOrNull()
        dataStore.edit { if (clean == null) it.remove(KEY_CUSTOM_REGION_LINKED) else it[KEY_CUSTOM_REGION_LINKED] = clean.encode() }
    }

    override suspend fun setIndependentRegions(enabled: Boolean) {
        dataStore.edit { it[KEY_REGION_INDEPENDENT] = enabled }
    }

    override suspend fun clearCustomRegions() {
        dataStore.edit {
            it.remove(KEY_CUSTOM_REGION_LINKED)
            it.remove(KEY_CUSTOM_REGION_PORTRAIT)
            it.remove(KEY_CUSTOM_REGION_LANDSCAPE)
        }
    }

    override suspend fun migrateLinkedRegion(preferLandscape: Boolean) {
        dataStore.edit { prefs ->
            // Idempotent: a valid linked region is never overwritten.
            if (com.gamelingo.mobile.core.region.NormalizedRegion.decodeOrNull(prefs[KEY_CUSTOM_REGION_LINKED]) != null) {
                return@edit
            }
            val legacy = com.gamelingo.mobile.core.region.OrientedRegions(
                portrait = com.gamelingo.mobile.core.region.NormalizedRegion.decodeOrNull(prefs[KEY_CUSTOM_REGION_PORTRAIT]),
                landscape = com.gamelingo.mobile.core.region.NormalizedRegion.decodeOrNull(prefs[KEY_CUSTOM_REGION_LANDSCAPE]),
            )
            com.gamelingo.mobile.core.region.RegionResolver.migrationCandidate(legacy, preferLandscape)
                ?.let { prefs[KEY_CUSTOM_REGION_LINKED] = it.encode() }
        }
    }

    override suspend fun setCustomRegion(
        landscape: Boolean,
        region: com.gamelingo.mobile.core.region.NormalizedRegion?,
    ) {
        val key = if (landscape) KEY_CUSTOM_REGION_LANDSCAPE else KEY_CUSTOM_REGION_PORTRAIT
        // Only a valid rectangle is ever stored; anything else clears the key.
        val clean = region?.sanitizedOrNull()
        dataStore.edit { if (clean == null) it.remove(key) else it[key] = clean.encode() }
    }

    override suspend fun setTranslationPlacement(
        placement: com.gamelingo.mobile.core.overlay.TranslationPlacement,
    ) {
        dataStore.edit {
            it[KEY_TRANSLATION_PLACEMENT] =
                com.gamelingo.mobile.core.overlay.TranslationPlacement.encode(placement)
        }
    }

    override suspend fun setShowRegionBorder(show: Boolean) {
        dataStore.edit { it[KEY_REGION_BORDER] = show }
    }

    override suspend fun setRegionSensitivity(sensitivity: com.gamelingo.mobile.core.region.RegionSensitivity) {
        dataStore.edit { it[KEY_REGION_SENSITIVITY] = sensitivity.name }
    }

    override suspend fun setRegionPreview(enabled: Boolean) {
        dataStore.edit { it[KEY_REGION_PREVIEW] = enabled }
    }

    override suspend fun setSmartTextDetection(enabled: Boolean) {
        dataStore.edit { it[KEY_SMART_TEXT_DETECTION] = enabled }
    }

    override suspend fun setRegionPreset(preset: TextRegionPreset) {
        dataStore.edit { it[KEY_REGION_PRESET] = preset.name }
    }

    override suspend fun setRegionTopFraction(fraction: Float) {
        dataStore.edit {
            val current = it[KEY_REGION_BOTTOM] ?: SettingsConstraints.DEFAULT_REGION_BOTTOM
            it[KEY_REGION_TOP] =
                SettingsConstraints.clampRegionFractions(fraction, current).top
        }
    }

    override suspend fun setRegionBottomFraction(fraction: Float) {
        dataStore.edit {
            val current = it[KEY_REGION_TOP] ?: SettingsConstraints.DEFAULT_REGION_TOP
            it[KEY_REGION_BOTTOM] =
                SettingsConstraints.clampRegionFractions(current, fraction).bottom
        }
    }

    override suspend fun setDedupEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_DEDUP] = enabled }
    }

    override suspend fun setIgnoreUnstableText(ignore: Boolean) {
        dataStore.edit { it[KEY_IGNORE_UNSTABLE] = ignore }
    }

    override suspend fun setBatterySaverEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BATTERY_SAVER] = enabled }
    }

    override suspend fun setAiMode(mode: AiMode) {
        dataStore.edit { it[KEY_AI_MODE] = mode.name }
    }

    override suspend fun setOnlineApiKey(key: String) {
        apiKeyMutex.withLock {
            val trimmed = key.trim()
            // Keystore encryption off the caller's thread: this is invoked from
            // view models on the main thread.
            val encrypted = if (trimmed.isEmpty()) {
                null
            } else {
                withContext(Dispatchers.IO) { apiKeyCipher.encrypt(trimmed) }
            }
            // New location first; only then drop the legacy copies, so a crash
            // in between can never leave the user with no key at all.
            secretStore.edit { secrets ->
                if (encrypted == null) {
                    secrets.remove(KEY_ONLINE_API_KEY_ENC)
                } else {
                    secrets[KEY_ONLINE_API_KEY_ENC] = encrypted
                }
            }
            dataStore.edit { prefs ->
                prefs.remove(KEY_ONLINE_API_KEY_ENC)
                prefs.remove(KEY_ONLINE_API_KEY)
            }
        }
    }

    /**
     * Reads the key from the secrets store, falling back to a not-yet-migrated
     * legacy value (encrypted, then plaintext) so the key keeps working between
     * the update and the one-time migration. A corrupt or undecryptable value
     * in one location never masks a still-usable key in another.
     */
    private fun resolveApiKey(prefs: Preferences, secrets: Preferences): String {
        for (encoded in listOf(secrets[KEY_ONLINE_API_KEY_ENC], prefs[KEY_ONLINE_API_KEY_ENC])) {
            val decoded = encoded?.takeIf { it.isNotBlank() }
                ?.let { apiKeyCipher.decrypt(it) }
                ?.takeIf { it.isNotBlank() }
            if (decoded != null) return decoded
        }
        return prefs[KEY_ONLINE_API_KEY].orEmpty().trim()
    }

    /**
     * One-time, race-safe move of the key into the secrets store.
     *  - serialized with [setOnlineApiKey] on [apiKeyMutex]: a save or clear
     *    that lands first is never undone by a stale legacy snapshot;
     *  - never overwrites a valid key already in the secrets store (decided
     *    inside the atomic secrets edit), but does replace a blank or
     *    undecryptable value there, which would otherwise block migration
     *    forever and leave the legacy plaintext in place;
     *  - legacy plaintext is removed only after a decryptable copy exists in
     *    the secrets store (the migrated candidate, or a valid key the user
     *    already saved there);
     *  - an undecryptable legacy ciphertext with no plaintext behind it is
     *    discarded instead of being copied forward;
     *  - a failure keeps the working legacy value, counts the attempt for
     *    diagnostics (exception type only, never key material) and allows a
     *    retry on the next call.
     */
    override suspend fun migrateApiKeyIfNeeded() {
        if (!migrationDone.compareAndSet(false, true)) return
        try {
            apiKeyMutex.withLock {
                withContext(Dispatchers.IO) { migrateApiKeyLocked() }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            migrationDone.set(false)
            throw cancelled
        } catch (error: Exception) {
            migrationFailures.incrementAndGet()
            migrationDone.set(false)
            android.util.Log.w(TAG, "api key migration failed: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun migrateApiKeyLocked() {
        val snapshot = dataStore.data.first()
        val legacyEnc = snapshot[KEY_ONLINE_API_KEY_ENC]
        val plaintext = snapshot[KEY_ONLINE_API_KEY].orEmpty().trim()
        val existingSecret = secretStore.data.first()[KEY_ONLINE_API_KEY_ENC]
        val hasValidSecret = !existingSecret.isNullOrBlank() &&
            !apiKeyCipher.decrypt(existingSecret).isNullOrBlank()

        if (legacyEnc.isNullOrBlank() && plaintext.isBlank()) {
            // Nothing to move; still drop blank legacy placeholders so no
            // stale key-shaped value lingers in the settings file.
            if (legacyEnc != null || snapshot[KEY_ONLINE_API_KEY] != null) {
                dataStore.edit { prefs ->
                    prefs.remove(KEY_ONLINE_API_KEY_ENC)
                    prefs.remove(KEY_ONLINE_API_KEY)
                }
            }
            return
        }

        if (hasValidSecret) {
            // The user already has a working key in the secrets store; the
            // legacy copies are pure leak surface now. Remove them without
            // touching the valid secret.
            dataStore.edit { prefs ->
                prefs.remove(KEY_ONLINE_API_KEY_ENC)
                prefs.remove(KEY_ONLINE_API_KEY)
            }
            return
        }

        val usableLegacyEnc = legacyEnc?.takeIf {
            it.isNotBlank() && !apiKeyCipher.decrypt(it).isNullOrBlank()
        }
        val candidate: String? = usableLegacyEnc ?: if (plaintext.isNotBlank()) {
            runCatching { apiKeyCipher.encrypt(plaintext) }.getOrNull()
                ?.takeIf { apiKeyCipher.decrypt(it) == plaintext }
        } else {
            null
        }
        if (candidate == null) {
            if (plaintext.isNotBlank()) {
                // Could not encrypt: keep the working plaintext, try again later.
                migrationFailures.incrementAndGet()
                migrationDone.set(false)
            } else {
                // Only an undecryptable ciphertext remained: it can never work here.
                dataStore.edit { prefs ->
                    prefs.remove(KEY_ONLINE_API_KEY_ENC)
                    prefs.remove(KEY_ONLINE_API_KEY)
                }
            }
            return
        }
        secretStore.edit { secrets ->
            val current = secrets[KEY_ONLINE_API_KEY_ENC]
            // Replace only a missing/unusable value; a valid key saved
            // meanwhile always wins over the migrated candidate.
            if (current.isNullOrBlank() || apiKeyCipher.decrypt(current).isNullOrBlank()) {
                secrets[KEY_ONLINE_API_KEY_ENC] = candidate
            }
        }
        val stored = secretStore.data.first()[KEY_ONLINE_API_KEY_ENC]
        if (!stored.isNullOrBlank() && !apiKeyCipher.decrypt(stored).isNullOrBlank()) {
            dataStore.edit { prefs ->
                prefs.remove(KEY_ONLINE_API_KEY_ENC)
                prefs.remove(KEY_ONLINE_API_KEY)
            }
        } else {
            migrationFailures.incrementAndGet()
            migrationDone.set(false)
        }
    }

    override suspend fun setCloudTranslationOptIn(enabled: Boolean) {
        dataStore.edit { it[KEY_CLOUD_OPT_IN] = enabled }
    }

    override suspend fun setAutoOnlineFallback(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_ONLINE_FALLBACK] = enabled }
    }

    override suspend fun setLocalAiWifiOnly(enabled: Boolean) {
        dataStore.edit { it[KEY_LOCAL_AI_WIFI_ONLY] = enabled }
    }

    override suspend fun setGemmaHdOptIn(enabled: Boolean) {
        dataStore.edit { it[KEY_GEMMA_HD_OPT_IN] = enabled }
    }

    override suspend fun setArabicTranslationMode(mode: ArabicTranslationMode) {
        dataStore.edit { it[KEY_ARABIC_TRANSLATION_MODE] = mode.name }
    }

    override suspend fun setUserGlossaryTerms(terms: List<UserGlossaryTerm>) {
        dataStore.edit { it[KEY_USER_GLOSSARY] = userGlossaryJson.encodeToString(terms) }
    }

    override suspend fun setGameProfiles(profiles: List<GameProfile>) {
        dataStore.edit { prefs ->
            prefs[KEY_GAME_PROFILES] = encodeGameProfiles(profiles)
            // Deleting the active profile must not leave a dangling selection.
            val active = prefs[KEY_ACTIVE_GAME_PROFILE]
            if (active != null && profiles.none { it.id == active }) {
                prefs.remove(KEY_ACTIVE_GAME_PROFILE)
            }
        }
    }

    override suspend fun setActiveGameProfileId(id: String?) {
        dataStore.edit { prefs ->
            if (id == null) prefs.remove(KEY_ACTIVE_GAME_PROFILE)
            else prefs[KEY_ACTIVE_GAME_PROFILE] = id
        }
    }

    override suspend fun setRequestTimeoutSec(seconds: Int) {
        dataStore.edit { it[KEY_TIMEOUT_SEC] = SettingsConstraints.clampTimeoutSec(seconds) }
    }

    override suspend fun setCacheEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_CACHE_ENABLED] = enabled }
    }

    override suspend fun setContextLines(lines: Int) {
        dataStore.edit { it[KEY_CONTEXT_LINES] = SettingsConstraints.clampContextLines(lines) }
    }

    override suspend fun setOverlayOpacity(opacity: Float) {
        dataStore.edit { it[KEY_OVERLAY_OPACITY] = SettingsConstraints.clampOverlayOpacity(opacity) }
    }

    override suspend fun setOverlayTextSizeSp(sizeSp: Int) {
        dataStore.edit {
            it[KEY_OVERLAY_TEXT_SIZE] = SettingsConstraints.clampOverlayTextSizeSp(sizeSp)
        }
    }

    override suspend fun setOverlayTextColor(argb: Long) {
        dataStore.edit { it[KEY_OVERLAY_TEXT_COLOR] = argb }
    }

    override suspend fun setOverlayBackgroundColor(argb: Long) {
        dataStore.edit { it[KEY_OVERLAY_BG_COLOR] = argb }
    }

    override suspend fun setOverlayStyle(style: com.gamelingo.mobile.core.overlay.OverlayStyle) {
        dataStore.edit { it[KEY_OVERLAY_STYLE] = com.gamelingo.mobile.core.overlay.OverlayStyle.encode(style) }
    }

    override suspend fun setCustomOverlayPreset(preset: com.gamelingo.mobile.core.overlay.OverlayAppearance?) {
        dataStore.edit {
            if (preset == null) it.remove(KEY_CUSTOM_PRESET)
            else it[KEY_CUSTOM_PRESET] = com.gamelingo.mobile.core.overlay.OverlayAppearance.encode(preset)
        }
    }

    override suspend fun setPreserveSourceColors(enabled: Boolean) {
        dataStore.edit { it[KEY_PRESERVE_COLORS] = enabled }
    }

    override suspend fun setOverlayPosition(position: OverlayPosition) {
        dataStore.edit { it[KEY_OVERLAY_POSITION] = position.name }
    }

    private companion object {
        const val TAG = "DataStoreSettings"
        val KEY_SHOW_ORIGINAL = booleanPreferencesKey("show_original_text")
        val KEY_PRESERVE_COLORS = booleanPreferencesKey("preserve_source_colors")
        val KEY_CUSTOM_REGION_ON = booleanPreferencesKey("custom_region_enabled")
        val KEY_CUSTOM_REGION_LINKED = stringPreferencesKey("custom_region_linked")
        val KEY_REGION_INDEPENDENT = booleanPreferencesKey("custom_region_independent")
        val KEY_CUSTOM_REGION_PORTRAIT = stringPreferencesKey("custom_region_portrait")
        val KEY_CUSTOM_REGION_LANDSCAPE = stringPreferencesKey("custom_region_landscape")
        val KEY_TRANSLATION_PLACEMENT = stringPreferencesKey("translation_placement_json")
        val KEY_REGION_BORDER = booleanPreferencesKey("custom_region_border")
        val KEY_REGION_SENSITIVITY = stringPreferencesKey("custom_region_sensitivity")
        val KEY_REGION_PREVIEW = booleanPreferencesKey("custom_region_preview")
        val KEY_OVERLAY_STYLE = stringPreferencesKey("overlay_style_json")
        val KEY_CUSTOM_PRESET = stringPreferencesKey("overlay_custom_preset_json")
        val KEY_CAPTURE_INTERVAL_MS = longPreferencesKey("capture_interval_ms")
        val KEY_RESTRICT_TO_REGION = booleanPreferencesKey("restrict_to_text_region")
        val KEY_SMART_TEXT_DETECTION = booleanPreferencesKey("smart_text_detection")
        val KEY_REGION_PRESET = stringPreferencesKey("region_preset")
        val KEY_REGION_TOP = floatPreferencesKey("region_top_fraction")
        val KEY_REGION_BOTTOM = floatPreferencesKey("region_bottom_fraction")
        val KEY_DEDUP = booleanPreferencesKey("dedup_enabled")
        val KEY_IGNORE_UNSTABLE = booleanPreferencesKey("ignore_unstable_text")
        val KEY_BATTERY_SAVER = booleanPreferencesKey("battery_saver_enabled")
        val KEY_AI_MODE = stringPreferencesKey("ai_mode")
        val KEY_ONLINE_API_KEY = stringPreferencesKey("online_api_key")
        val KEY_ONLINE_API_KEY_ENC = stringPreferencesKey("online_api_key_enc")
        val KEY_CLOUD_OPT_IN = booleanPreferencesKey("cloud_translation_opt_in")
        val KEY_AUTO_ONLINE_FALLBACK = booleanPreferencesKey("auto_online_fallback")
        val KEY_LOCAL_AI_WIFI_ONLY = booleanPreferencesKey("local_ai_wifi_only")
        val KEY_GEMMA_HD_OPT_IN = booleanPreferencesKey("gemma_hd_opt_in")
        val KEY_ARABIC_TRANSLATION_MODE = stringPreferencesKey("arabic_translation_mode")
        val KEY_USER_GLOSSARY = stringPreferencesKey("user_glossary_terms")
        val KEY_GAME_PROFILES = stringPreferencesKey("game_profiles_json")
        val KEY_ACTIVE_GAME_PROFILE = stringPreferencesKey("active_game_profile_id")

        internal val userGlossaryJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val KEY_TIMEOUT_SEC = intPreferencesKey("request_timeout_sec")
        val KEY_CACHE_ENABLED = booleanPreferencesKey("cache_enabled")
        val KEY_CONTEXT_LINES = intPreferencesKey("context_lines")
        val KEY_OVERLAY_OPACITY = floatPreferencesKey("overlay_opacity")
        val KEY_OVERLAY_TEXT_SIZE = intPreferencesKey("overlay_text_size_sp")
        val KEY_OVERLAY_TEXT_COLOR = longPreferencesKey("overlay_text_color")
        val KEY_OVERLAY_BG_COLOR = longPreferencesKey("overlay_background_color")
        val KEY_OVERLAY_POSITION = stringPreferencesKey("overlay_position")
    }
}
