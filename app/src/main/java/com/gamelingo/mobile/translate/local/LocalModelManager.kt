package com.gamelingo.mobile.translate.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/** Lifecycle of one downloadable local model. */
sealed interface LocalAiModelState {
    /** No verified model on disk. The engine must not claim it works. */
    data object NotInstalled : LocalAiModelState

    data class Downloading(
        val fileName: String,
        val fileIndex: Int,
        val fileCount: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : LocalAiModelState

    data object Verifying : LocalAiModelState

    data class Installed(val version: Int, val sizeBytes: Long) : LocalAiModelState

    /** Download or verification failed; partial files were kept for resume. */
    data class Failed(val reason: String) : LocalAiModelState
}

/**
 * Owns the downloadable local translation models (Marian EN-AR and the optional
 * TranslateGemma HD model): presence check, consented download (Wi-Fi preferred,
 * resumable), SHA-256 verification before ANY load, atomic versioned install into
 * private storage, safe updates with old-file cleanup, and deletion from settings.
 * A model never runs before its hashes verify, and no model ships inside the APK.
 */
@Singleton
class LocalModelManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttp: OkHttpClient,
) {

    /** Test-only seam: a manifest replacing the bundled asset. */
    internal var manifestOverride: String? = null
        set(value) {
            field = value
            cachedSpecs = null
            // A different manifest can mean different model versions/hashes:
            // invalidate cached dirs and poison state tied to the old specs.
            generations.keys.forEach { bumpGeneration(it) }
            verifiedDirs.clear()
            refreshStates()
        }

    @Serializable
    class ManifestFile(val name: String, val url: String, val sha256: String, val size: Long)

    @Serializable
    class ModelSpec(
        val id: String,
        val version: Int,
        val modelName: String,
        val license: String,
        val attribution: String,
        val dialectNote: String = "",
        val files: List<ManifestFile>,
    )

    @Serializable
    private class ManifestRoot(val models: List<ModelSpec>)

    private val downloadMutex = Mutex()

    // Starts empty on purpose: reading the real state can hash multi-GB model
    // files (pre-marker installs), which must never run in a constructor on
    // whatever thread injected this. refreshStates() fills it off the main thread.
    private val _states = MutableStateFlow<Map<String, LocalAiModelState>>(emptyMap())

    /** Verified install directory per model, so the per-line checks do not hit the disk each time. */
    private val verifiedDirs = java.util.concurrent.ConcurrentHashMap<String, File>()

    /**
     * Per-model generation, bumped whenever the model on disk changes
     * (download start/finish, delete). Engines snapshot it before loading and
     * discard the load if it moved; the chain clears poisoned state when it
     * moves, so a re-downloaded model is retried instead of staying banned.
     */
    private val generations = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Models currently downloading/deleting: not usable until the mutation ends. */
    private val mutatingModels: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Current generation of [modelId] (see [generations]). */
    fun generation(modelId: String): Long = generations[modelId] ?: 0L

    private fun bumpGeneration(modelId: String) {
        generations.merge(modelId, 1L) { old, one -> old + one }
        verifiedDirs.remove(modelId)
    }

    /** Per-model observable state for the settings screen. */
    val states: StateFlow<Map<String, LocalAiModelState>> = _states.asStateFlow()

    @Volatile
    private var cachedSpecs: Map<String, ModelSpec>? = null

    /** All models known to the bundled manifest, in display order. */
    fun specs(): List<ModelSpec> = loadSpecs().values.toList()

    fun spec(modelId: String): ModelSpec? = loadSpecs()[modelId]

    /** Current state of one model. */
    fun stateOf(modelId: String): LocalAiModelState =
        _states.value[modelId] ?: LocalAiModelState.NotInstalled

    /**
     * Directory holding the verified current install of [modelId], or null.
     * "Verified" means the completion marker exists: it is written only after
     * every file's SHA-256 passed. A directory from an older build without a
     * marker is verified lazily once (hashes re-checked, marker written); a
     * directory whose files fail verification is NOT an install: the bad file
     * is deleted so a future download restarts it, and the model reports as
     * not installed instead of loading corrupt weights.
     */
    fun modelDir(modelId: String): File? {
        // Never hand out even a cached directory while it is being
        // downloaded over or deleted.
        if (modelId in mutatingModels) return null
        verifiedDirs[modelId]?.let { cached ->
            if (cached.isDirectory) return cached
            verifiedDirs.remove(modelId)
        }
        val found = resolveModelDir(modelId)
        if (found != null) verifiedDirs[modelId] = found
        return found
    }

    private fun resolveModelDir(modelId: String): File? {
        val spec = spec(modelId) ?: return null
        // A model being downloaded/deleted is not usable mid-mutation, even
        // if the previous install's files still look complete on disk.
        if (modelId in mutatingModels) return null
        // Only the CURRENT manifest version's directory is ever accepted: an
        // older install left by a previous app/manifest version is ignored
        // (reported not installed) until the current version downloads and
        // verifies; it is never loaded on trust.
        val dir = File(context.filesDir, "$MODEL_ROOT/${modelId}_v${spec.version}")
        if (!dir.isDirectory) return null
        val sizesMatch = spec.files.all {
            val f = File(dir, it.name)
            f.isFile && f.length() == it.size
        }
        if (!sizesMatch) return null
        val marker = File(dir, VERIFIED_MARKER)
        val markerText = if (marker.isFile) {
            runCatching { marker.readText() }.getOrNull()
        } else {
            null
        }
        return when (
            VerifiedMarker.decide(markerText, spec.version, spec.version, appVersionCode())
        ) {
            VerifiedMarker.Decision.TRUST -> dir
            // Legacy marker, app updated since verification, or anything
            // suspicious: re-hash the files already on disk once and rewrite
            // the marker. Local work only - never a re-download.
            VerifiedMarker.Decision.REHASH -> if (verifyAndMark(dir, spec)) dir else null
            VerifiedMarker.Decision.REJECT -> null
        }
    }

    /** Hash check against the manifest; writes the versioned marker on success. */
    private fun verifyAndMark(dir: File, spec: ModelSpec): Boolean {
        for (file in spec.files) {
            val onDisk = File(dir, file.name)
            if (!onDisk.isFile || sha256(onDisk) != file.sha256) {
                onDisk.delete()
                File(dir, VERIFIED_MARKER).delete()
                return false
            }
        }
        File(dir, VERIFIED_MARKER).writeText(VerifiedMarker.format(spec.version, appVersionCode()))
        return true
    }

    @Volatile
    private var cachedAppVersionCode: Int? = null

    /** This app's versionCode, recorded in markers so an update re-verifies once. */
    private fun appVersionCode(): Int {
        cachedAppVersionCode?.let { return it }
        val code = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION") info.versionCode
            }
        }.getOrDefault(0)
        cachedAppVersionCode = code
        return code
    }

    fun isInstalled(modelId: String): Boolean = modelDir(modelId) != null

    fun modelFile(modelId: String, name: String): File? =
        modelDir(modelId)?.let { File(it, name) }?.takeIf { it.isFile }

    fun installedVersion(modelId: String): Int? =
        modelDir(modelId)?.name?.removePrefix("${modelId}_v")?.toIntOrNull()

    fun installedSizeBytes(modelId: String): Long =
        modelDir(modelId)?.listFiles()?.sumOf { it.length() } ?: 0L

    /** Parses the bundled manifest (assets/local_ai/model_manifest.json). */
    private fun loadSpecs(): Map<String, ModelSpec> {
        cachedSpecs?.let { return it }
        val specs = (manifestOverride ?: runCatching {
            context.assets.open("$ASSET_DIR/model_manifest.json").bufferedReader().use { it.readText() }
        }.getOrNull())?.let { text ->
            runCatching {
                Json { ignoreUnknownKeys = true }.decodeFromString<ManifestRoot>(text).models
            }.getOrNull()
        }?.associateBy { it.id } ?: emptyMap()
        cachedSpecs = specs
        return specs
    }

    /**
     * Downloads and verifies one model. Requires an unmetered connection when
     * [preferWifi] is set (the user's choice in settings); throws
     * [MeteredConnectionException] instead of burning mobile data without consent.
     * Partial files are kept so an interrupted download resumes with HTTP Range.
     * The model is loadable only after every file's SHA-256 verifies.
     */
    suspend fun download(modelId: String, preferWifi: Boolean) {
        downloadMutex.withLock {
            val spec = spec(modelId)
                ?: throw ModelManagerException("manifest_missing", "Unknown model id: $modelId")
            validateSpec(spec)
            if (preferWifi && !isUnmetered()) {
                throw MeteredConnectionException()
            }
            mutatingModels.add(modelId)
            bumpGeneration(modelId)
            try {
                val targetDir = File(context.filesDir, "$MODEL_ROOT/${modelId}_v${spec.version}")
                // Invalidate any previous verification up front: files are
                // about to be overwritten in place, so a failed re-download
                // must not leave a trusted marker over a half-new install.
                File(targetDir, VERIFIED_MARKER).delete()
                val total = spec.files.sumOf { it.size }
                // Free-space gate: fail BEFORE the first byte instead of after
                // burning hundreds of MB of the user's data on a disk that
                // cannot hold the model anyway.
                val usable = context.filesDir.usableSpace
                val needed = total + MIN_FREE_SPACE_MARGIN_BYTES
                if (usable < needed) {
                    throw ModelManagerException(
                        "no_space",
                        "Not enough free storage: need ${needed / 1_000_000}MB, have ${usable / 1_000_000}MB",
                    )
                }
                var downloadedSoFar = 0L
                try {
                    spec.files.forEachIndexed { index, file ->
                        emitState(modelId, LocalAiModelState.Downloading(file.name, index + 1, spec.files.size, downloadedSoFar, total))
                        downloadFile(file, targetDir) { bytes ->
                            emitState(modelId, LocalAiModelState.Downloading(file.name, index + 1, spec.files.size, downloadedSoFar + bytes, total))
                        }
                        downloadedSoFar += file.size
                    }
                    emitState(modelId, LocalAiModelState.Verifying)
                    for (file in spec.files) {
                        val onDisk = File(targetDir, file.name)
                        if (!onDisk.isFile || onDisk.length() != file.size || sha256(onDisk) != file.sha256) {
                            onDisk.delete()
                            throw ModelManagerException("verify_failed", "SHA-256 mismatch for ${file.name}; deleted the bad file")
                        }
                    }
                    // Completion marker: only a fully verified install carries it,
                    // and modelDir refuses directories without it (see modelDir).
                    File(targetDir, VERIFIED_MARKER)
                        .writeText(VerifiedMarker.format(spec.version, appVersionCode()))
                    bumpGeneration(modelId)
                    cleanupOldVersions(modelId, keepVersion = spec.version)
                    // Still marked mutating here, so modelDir() would refuse: report
                    // the manifest size instead of resolving the directory.
                    emitState(modelId, LocalAiModelState.Installed(spec.version, total))
                } catch (cancelled: CancellationException) {
                    emitState(modelId, LocalAiModelState.NotInstalled)
                    throw cancelled
                } catch (error: Exception) {
                    emitState(modelId, LocalAiModelState.Failed(error.message ?: error.javaClass.simpleName))
                    throw error
                }
            } finally {
                mutatingModels.remove(modelId)
            }
        }
    }

    private val releaseListeners =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<() -> Unit>>()

    /** Engines register here so deleting [modelId] first releases their native resources. */
    fun addReleaseListener(modelId: String, release: () -> Unit) {
        releaseListeners.getOrPut(modelId) { java.util.concurrent.CopyOnWriteArrayList() }.add(release)
    }

    /**
     * Deletes one installed model and its partial downloads. Serialized with
     * downloads on the same mutex so a delete can never race an in-flight
     * install of the same model.
     */
    suspend fun deleteModel(modelId: String) {
        // A delete supersedes an in-flight download: cut its socket so the
        // download unwinds and frees the mutex instead of the delete queueing
        // behind gigabytes the user just asked to remove.
        cancelActiveDownload()
        downloadMutex.withLock {
            // Release native sessions/mappings of the model BEFORE its files
            // go: an engine holding an open (or mapped) file would otherwise
            // keep the storage, or read a half-deleted model.
            releaseListeners[modelId]?.toList()?.forEach { release -> runCatching { release() } }
            mutatingModels.add(modelId)
            bumpGeneration(modelId)
            try {
                withContext(Dispatchers.IO) {
                    val root = File(context.filesDir, MODEL_ROOT)
                    root.listFiles { f -> f.isDirectory && f.name.startsWith("${modelId}_v") }
                        ?.forEach { it.deleteRecursively() }
                    bumpGeneration(modelId)
                    emitState(modelId, LocalAiModelState.NotInstalled)
                }
            } finally {
                mutatingModels.remove(modelId)
            }
        }
    }

    /** Manifest hygiene: reject traversal filenames and non-HTTPS URLs before any byte moves. */
    private fun validateSpec(spec: ModelSpec) {
        for (file in spec.files) {
            if (file.name.isBlank() || File(file.name).name != file.name || file.name.startsWith(".")) {
                throw ModelManagerException("manifest_bad_name", "Unsafe file name in manifest: ${file.name}")
            }
            if (!file.url.startsWith("https://")) {
                throw ModelManagerException("manifest_bad_url", "Non-HTTPS URL in manifest for ${file.name}")
            }
            if (file.size <= 0) {
                throw ModelManagerException("manifest_bad_size", "Non-positive size in manifest for ${file.name}")
            }
        }
    }

    /** Recomputes all states from disk (app start / settings open). */
    fun refreshStates() {
        verifiedDirs.clear()
        _states.value = readAllStates()
    }

    private fun readAllStates(): Map<String, LocalAiModelState> {
        val map = LinkedHashMap<String, LocalAiModelState>()
        for (spec in loadSpecs().values) {
            if (spec.id in mutatingModels) {
                // Mid-download/delete the directory is deliberately
                // unresolvable; keep the live progress state instead of
                // flashing NotInstalled over it.
                map[spec.id] = _states.value[spec.id] ?: LocalAiModelState.NotInstalled
                continue
            }
            val version = modelDir(spec.id)?.name?.removePrefix("${spec.id}_v")?.toIntOrNull()
            map[spec.id] = if (version != null) {
                LocalAiModelState.Installed(version, installedSizeBytes(spec.id))
            } else {
                LocalAiModelState.NotInstalled
            }
        }
        return map
    }

    private fun emitState(modelId: String, state: LocalAiModelState) {
        _states.value = _states.value + (modelId to state)
    }

    private fun isUnmetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** Streams one file to disk, resuming a kept .part file with HTTP Range when possible. */
    private suspend fun downloadFile(
        file: ManifestFile,
        targetDir: File,
        onProgress: (Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        val finalFile = File(targetDir, file.name)
        if (finalFile.isFile && finalFile.length() == file.size) return@withContext
        val partFile = File(targetDir, "${file.name}.part")
        var existing = if (partFile.isFile) partFile.length() else 0L
        if (existing > file.size) {
            partFile.delete()
            existing = 0L
        }
        val request = Request.Builder().url(file.url).apply {
            if (existing > 0) header("Range", "bytes=$existing-")
        }.build()
        val call = okHttp.newCall(request)
        activeCall = call
        // A cancelled coroutine must actually cut the socket: ensureActive in
        // the copy loop only fires between 64KB chunks, and a stalled read
        // would otherwise hang the cancel until the server moves.
        currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
        call.execute().use { response ->
            if (existing > 0 && response.code == 200) {
                // Server ignored the Range header: restart the file cleanly.
                partFile.delete()
                existing = 0L
            } else if (existing > 0 && response.code == 206) {
                // Validate the server resumed where we asked: a mismatched
                // Content-Range would corrupt the file silently.
                val range = response.header("Content-Range")
                val rangeStart = range
                    ?.removePrefix("bytes")
                    ?.trim()
                    ?.substringBefore('-')
                    ?.toLongOrNull()
                if (rangeStart != existing) {
                    partFile.delete()
                    existing = 0L
                    throw ModelManagerException(
                        "range_mismatch",
                        "Bad Content-Range for ${file.name}: $range; restart the download",
                    )
                }
            }
            if (response.code !in 200..299 && response.code != 206) {
                throw ModelManagerException("http_${response.code}", "HTTP ${response.code} downloading ${file.name}")
            }
            val body = response.body ?: throw ModelManagerException("empty_body", "Empty body for ${file.name}")
            // Declared-size guard, checked before streaming and again per
            // chunk: a server sending more than the manifest size is cut off
            // immediately and the partial file deleted, never buffered to
            // disk until the final size check notices.
            if (DownloadSizeGuard.contentLengthExceeds(body.contentLength(), existing, file.size)) {
                partFile.delete()
                throw ModelManagerException(
                    "size_exceeded",
                    "${file.name}: Content-Length ${body.contentLength()} exceeds declared ${file.size}",
                )
            }
            var sizeExceeded = false
            body.byteStream().use { input ->
                java.io.FileOutputStream(partFile, /* append = */ existing > 0).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var written = existing
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (DownloadSizeGuard.exceeds(written, read.toLong(), file.size)) {
                            sizeExceeded = true
                            break
                        }
                        output.write(buffer, 0, read)
                        written += read
                        onProgress(written)
                    }
                }
            }
            if (sizeExceeded) {
                partFile.delete()
                throw ModelManagerException(
                    "size_exceeded",
                    "${file.name}: stream exceeded declared ${file.size} bytes; partial deleted",
                )
            }
        }
        if (partFile.length() != file.size) {
            throw ModelManagerException(
                "size_mismatch",
                "${file.name}: expected ${file.size} bytes, got ${partFile.length()} (kept for resume)",
            )
        }
        if (!partFile.renameTo(finalFile)) {
            throw ModelManagerException("rename_failed", "Could not finalize ${file.name}")
        }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    /** The in-flight download call, so cancellation can cut the socket. */
    @Volatile
    private var activeCall: okhttp3.Call? = null

    /** Cancels the in-flight download, if any; the coroutine unwinds as CancellationException. */
    fun cancelActiveDownload() {
        activeCall?.cancel()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Removes older version dirs of [modelId] once a new version verified cleanly. */
    private fun cleanupOldVersions(modelId: String, keepVersion: Int) {
        val root = File(context.filesDir, MODEL_ROOT)
        root.listFiles { f -> f.isDirectory && f.name.startsWith("${modelId}_v") }
            ?.filter { (it.name.removePrefix("${modelId}_v").toIntOrNull() ?: keepVersion) != keepVersion }
            ?.forEach { it.deleteRecursively() }
    }

    class ModelManagerException(val code: String, message: String) : Exception(message)

    /** Thrown when a Wi-Fi-preferred download is attempted on a metered connection. */
    class MeteredConnectionException : Exception("wifi_required")

    companion object {
        const val MODEL_MARIAN = "marian-enar"
        const val MODEL_TRANSLATEGEMMA = "translategemma-4b"
        private const val MODEL_ROOT = "local_ai"
        private const val ASSET_DIR = "local_ai"

        /** Written into an install dir only after every file's SHA-256 passed. */
        private const val VERIFIED_MARKER = ".verified"

        /** Extra headroom the free-space gate demands beyond the model size. */
        private const val MIN_FREE_SPACE_MARGIN_BYTES = 200L * 1_000_000L
    }
}

/**
 * Pure `.verified` marker logic, unit-tested without Android. The marker
 * records WHICH model version was verified and by WHICH app version:
 * `v1 model=<modelVersion> app=<versionCode>`. Legacy markers (a bare model
 * version, written by older builds) parse as [Parsed.legacy] and are never
 * trusted as-is: the files already on disk are re-hashed once locally and
 * the marker rewritten - migration never triggers a re-download. The same
 * one-time re-hash happens on the first load after an app update (marker app
 * version differs) or when the marker is missing/unparseable/mismatched.
 * Only the current manifest version's directory can be accepted at all.
 */
internal object VerifiedMarker {

    data class Parsed(val modelVersion: Int, val appVersionCode: Int?, val legacy: Boolean)

    enum class Decision { TRUST, REHASH, REJECT }

    private val FORMAT = Regex("""v1 model=(\d+) app=(\d+)""")

    fun format(modelVersion: Int, appVersionCode: Int): String =
        "v1 model=$modelVersion app=$appVersionCode"

    fun parse(text: String): Parsed? {
        val trimmed = text.trim()
        FORMAT.matchEntire(trimmed)?.let { match ->
            return Parsed(
                modelVersion = match.groupValues[1].toInt(),
                appVersionCode = match.groupValues[2].toInt(),
                legacy = false,
            )
        }
        trimmed.toIntOrNull()?.let { version ->
            return Parsed(modelVersion = version, appVersionCode = null, legacy = true)
        }
        return null
    }

    fun decide(
        markerText: String?,
        dirVersion: Int,
        specVersion: Int,
        appVersionCode: Int,
    ): Decision {
        if (dirVersion != specVersion) return Decision.REJECT
        val parsed = markerText?.let { parse(it) } ?: return Decision.REHASH
        if (parsed.legacy) return Decision.REHASH
        if (parsed.modelVersion != specVersion) return Decision.REHASH
        if (parsed.appVersionCode != appVersionCode) return Decision.REHASH
        return Decision.TRUST
    }
}

/**
 * Pure declared-size guard for model downloads, unit-tested: streaming stops
 * the moment the bytes on disk would pass the manifest-declared size.
 */
internal object DownloadSizeGuard {

    /** True when writing [incoming] more bytes on top of [written] passes [limit]. */
    fun exceeds(written: Long, incoming: Long, limit: Long): Boolean =
        written < 0 || incoming < 0 || written > limit || incoming > limit - written

    /** True when a declared Content-Length already proves the stream is oversized. */
    fun contentLengthExceeds(contentLength: Long, alreadyHave: Long, limit: Long): Boolean =
        contentLength >= 0 && exceeds(alreadyHave, contentLength, limit)
}
