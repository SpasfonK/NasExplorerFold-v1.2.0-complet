package com.nasexplorer.mobile.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.nasexplorer.mobile.data.NasServer
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ParsedSmbTarget(
    val host: String,
    val shareName: String,
    val relativePath: String
)

/**
 * Moteur haut débit SMBv2 / SMBv3 basé sur SMBJ (multi-crédits jusqu'à 1 Mo par requête).
 * Contourne la limitation 64 Ko de jcifs-ng sur les NAS modernes tout en basculant
 * automatiquement sur jcifs-ng si le NAS ne parle que SMBv1 (ex. vieux LaCie / WD).
 */
object SmbjTurboEngine {

    private const val CHUNK_SIZE = 1024 * 1024 // 1 Mo par paquet SMB2/3 multi-crédits

    private val config: SmbConfig = SmbConfig.builder()
        .withMultiProtocolNegotiate(true)
        .withBufferSize(CHUNK_SIZE)
        .withReadBufferSize(CHUNK_SIZE)
        .withWriteBufferSize(CHUNK_SIZE)
        .withTimeout(60L, TimeUnit.SECONDS)
        .withSoTimeout(0L, TimeUnit.SECONDS) // Jamais de déconnexion sur pause vidéo
        .build()

    private val client = SMBClient(config)

    // Hôtes détectés comme SMBv1 uniquement : évite de retenter SMB2 à chaque fichier
    private val smb1OnlyHosts = ConcurrentHashMap.newKeySet<String>()

    private data class PooledSession(
        val connection: Connection,
        val session: Session,
        val shares: ConcurrentHashMap<String, DiskShare> = ConcurrentHashMap()
    ) {
        fun isAlive(): Boolean {
            return runCatching { connection.isConnected }.getOrDefault(false)
        }
    }

    private val sessionPool = ConcurrentHashMap<String, PooledSession>()
    private val poolLock = Any()

    fun isSmb1Only(host: String): Boolean = smb1OnlyHosts.contains(host.lowercase())

    fun clearCache() {
        smb1OnlyHosts.clear()
        synchronized(poolLock) {
            sessionPool.values.forEach { ps ->
                ps.shares.values.forEach { runCatching { it.close() } }
                runCatching { ps.session.close() }
                runCatching { ps.connection.close() }
            }
            sessionPool.clear()
        }
    }

    fun parseUrl(smbUrl: String): ParsedSmbTarget? {
        val clean = smbUrl.removePrefix("smb://").trimStart('/')
        val parts = clean.split("/").filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val host = parts[0]
        val share = parts[1]
        val rel = if (parts.size > 2) parts.drop(2).joinToString("\\") else ""
        return ParsedSmbTarget(host = host, shareName = share, relativePath = rel)
    }

    private fun getOrConnectShare(server: NasServer, shareName: String): DiskShare? {
        val hostKey = server.host.lowercase()
        if (smb1OnlyHosts.contains(hostKey)) return null

        val key = "${server.host}|${server.domain}|${server.username}|${server.password}"

        // 1. Chemin rapide : session et partage déjà ouverts
        sessionPool[key]?.let { existing ->
            if (existing.isAlive()) {
                existing.shares[shareName]?.let { sh ->
                    if (runCatching { sh.isConnected }.getOrDefault(false)) {
                        return sh
                    }
                    existing.shares.remove(shareName)
                }
            } else {
                invalidateKey(key)
            }
        }

        // 2. Connexion SMB2/3 (une seule négociation par serveur)
        return synchronized(poolLock) {
            if (smb1OnlyHosts.contains(hostKey)) return@synchronized null
            try {
                val ps = sessionPool[key]?.takeIf { it.isAlive() } ?: run {
                    val conn = client.connect(server.host)
                    val sess = authenticateSession(conn, server)
                    val created = PooledSession(conn, sess)
                    sessionPool[key] = created
                    created
                }
                val share = ps.shares[shareName]?.takeIf { runCatching { it.isConnected }.getOrDefault(false) }
                    ?: run {
                        val connected = ps.session.connectShare(shareName) as? DiskShare
                            ?: error("Le partage $shareName n'est pas un DiskShare")
                        ps.shares[shareName] = connected
                        connected
                    }
                share
            } catch (e: Exception) {
                invalidateKey(key)
                val msg = (e.message.orEmpty() + " " + e.cause?.message.orEmpty()).lowercase()
                if (msg.contains("smb1") ||
                    msg.contains("dialect") ||
                    msg.contains("negotiate") ||
                    msg.contains("eof") ||
                    msg.contains("reset") ||
                    msg.contains("unsupported")
                ) {
                    smb1OnlyHosts.add(hostKey)
                }
                null
            }
        }
    }

    private fun authenticateSession(conn: Connection, server: NasServer): Session {
        if (server.username.isNotBlank()) {
            val auth = AuthenticationContext(
                server.username,
                server.password.toCharArray(),
                server.domain.ifBlank { null }
            )
            return conn.authenticate(auth)
        }
        return try {
            conn.authenticate(AuthenticationContext.guest())
        } catch (_: Exception) {
            conn.authenticate(AuthenticationContext.anonymous())
        }
    }

    private fun invalidateKey(key: String) {
        synchronized(poolLock) {
            sessionPool.remove(key)?.let { ps ->
                ps.shares.values.forEach { runCatching { it.close() } }
                runCatching { ps.session.close() }
                runCatching { ps.connection.close() }
            }
        }
    }

    fun getFileLength(server: NasServer, smbUrl: String): Long? {
        val target = parseUrl(smbUrl) ?: return null
        if (target.relativePath.isBlank()) return null
        val share = getOrConnectShare(server, target.shareName) ?: return null
        return runCatching {
            share.getFileInformation(target.relativePath).standardInformation.endOfFile
        }.getOrNull()
    }

    /**
     * Lecture haut débit SMB2/3 (paquets jusqu'à 512 Ko) directement à partir de startOffset.
     * Retourne true si SMBJ a pris en charge la lecture, false si repli SMBv1 nécessaire.
     */
    fun streamRange(
        server: NasServer,
        smbUrl: String,
        startOffset: Long,
        length: Long,
        isAborted: () -> Boolean,
        onChunk: (ByteArray) -> Boolean
    ): Boolean {
        val target = parseUrl(smbUrl) ?: return false
        if (target.relativePath.isBlank()) return false
        val share = getOrConnectShare(server, target.shareName) ?: return false

        var pushedAny = false
        val remoteFile = try {
            share.openFile(
                target.relativePath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
        } catch (_: Exception) {
            return false
        }

        try {
            val readBuf = ByteArray(512 * 1024)
            var currentOffset = startOffset
            var remaining = length
            while (remaining > 0L && !isAborted()) {
                val toRead = minOf(readBuf.size.toLong(), remaining).toInt()
                val n = remoteFile.read(readBuf, currentOffset, 0, toRead)
                if (n <= 0) break
                pushedAny = true
                val copy = readBuf.copyOf(n)
                if (!onChunk(copy)) break
                currentOffset += n
                remaining -= n
            }
            return true
        } catch (_: Exception) {
            // Si on a déjà envoyé des octets au lecteur HTTP, on ne bascule jamais sur un second flux
            return pushedAny
        } finally {
            runCatching { remoteFile.close() }
        }
    }

    /**
     * Téléchargement NAS -> Téléphone en SMB2/3 multi-crédits (blocs 512 Ko).
     */
    fun downloadStream(
        server: NasServer,
        smbUrl: String,
        output: OutputStream,
        totalBytes: Long,
        onProgress: (copiedBytes: Long, pct: Float) -> Unit
    ): Boolean {
        val target = parseUrl(smbUrl) ?: return false
        if (target.relativePath.isBlank()) return false
        val share = getOrConnectShare(server, target.shareName) ?: return false

        val remoteFile = try {
            share.openFile(
                target.relativePath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
        } catch (_: Exception) {
            return false
        }

        var started = false
        try {
            val effectiveTotal = totalBytes.takeIf { it > 0L }
                ?: runCatching { remoteFile.fileInformation.standardInformation.endOfFile }.getOrDefault(0L)
            val buf = ByteArray(512 * 1024)
            var offset = 0L
            var lastEmit = 0L
            while (true) {
                val n = remoteFile.read(buf, offset, 0, buf.size)
                if (n <= 0) break
                started = true
                output.write(buf, 0, n)
                offset += n
                if (effectiveTotal > 0L && offset - lastEmit >= 512 * 1024) {
                    lastEmit = offset
                    onProgress(offset, (offset.toFloat() / effectiveTotal.toFloat()).coerceIn(0f, 1f))
                }
            }
            output.flush()
            onProgress(offset, 1f)
            return true
        } catch (e: Exception) {
            if (started) throw e
            return false
        } finally {
            runCatching { remoteFile.close() }
        }
    }

    /**
     * Copie Téléphone -> NAS en SMB2/3 multi-crédits (paquets jusqu'à 1 Mo).
     * Retourne true si géré par SMBJ, false si le NAS nécessite jcifs-ng (SMBv1).
     */
    fun uploadStream(
        server: NasServer,
        targetDirUrl: String,
        safeName: String,
        input: InputStream,
        totalBytes: Long,
        overwriteExisting: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (copiedBytes: Long, pct: Float) -> Unit
    ): Boolean {
        val dirTarget = parseUrl(targetDirUrl) ?: return false
        val share = getOrConnectShare(server, dirTarget.shareName) ?: return false

        val finalRelPath = try {
            resolveUniqueRelativePath(share, dirTarget.relativePath, safeName, overwriteExisting)
        } catch (_: Exception) {
            return false
        }

        val disposition = if (overwriteExisting) {
            SMB2CreateDisposition.FILE_OVERWRITE_IF
        } else {
            SMB2CreateDisposition.FILE_CREATE
        }

        val remoteFile = try {
            share.openFile(
                finalRelPath,
                EnumSet.of(AccessMask.GENERIC_WRITE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                disposition,
                EnumSet.noneOf(SMB2CreateOptions::class.java)
            )
        } catch (_: Exception) {
            return false
        }

        var aborted = false
        var started = false
        try {
            val buf = ByteArray(CHUNK_SIZE)
            var fileOffset = 0L
            var lastEmit = 0L

            while (true) {
                if (isCancelled()) {
                    aborted = true
                    break
                }
                val read = readFullChunk(input, buf, isCancelled)
                if (read <= 0) {
                    if (isCancelled()) aborted = true
                    break
                }
                started = true
                var writtenInChunk = 0
                while (writtenInChunk < read) {
                    if (isCancelled()) {
                        aborted = true
                        break
                    }
                    val w: Long = remoteFile.write(buf, fileOffset, writtenInChunk, read - writtenInChunk)
                    if (w <= 0L) error("Écriture SMB2 interrompue")
                    writtenInChunk += w.toInt()
                    fileOffset += w
                }
                if (aborted) break

                if (fileOffset - lastEmit >= 512 * 1024) {
                    lastEmit = fileOffset
                    val pct = if (totalBytes > 0L) {
                        (fileOffset.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    onProgress(fileOffset, pct)
                }
            }

            runCatching { remoteFile.flush() }
            runCatching { remoteFile.close() }

            if (aborted) {
                runCatching { share.rm(finalRelPath) }
                return true
            }
            onProgress(fileOffset, 1f)
            return true
        } catch (e: Exception) {
            runCatching { remoteFile.close() }
            if (!started) {
                runCatching { share.rm(finalRelPath) }
                return false
            }
            throw e
        }
    }

    /**
     * Remplit le tampon jusqu'à 1 Mo depuis le ContentResolver pour éviter les petits paquets SMB.
     */
    private fun readFullChunk(
        input: InputStream,
        buf: ByteArray,
        isCancelled: () -> Boolean
    ): Int {
        var total = 0
        while (total < buf.size) {
            if (isCancelled()) return total
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun resolveUniqueRelativePath(
        share: DiskShare,
        dirRel: String,
        safeName: String,
        overwriteExisting: Boolean
    ): String {
        fun join(name: String) = if (dirRel.isBlank()) name else "$dirRel\\$name"
        val initial = join(safeName)
        if (overwriteExisting) return initial
        if (!runCatching { share.fileExists(initial) }.getOrDefault(false)) return initial

        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot > 0) safeName.substring(dot) else ""

        for (i in 1..999) {
            val candidate = join("$stem ($i)$ext")
            if (!runCatching { share.fileExists(candidate) }.getOrDefault(false)) return candidate
        }
        return join("${stem}_${System.currentTimeMillis()}$ext")
    }
}
