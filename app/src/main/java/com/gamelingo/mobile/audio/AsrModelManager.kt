package com.gamelingo.mobile.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.gamelingo.mobile.core.audio.AsrFileChecks
import com.gamelingo.mobile.core.audio.AsrModelSpec
import com.gamelingo.mobile.translate.local.DownloadSizeGuard
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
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
import okhttp3.OkHttpClient
import okhttp3.Request

sealed interface AsrModelState {
    data object NotInstalled : AsrModelState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : AsrModelState
    data object Verifying : AsrModelState
    data class Installed(val sizeBytes: Long) : AsrModelState
    data class Failed(val reason: String) : AsrModelState
}

/**
 * The user-controlled speech model: downloaded only when the user asks,
 * Wi-Fi only by default, resumable, size + MD5 + SHA-256 checked before it is
 * unpacked, installed atomically into private storage and removable.
 *
 * Coordination: downloads/deletes/installs share a generation counter plus a
 * short install lock. [delete] is synchronous (its caller is not), so it
 * bumps the generation and cancels the in-flight call; the download loop
 * notices the generation move (or the cancelled socket) and unwinds without
 * resurrecting files or overwriting the delete's state. The final rename
 * and the delete's file removal are mutually exclusive under the lock, and
 * the rename re-checks the generation inside it.
 *
 * The `.verified` marker records model id, archive SHA-256, a digest of the
 * unpacked tree, and the app version that verified it. On the first load
 * after an app update the tree is re-hashed locally once and compared -
 * never re-downloaded. A legacy marker migrates the same way after a
 * structural check (the archive itself is gone by then, so trust-on-first-
 * use over the unpacked tree is the strongest check available).
 */
@Singleton
class AsrModelManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttp: OkHttpClient,
) {
    val spec: AsrModelSpec = AsrModelSpec.SMALL_EN_US

    private val root get() = File(context.filesDir, "asr")
    private val installDir get() = File(root, spec.id)
    private val partFile get() = File(root, "${spec.id}.zip.part")
    private val mutex = Mutex()

    /** Guards only the rename-vs-delete critical section, never held over IO waits. */
    private val installLock = Any()

    private val generationCounter = AtomicLong(0)

    /** Bumped on delete and on completed install; stale work checks it. */
    fun generation(): Long = generationCounter.get()

    @Volatile
    private var activeCall: okhttp3.Call? = null

    private val _state = MutableStateFlow<AsrModelState>(AsrModelState.NotInstalled)
    val state: StateFlow<AsrModelState> = _state.asStateFlow()

    /**
     * The unpacked model folder when a verified install exists. A marker
     * from an older app version (or a legacy marker) triggers one local
     * tree re-hash/migration here; a mismatch reports not installed instead
     * of loading unverified files.
     */
    fun modelDir(): File? {
        val startGeneration = generation()
        val model = File(installDir, spec.rootFolder)
        if (!model.isDirectory) return null
        val marker = File(installDir, VERIFIED)
        if (!marker.isFile) return null
        val markerText = runCatching { marker.readText() }.getOrNull() ?: return null
        return when (
            AsrVerifiedMarker.decide(markerText, spec.id, spec.sha256, appVersionCode())
        ) {
            AsrVerifiedMarker.Decision.TRUST -> model
            AsrVerifiedMarker.Decision.REHASH_TREE -> {
                val parsed = AsrVerifiedMarker.parse(markerText) ?: return null
                if (treeDigest(installDir) != parsed.treeDigest) {
                    null
                } else {
                    writeMarker(installDir, parsed.treeDigest)
                    model
                }
            }
            AsrVerifiedMarker.Decision.MIGRATE_LEGACY -> {
                if (!structurallyPlausible(model)) {
                    null
                } else {
                    writeMarker(installDir, treeDigest(installDir))
                    model
                }
            }
            AsrVerifiedMarker.Decision.REJECT -> null
        }?.takeIf { generation() == startGeneration }
    }

    /** Legacy migration sanity: real files, roughly the expected unpacked size. */
    private fun structurallyPlausible(model: File): Boolean {
        val files = model.walkTopDown().filter { it.isFile }.toList()
        if (files.isEmpty()) return false
        val total = files.sumOf { it.length() }
        return total in (spec.unpackedBytesApprox / 2)..(spec.unpackedBytesApprox * 2)
    }

    private fun writeMarker(dir: File, treeDigest: String) {
        runCatching {
            File(dir, VERIFIED).writeText(
                AsrVerifiedMarker.format(spec.id, spec.sha256, treeDigest, appVersionCode()),
            )
        }
    }

    /**
     * SHA-256 over the unpacked tree (relative path, size, per-file hash),
     * excluding the marker itself. Deterministic across runs and devices.
     */
    private fun treeDigest(dir: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val files = dir.walkTopDown()
            .filter { it.isFile && it.name != VERIFIED }
            .sortedBy { it.relativeTo(dir).path }
        for (file in files) {
            digest.update(file.relativeTo(dir).path.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(file.length().toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Volatile
    private var cachedAppVersionCode: Int? = null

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

    fun refresh() {
        _state.value = modelDir()?.let {
            AsrModelState.Installed(it.walkTopDown().filter { f -> f.isFile }.sumOf { f -> f.length() })
        } ?: AsrModelState.NotInstalled
    }

    private fun isUnmetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /** Throws nothing: failures land in [state] as [AsrModelState.Failed]. */
    suspend fun download(wifiOnly: Boolean): Unit = mutex.withLock {
        if (modelDir() != null) { refresh(); return@withLock }
        if (wifiOnly && !isUnmetered()) {
            _state.value = AsrModelState.Failed("wifi_required"); return@withLock
        }
        val startGeneration = generation()
        try {
            withContext(Dispatchers.IO) {
                root.mkdirs()
                fetch(startGeneration)
                checkGeneration(startGeneration)
                _state.value = AsrModelState.Verifying
                if (!AsrFileChecks.matches(partFile, spec)) {
                    partFile.delete()
                    _state.value = AsrModelState.Failed("verification_failed"); return@withContext
                }
                val staging = File(root, "${spec.id}.staging").also { it.deleteRecursively() }
                partFile.inputStream().use { AsrFileChecks.unzipSafely(it, staging, spec.unpackedBytesApprox * 2) }
                writeMarker(staging, treeDigest(staging))
                synchronized(installLock) {
                    // A delete that landed during fetch/unzip wins: never
                    // rename an install back into existence behind it.
                    checkGeneration(startGeneration)
                    installDir.deleteRecursively()
                    check(staging.renameTo(installDir)) { "install rename failed" }
                }
                generationCounter.incrementAndGet()
                partFile.delete()
                refresh()
            }
        } catch (e: CancellationException) {
            // Superseded by delete (generation moved): delete owns the state.
            if (generation() == startGeneration) throw e
            cleanupSuperseded()
        } catch (e: Exception) {
            if (generation() != startGeneration) {
                cleanupSuperseded()
            } else {
                _state.value = AsrModelState.Failed(
                    e.message?.takeIf { it.matches(Regex("[a-z0-9_]+")) }
                        ?: e.javaClass.simpleName,
                )
            }
        }
    }

    /**
     * Removes partial/staging files a superseded download may have recreated
     * after delete's own sweep. Safe under the download mutex: no newer
     * download can be writing yet.
     */
    private fun cleanupSuperseded() {
        synchronized(installLock) {
            partFile.delete()
            File(root, "${spec.id}.staging").deleteRecursively()
        }
    }

    private fun checkGeneration(expected: Long) {
        if (generation() != expected) throw CancellationException("superseded by delete")
    }

    private suspend fun fetch(startGeneration: Long) {
        var have = if (partFile.isFile) partFile.length() else 0L
        if (have > spec.sizeBytes) { partFile.delete(); have = 0L }
        if (have == spec.sizeBytes) return
        val req = Request.Builder().url(spec.url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        val call = okHttp.newCall(req)
        activeCall = call
        currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { resp ->
                check(resp.code == 200 || resp.code == 206) { "http_${resp.code}" }
                if (resp.code == 200 && have > 0) { partFile.delete(); have = 0L }
                if (resp.code == 206 && have > 0) {
                    val rangeStart = resp.header("Content-Range")
                        ?.removePrefix("bytes")?.trim()?.substringBefore('-')?.toLongOrNull()
                    if (rangeStart != have) {
                        partFile.delete()
                        error("range_mismatch")
                    }
                }
                val body = checkNotNull(resp.body)
                // Declared-size guard before and during streaming: an
                // oversized stream is cut immediately, partial deleted.
                if (DownloadSizeGuard.contentLengthExceeds(body.contentLength(), have, spec.sizeBytes)) {
                    partFile.delete()
                    error("size_exceeded")
                }
                var sizeExceeded = false
                java.io.FileOutputStream(partFile, have > 0).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var done = have
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            checkGeneration(startGeneration)
                            val n = input.read(buf); if (n < 0) break
                            if (DownloadSizeGuard.exceeds(done, n.toLong(), spec.sizeBytes)) {
                                sizeExceeded = true
                                break
                            }
                            out.write(buf, 0, n); done += n
                            _state.value = AsrModelState.Downloading(done, spec.sizeBytes)
                        }
                    }
                }
                if (sizeExceeded) {
                    partFile.delete()
                    error("size_exceeded")
                }
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    /**
     * Deletes the model and any partial download. Synchronous for its
     * caller, but coordinated: bumps the generation and cancels the
     * in-flight call so a running download unwinds instead of racing the
     * deletion, and removes files under the same lock the install rename
     * uses.
     */
    fun delete() {
        generationCounter.incrementAndGet()
        activeCall?.cancel()
        synchronized(installLock) {
            root.listFiles()?.filter { it.name.startsWith(spec.id) }?.forEach { it.deleteRecursively() }
        }
        _state.value = AsrModelState.NotInstalled
    }

    private companion object { const val VERIFIED = ".verified" }
}

/**
 * Pure ASR `.verified` marker logic, unit-tested without Android:
 * `v1 model=<id> sha256=<archiveSha> tree=<treeDigest> app=<versionCode>`.
 * The legacy marker text migrates after a structural check; a marker for a
 * different model/archive is rejected; an app-version change re-hashes the
 * unpacked tree locally once instead of re-downloading.
 */
internal object AsrVerifiedMarker {

    const val LEGACY_TEXT = "md5+sha256 ok"

    data class Parsed(
        val modelId: String,
        val archiveSha256: String,
        val treeDigest: String,
        val appVersionCode: Int,
    )

    enum class Decision { TRUST, REHASH_TREE, MIGRATE_LEGACY, REJECT }

    private val FORMAT = Regex("""v1 model=(\S+) sha256=([0-9a-f]{64}) tree=([0-9a-f]{64}) app=(\d+)""")

    fun format(modelId: String, archiveSha256: String, treeDigest: String, appVersionCode: Int): String =
        "v1 model=$modelId sha256=$archiveSha256 tree=$treeDigest app=$appVersionCode"

    fun parse(text: String): Parsed? =
        FORMAT.matchEntire(text.trim())?.let { match ->
            Parsed(
                modelId = match.groupValues[1],
                archiveSha256 = match.groupValues[2],
                treeDigest = match.groupValues[3],
                appVersionCode = match.groupValues[4].toInt(),
            )
        }

    fun decide(
        markerText: String,
        specId: String,
        specSha256: String,
        appVersionCode: Int,
    ): Decision {
        if (markerText.trim() == LEGACY_TEXT) return Decision.MIGRATE_LEGACY
        val parsed = parse(markerText) ?: return Decision.REJECT
        if (parsed.modelId != specId) return Decision.REJECT
        if (!parsed.archiveSha256.equals(specSha256, ignoreCase = true)) return Decision.REJECT
        if (parsed.appVersionCode != appVersionCode) return Decision.REHASH_TREE
        return Decision.TRUST
    }
}
