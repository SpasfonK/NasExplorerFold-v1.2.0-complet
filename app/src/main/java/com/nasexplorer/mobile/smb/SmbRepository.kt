package com.nasexplorer.mobile.smb

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.nasexplorer.mobile.data.MediaTypeHelper
import com.nasexplorer.mobile.data.NasEntry
import com.nasexplorer.mobile.data.NasServer
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

data class UploadBatchResult(
    val uploadedCount: Int,
    val failedFiles: List<String>,
    val cancelled: Boolean,
    val usedTurboEngine: Boolean
)

object SmbRepository {

    private val contextCache = ConcurrentHashMap<String, CIFSContext>()
    private val directoryCache = ConcurrentHashMap<String, List<NasEntry>>()

    private fun buildOptimizedProps(): Properties {
        return Properties().apply {
            // Compatibilité maximale : SMB1 (anciens NAS LaCie / WD) jusqu'à SMB3.1.1
            setProperty("jcifs.smb.client.minVersion", "SMB1")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.enableSMB2", "true")
            setProperty("jcifs.smb.client.ipcSigningEnforced", "false")
            setProperty("jcifs.smb.client.signingPreferred", "false")
            setProperty("jcifs.smb.client.disablePlainTextPasswords", "false")

            // Buffers maximaux jcifs-ng (64 Ko) + batching pour réduire les allers-retours Wi-Fi
            setProperty("jcifs.smb.client.snd_buf_size", "65535")
            setProperty("jcifs.smb.client.rcv_buf_size", "65535")
            setProperty("jcifs.smb.client.transaction_buf_size", "65535")
            setProperty("jcifs.smb.client.useBatching", "true")

            // Anti-coupure vidéo : évite la déconnexion SMB à 15-35 s quand VLC/Nova met en tampon
            setProperty("jcifs.smb.client.connTimeout", "8000")
            setProperty("jcifs.smb.client.responseTimeout", "45000")
            setProperty("jcifs.smb.client.soTimeout", "600000")
            setProperty("jcifs.smb.client.sessionTimeout", "600000")

            // Évite les délais de broadcast NetBIOS inutiles lors des accès par IP
            setProperty("jcifs.netbios.cachePolicy", "600")
            setProperty("jcifs.resolveOrder", "DNS")
        }
    }

    fun buildContext(server: NasServer): CIFSContext {
        val cacheKey = "${server.host}|${server.domain}|${server.username}|${server.password}"
        contextCache[cacheKey]?.let { return it }

        val base = BaseContext(PropertyConfiguration(buildOptimizedProps()))
        val ctx = if (server.username.isBlank()) {
            base.withGuestCrendentials()
        } else {
            base.withCredentials(
                NtlmPasswordAuthenticator(
                    server.domain.ifBlank { null },
                    server.username,
                    server.password
                )
            )
        }
        contextCache[cacheKey] = ctx
        return ctx
    }

    private fun buildAnonymousContext(): CIFSContext {
        return BaseContext(PropertyConfiguration(buildOptimizedProps())).withAnonymousCredentials()
    }

    fun clearDirectoryCache(smbUrl: String? = null) {
        if (smbUrl == null) {
            directoryCache.clear()
        } else {
            directoryCache.remove(smbUrl)
        }
    }

    fun clearContextCache() {
        contextCache.clear()
        SmbjTurboEngine.clearCache()
    }

    fun rootUrlFor(host: String): String {
        val clean = host.trim().removePrefix("smb://").trimEnd('/')
        return "smb://$clean/"
    }

    fun openSmbFile(server: NasServer, smbUrl: String): SmbFile {
        val ctx = buildContext(server)
        return SmbFile(smbUrl, ctx)
    }

    suspend fun listDirectory(
        server: NasServer,
        smbUrl: String,
        forceRefresh: Boolean = false,
        showHidden: Boolean = false
    ): List<NasEntry> = withContext(Dispatchers.IO) {
        val normalized = if (smbUrl.endsWith("/")) smbUrl else "$smbUrl/"
        if (!forceRefresh) {
            directoryCache[normalized]?.let { cached ->
                return@withContext filterHidden(cached, showHidden)
            }
        }

        val dir = try {
            openSmbFile(server, normalized)
        } catch (e: Exception) {
            if (server.username.isBlank()) {
                SmbFile(normalized, buildAnonymousContext())
            } else {
                throw e
            }
        }

        val children = try {
            dir.listFiles()?.toList().orEmpty()
        } catch (e: Exception) {
            if (server.username.isBlank()) {
                SmbFile(normalized, buildAnonymousContext()).listFiles()?.toList().orEmpty()
            } else {
                throw e
            }
        }

        val parsed = children.mapNotNull { child ->
            runCatching {
                val rawName = child.name.orEmpty().trimEnd('/')
                if (rawName.isBlank() || rawName == "." || rawName == "..") return@mapNotNull null
                if (rawName.endsWith("$")) return@mapNotNull null
                val isDir = runCatching { child.isDirectory }.getOrDefault(child.name.orEmpty().endsWith("/"))
                val url = child.canonicalPath.let { p ->
                    if (isDir && !p.endsWith("/")) "$p/" else p
                }
                val size = if (isDir) 0L else runCatching { child.length() }.getOrDefault(0L)
                val mod = runCatching { child.lastModified() }.getOrDefault(0L)
                NasEntry(
                    name = rawName,
                    smbUrl = url,
                    isDirectory = isDir,
                    sizeBytes = size,
                    lastModified = mod,
                    category = MediaTypeHelper.categoryOf(rawName, isDir),
                    extension = if (isDir) "" else MediaTypeHelper.extensionOf(rawName)
                )
            }.getOrNull()
        }

        directoryCache[normalized] = parsed
        filterHidden(parsed, showHidden)
    }

    suspend fun createFolder(
        server: NasServer,
        parentDirUrl: String,
        folderName: String
    ) = withContext(Dispatchers.IO) {
        val normalized = if (parentDirUrl.endsWith("/")) parentDirUrl else "$parentDirUrl/"
        val cleanName = sanitizeSmbName(folderName).trim('.')
        if (cleanName.isBlank()) error("Nom de dossier invalide")

        val parentDir = openSmbFile(server, normalized)
        val newDir = SmbFile(parentDir, "$cleanName/")
        if (newDir.exists()) error("Un dossier nommé \"$cleanName\" existe déjà")
        newDir.mkdir()
        directoryCache.remove(normalized)
    }

    /**
     * Copie un ou plusieurs fichiers du téléphone vers le NAS :
     * 1. Tente SMBJ Turbo (SMB2/3 multi-crédits 1 Mo -> 3x à 8x plus rapide)
     * 2. Bascule automatiquement sur jcifs-ng optimisé (buffer 256 Ko) si NAS SMBv1 uniquement
     */
    suspend fun uploadUrisToDirectory(
        context: Context,
        server: NasServer,
        targetDirUrl: String,
        uris: List<Uri>,
        overwriteExisting: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (index: Int, total: Int, fileName: String, progress: Float, speedMbSec: Double, engineTag: String) -> Unit
    ): UploadBatchResult = withContext(Dispatchers.IO) {
        val normalized = if (targetDirUrl.endsWith("/")) targetDirUrl else "$targetDirUrl/"
        var uploaded = 0
        val failed = mutableListOf<String>()
        var cancelled = false
        var usedTurbo = false

        uris.forEachIndexed { idx, uri ->
            if (isCancelled()) {
                cancelled = true
                return@forEachIndexed
            }
            val (rawName, sizeBytes) = resolveUriMeta(context, uri, idx + 1)
            val safeName = sanitizeSmbName(rawName)
            val startMs = SystemClock.elapsedRealtime()
            onProgress(idx + 1, uris.size, safeName, 0f, 0.0, "")

            try {
                // 1. Tentative moteur SMB2/3 Turbo (SMBJ 1 Mo)
                var handledByTurbo = false
                if (!SmbjTurboEngine.isSmb1Only(server.host)) {
                    val turboInput = context.contentResolver.openInputStream(uri)
                        ?: error("Lecture du fichier impossible sur le téléphone")
                    handledByTurbo = turboInput.use { input ->
                        SmbjTurboEngine.uploadStream(
                            server = server,
                            targetDirUrl = normalized,
                            safeName = safeName,
                            input = input,
                            totalBytes = sizeBytes,
                            overwriteExisting = overwriteExisting,
                            isCancelled = isCancelled,
                            onProgress = { copied, pct ->
                                val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
                                val speedMb = (copied / (1024.0 * 1024.0)) / elapsedSec
                                onProgress(idx + 1, uris.size, safeName, pct, speedMb, "SMB2/3")
                            }
                        )
                    }
                }

                if (handledByTurbo) {
                    usedTurbo = true
                    if (isCancelled()) {
                        cancelled = true
                    } else {
                        uploaded++
                    }
                    return@forEachIndexed
                }

                // 2. Repli automatique jcifs-ng optimisé (NAS SMBv1 LaCie / WD)
                val parentDir = openSmbFile(server, normalized)
                val destFile = resolveDestinationFile(parentDir, safeName, overwriteExisting)
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Lecture du fichier impossible sur le téléphone")

                var aborted = false
                inputStream.use { input ->
                    BufferedOutputStream(destFile.outputStream, 256 * 1024).use { out ->
                        val buffer = ByteArray(256 * 1024)
                        var copied = 0L
                        var lastEmit = 0L
                        while (true) {
                            if (isCancelled()) {
                                aborted = true
                                break
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            copied += read
                            if (copied - lastEmit >= 256 * 1024) {
                                lastEmit = copied
                                val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
                                val speedMb = (copied / (1024.0 * 1024.0)) / elapsedSec
                                val pct = if (sizeBytes > 0) (copied.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f) else 0f
                                onProgress(idx + 1, uris.size, safeName, pct, speedMb, "SMBv1")
                            }
                        }
                        out.flush()
                    }
                }

                if (aborted) {
                    cancelled = true
                    runCatching { destFile.delete() }
                } else {
                    val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
                    val finalSpeed = if (sizeBytes > 0) (sizeBytes / (1024.0 * 1024.0)) / elapsedSec else 0.0
                    onProgress(idx + 1, uris.size, safeName, 1f, finalSpeed, "SMBv1")
                    uploaded++
                }
            } catch (e: Exception) {
                val reason = e.message?.take(60).orEmpty()
                failed.add(if (reason.isNotBlank()) "$safeName ($reason)" else safeName)
            }
        }

        directoryCache.remove(normalized)
        UploadBatchResult(uploaded, failed, cancelled, usedTurbo)
    }

    private fun resolveDestinationFile(
        parentDir: SmbFile,
        safeName: String,
        overwriteExisting: Boolean
    ): SmbFile {
        val initial = SmbFile(parentDir, safeName)
        if (overwriteExisting) return initial
        val alreadyExists = runCatching { initial.exists() }.getOrDefault(false)
        if (!alreadyExists) return initial

        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot > 0) safeName.substring(dot) else ""

        for (i in 1..999) {
            val candidate = SmbFile(parentDir, "$stem ($i)$ext")
            val exists = runCatching { candidate.exists() }.getOrDefault(false)
            if (!exists) return candidate
        }
        return SmbFile(parentDir, "${stem}_${System.currentTimeMillis()}$ext")
    }

    private fun resolveUriMeta(context: Context, uri: Uri, index: Int): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        val fallbackName = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() }
            ?: "fichier_${System.currentTimeMillis()}_$index"
        return (name?.takeIf { it.isNotBlank() } ?: fallbackName) to size
    }

    private fun sanitizeSmbName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|#]"), "_")
            .replace(Regex("\\s+"), " ")
        return cleaned.ifBlank { "fichier_${System.currentTimeMillis()}" }
    }

    private fun filterHidden(list: List<NasEntry>, showHidden: Boolean): List<NasEntry> {
        if (showHidden) return list
        return list.filterNot {
            it.name.startsWith(".") ||
                it.name.startsWith("._") ||
                it.name.equals("Thumbs.db", ignoreCase = true) ||
                it.name.equals("@eaDir", ignoreCase = true) ||
                it.name.equals("#recycle", ignoreCase = true)
        }
    }

    suspend fun downloadToPublicDownloads(
        context: Context,
        server: NasServer,
        entry: NasEntry,
        onProgress: (progress: Float, speedMbSec: Double, engineTag: String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val total = entry.sizeBytes.takeIf { it > 0 }
            ?: SmbjTurboEngine.getFileLength(server, entry.smbUrl)
            ?: runCatching { openSmbFile(server, entry.smbUrl).length() }.getOrDefault(0L)
        val mime = MediaTypeHelper.mimeTypeFor(entry.name)
        val startMs = SystemClock.elapsedRealtime()

        var outputStream: OutputStream? = null
        var destinationLabel = "Téléchargements/NasExplorer/${entry.name}"

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, entry.name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NasExplorer")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("Impossible de créer le fichier dans Téléchargements")
                outputStream = resolver.openOutputStream(uri)
                    ?: error("Flux de sortie indisponible")

                val handled = if (!SmbjTurboEngine.isSmb1Only(server.host)) {
                    SmbjTurboEngine.downloadStream(server, entry.smbUrl, outputStream, total) { copied, pct ->
                        val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
                        onProgress(pct, (copied / (1024.0 * 1024.0)) / elapsedSec, "SMB2/3")
                    }
                } else false

                if (!handled) {
                    openSmbFile(server, entry.smbUrl).inputStream.use { input ->
                        copyWithProgress(input, outputStream, total, startMs, "SMBv1", onProgress)
                    }
                }
                outputStream.flush()
                outputStream.close()
                outputStream = null

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "NasExplorer"
                )
                dir.mkdirs()
                val outFile = File(dir, entry.name)
                destinationLabel = outFile.absolutePath
                FileOutputStream(outFile).use { out ->
                    val handled = if (!SmbjTurboEngine.isSmb1Only(server.host)) {
                        SmbjTurboEngine.downloadStream(server, entry.smbUrl, out, total) { copied, pct ->
                            val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
                            onProgress(pct, (copied / (1024.0 * 1024.0)) / elapsedSec, "SMB2/3")
                        }
                    } else false

                    if (!handled) {
                        openSmbFile(server, entry.smbUrl).inputStream.use { input ->
                            copyWithProgress(input, out, total, startMs, "SMBv1", onProgress)
                        }
                    }
                }
            }
            destinationLabel
        } finally {
            runCatching { outputStream?.close() }
        }
    }

    suspend fun downloadToTempCache(
        context: Context,
        server: NasServer,
        entry: NasEntry,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "docs").apply { mkdirs() }
        val safeName = entry.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val outFile = File(dir, safeName)
        val total = entry.sizeBytes.takeIf { it > 0 } ?: 0L
        val startMs = SystemClock.elapsedRealtime()
        FileOutputStream(outFile).use { out ->
            val handled = if (!SmbjTurboEngine.isSmb1Only(server.host)) {
                SmbjTurboEngine.downloadStream(server, entry.smbUrl, out, total) { _, pct ->
                    onProgress(pct)
                }
            } else false

            if (!handled) {
                val smbFile = openSmbFile(server, entry.smbUrl)
                val len = total.takeIf { it > 0 } ?: runCatching { smbFile.length() }.getOrDefault(0L)
                smbFile.inputStream.use { input ->
                    copyWithProgress(input, out, len, startMs, "SMBv1") { pct, _, _ -> onProgress(pct) }
                }
            }
        }
        outFile
    }

    private fun copyWithProgress(
        input: java.io.InputStream,
        output: OutputStream,
        totalBytes: Long,
        startMs: Long,
        engineTag: String,
        onProgress: (Float, Double, String) -> Unit
    ) {
        val buffer = ByteArray(256 * 1024)
        var copied = 0L
        var lastEmit = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
            copied += read
            if (totalBytes > 0 && copied - lastEmit >= 256 * 1024) {
                lastEmit = copied
                val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
                val speed = (copied / (1024.0 * 1024.0)) / elapsedSec
                onProgress((copied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f), speed, engineTag)
            }
        }
        val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(100L)) / 1000.0
        val speed = (copied / (1024.0 * 1024.0)) / elapsedSec
        onProgress(1f, speed, engineTag)
    }
}
