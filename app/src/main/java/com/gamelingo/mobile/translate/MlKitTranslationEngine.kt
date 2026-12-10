package com.gamelingo.mobile.translate

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.gamelingo.mobile.data.settings.SettingsRepository
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Free on-device English-to-Arabic translation via ML Kit. Output is standard
 * Arabic (not full Egyptian colloquial), which is why it is the offline
 * fallback rather than the primary engine. The ~30MB model downloads once on
 * first use and then works fully offline.
 *
 * Download consent: the model is NEVER fetched implicitly over a metered
 * connection. A download may start only when the active network is unmetered
 * (Wi-Fi/ethernet) OR the user explicitly turned the "Wi-Fi only" local-model
 * setting off ([com.gamelingo.mobile.data.settings.AppSettings.localAiWifiOnly]
 * = false is that explicit consent to metered downloads). Otherwise
 * [ensureReady] fails with the displayable [ModelDownloadConsentException]
 * instead of silently burning mobile data; an already-downloaded model needs
 * no consent and no network at all.
 */
@Singleton
class MlKitTranslationEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
) : TranslationEngine {

    /**
     * The ML Kit model is not on the device yet and downloading it now would
     * use a metered connection without the user's consent. [code] is the
     * stable, displayable reason the UI maps to a "connect to Wi-Fi or allow
     * mobile-data downloads" prompt.
     */
    class ModelDownloadConsentException : Exception(
        "ML Kit model download needs Wi-Fi (or explicit mobile-data consent in settings)",
    ) {
        val code: String = CODE

        companion object {
            const val CODE = "mlkit_download_wifi_required"
        }
    }

    override val engineId: String = ENGINE_ID

    private val translator: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            // Language pair is defined once in TranslationLanguages; ML Kit
            // language tags are the same ISO codes for this pair.
            .setSourceLanguage(TranslationLanguages.CURRENT.sourceCode)
            .setTargetLanguage(TranslationLanguages.CURRENT.targetCode)
            .build(),
    )

    @Volatile
    private var modelReady = false

    private val readyMutex = Mutex()

    /**
     * Makes the model usable: a no-op when it is already on the device,
     * otherwise a consent-gated download (see class doc). Idempotent and
     * serialized, so concurrent warm-up/translate calls share one download.
     */
    override suspend fun ensureReady() {
        if (modelReady) return
        readyMutex.withLock {
            if (modelReady) return
            if (isModelDownloaded()) {
                modelReady = true
                return
            }
            val wifiOnly = settingsRepository.settings.first().localAiWifiOnly
            if (!downloadAllowed(unmetered = isUnmetered(), wifiOnly = wifiOnly)) {
                throw ModelDownloadConsentException()
            }
            suspendCancellableCoroutine<Unit> { continuation ->
                translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                    .addOnSuccessListener {
                        modelReady = true
                        continuation.resume(Unit)
                    }
                    .addOnFailureListener { error -> continuation.resumeWithException(error) }
            }
        }
    }

    private fun isUnmetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        ensureReady()
        val translated = suspendCancellableCoroutine<String> { continuation ->
            translator.translate(request.text)
                .addOnSuccessListener { text -> continuation.resume(text) }
                .addOnFailureListener { error -> continuation.resumeWithException(error) }
        }
        return TranslationResult(translatedText = translated.trim(), engineId = engineId)
    }

    /** Whether the model is already on the device (no download needed). */
    suspend fun isModelDownloaded(): Boolean {
        val manager = RemoteModelManager.getInstance()
        return suspendCancellableCoroutine { continuation ->
            manager.getDownloadedModels(com.google.mlkit.nl.translate.TranslateRemoteModel::class.java)
                .addOnSuccessListener { models ->
                    continuation.resume(models.any { it.language == TranslationLanguages.CURRENT.targetCode })
                }
                .addOnFailureListener { error -> continuation.resumeWithException(error) }
        }
    }

    override fun close() {
        modelReady = false
        translator.close()
    }

    companion object {
        const val ENGINE_ID = "mlkit-ondevice"

        /**
         * Pure consent gate, unit-tested: a download may start on an
         * unmetered network, or on any network when the user explicitly
         * disabled Wi-Fi-only downloads. Metered + Wi-Fi-only = refuse.
         */
        internal fun downloadAllowed(unmetered: Boolean, wifiOnly: Boolean): Boolean =
            unmetered || !wifiOnly
    }
}
