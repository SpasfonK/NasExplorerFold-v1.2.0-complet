package com.nasexplorer.mobile.proxy

import com.nasexplorer.mobile.data.MediaTypeHelper
import com.nasexplorer.mobile.data.NasServer
import com.nasexplorer.mobile.smb.SmbRepository
import com.nasexplorer.mobile.smb.SmbjTurboEngine
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ProxyMediaItem(
    val server: NasServer,
    val smbUrl: String,
    val fileName: String,
    val mimeType: String
)

/**
 * Serveur HTTP/1.1 local (127.0.0.1) optimisé anti-coupure et haut débit :
 * - Utilise SMBJ Turbo (SMB2/3 multi-crédits 512 Ko) avec repli transparent jcifs-ng (SMBv1).
 * - Tampon circulaire producteur/consommateur de ~4 Mo en RAM (read-ahead) pour absorber
 *   les micro-latences Wi-Fi sans jamais geler VLC / Nova.
 * - Supprime tout timeout 30 s sur socket active et tout risque de double-flux corrompu.
 */
object LocalSmbProxyServer {

    private const val CRLF = "\r\n"
    private val END_MARKER = ByteArray(0)

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val acceptExecutor = Executors.newSingleThreadExecutor()
    private val clientPool = Executors.newCachedThreadPool()
    private val readAheadPool = Executors.newCachedThreadPool()

    private val tokenToItem = ConcurrentHashMap<String, ProxyMediaItem>()
    private val urlToToken = ConcurrentHashMap<String, String>()
    private val fileLengthCache = ConcurrentHashMap<String, Long>()

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var lastStreamedFile: String = ""
        private set

    fun ensureStarted(): Int {
        if (running.get() && port > 0) return port
        synchronized(this) {
            if (running.get() && port > 0) return port
            val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            acceptExecutor.execute { acceptLoop(ss) }
            return port
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
        fileLengthCache.clear()
    }

    fun registerAndBuildUrl(
        server: NasServer,
        smbUrl: String,
        fileName: String,
        knownSizeBytes: Long = 0L
    ): String {
        val activePort = ensureStarted()
        if (knownSizeBytes > 0L) {
            fileLengthCache[smbUrl] = knownSizeBytes
        }
        val key = "${server.host}|${server.username}|$smbUrl"
        val token = urlToToken.computeIfAbsent(key) {
            val t = UUID.randomUUID().toString().replace("-", "").take(16)
            tokenToItem[t] = ProxyMediaItem(
                server = server,
                smbUrl = smbUrl,
                fileName = fileName,
                mimeType = MediaTypeHelper.mimeTypeFor(fileName)
            )
            if (tokenToItem.size > 400) {
                val oldest = tokenToItem.keys.firstOrNull { it != t }
                if (oldest != null) tokenToItem.remove(oldest)
            }
            t
        }
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$activePort/stream/$token/$encodedName"
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            clientPool.execute { handleClient(client) }
        }
    }

    private fun resolveFileLength(item: ProxyMediaItem): Long {
        fileLengthCache[item.smbUrl]?.let { if (it > 0L) return it }
        val len = SmbjTurboEngine.getFileLength(item.server, item.smbUrl)
            ?: runCatching { SmbRepository.openSmbFile(item.server, item.smbUrl).length() }.getOrDefault(0L)
        if (len > 0L) {
            fileLengthCache[item.smbUrl] = len
        }
        return len
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                // Timeout court uniquement pour la lecture des en-têtes HTTP initiaux
                s.soTimeout = 15_000
                s.tcpNoDelay = true
                runCatching { s.sendBufferSize = 512 * 1024 }

                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1]

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }

                // Désactive le timeout socket pendant le streaming vidéo (évite toute coupure à 30 s)
                s.soTimeout = 0

                val rawOut = s.getOutputStream()
                val segs = path.trimStart('/').split("/")
                if (segs.size < 2 || segs[0] != "stream") {
                    writeSimpleResponse(BufferedOutputStream(rawOut), "404 Not Found", "Not found")
                    return
                }

                val item = tokenToItem[segs[1]]
                if (item == null) {
                    writeSimpleResponse(BufferedOutputStream(rawOut), "404 Not Found", "Expired stream token")
                    return
                }

                lastStreamedFile = item.fileName
                val totalLength = resolveFileLength(item)

                var start = 0L
                var end = if (totalLength > 0) totalLength - 1 else 0L
                var isPartial = false

                if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                    val spec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
                    val bounds = spec.split("-")
                    val sStr = bounds.getOrNull(0).orEmpty().trim()
                    val eStr = bounds.getOrNull(1).orEmpty().trim()
                    if (sStr.isNotEmpty()) {
                        start = sStr.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        if (eStr.isNotEmpty()) {
                            end = eStr.toLongOrNull()?.coerceAtMost(totalLength - 1) ?: (totalLength - 1)
                        }
                        isPartial = true
                    } else if (eStr.isNotEmpty()) {
                        val suffix = eStr.toLongOrNull() ?: 0L
                        start = (totalLength - suffix).coerceAtLeast(0L)
                        end = totalLength - 1
                        isPartial = true
                    }
                }

                if (totalLength > 0 && start >= totalLength) {
                    val hdr = buildString {
                        append("HTTP/1.1 416 Range Not Satisfiable").append(CRLF)
                        append("Content-Range: bytes */$totalLength").append(CRLF)
                        append("Connection: close").append(CRLF).append(CRLF)
                    }
                    rawOut.write(hdr.toByteArray(Charsets.US_ASCII))
                    rawOut.flush()
                    return
                }

                val contentLength = if (totalLength > 0) (end - start + 1) else 0L
                val status = if (isPartial) "206 Partial Content" else "200 OK"
                val headers = buildString {
                    append("HTTP/1.1 $status").append(CRLF)
                    append("Content-Type: ${item.mimeType}").append(CRLF)
                    append("Accept-Ranges: bytes").append(CRLF)
                    if (totalLength > 0) {
                        append("Content-Length: $contentLength").append(CRLF)
                        if (isPartial) {
                            append("Content-Range: bytes $start-$end/$totalLength").append(CRLF)
                        }
                    }
                    append("Cache-Control: no-cache").append(CRLF)
                    append("Connection: close").append(CRLF).append(CRLF)
                }
                rawOut.write(headers.toByteArray(Charsets.US_ASCII))
                rawOut.flush()

                if (method == "HEAD" || contentLength <= 0L) return

                // Prélecture asynchrone (~4 Mo en avance : 10 blocs jusqu'à 512 Ko)
                val queue = ArrayBlockingQueue<ByteArray>(10)
                val aborted = AtomicBoolean(false)

                val producer = readAheadPool.submit {
                    try {
                        produceRangeToQueue(item, start, contentLength, queue, aborted)
                    } finally {
                        // Signal de fin garanti sans bloquer si le consommateur est déjà parti
                        while (!aborted.get() && running.get()) {
                            if (queue.offer(END_MARKER, 250, TimeUnit.MILLISECONDS)) break
                        }
                    }
                }

                try {
                    while (running.get() && !aborted.get()) {
                        val chunk = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                        if (chunk.isEmpty()) break
                        rawOut.write(chunk)
                    }
                    rawOut.flush()
                } finally {
                    aborted.set(true)
                    queue.clear()
                    producer.cancel(true)
                }
            }
        }
    }

    private fun produceRangeToQueue(
        item: ProxyMediaItem,
        start: Long,
        contentLength: Long,
        queue: ArrayBlockingQueue<ByteArray>,
        aborted: AtomicBoolean
    ) {
        fun enqueue(chunk: ByteArray): Boolean {
            while (!aborted.get() && running.get()) {
                if (queue.offer(chunk, 300, TimeUnit.MILLISECONDS)) return true
            }
            return false
        }

        // 1. Moteur SMB2/3 Turbo (SMBJ 512 Ko multi-crédits)
        if (!SmbjTurboEngine.isSmb1Only(item.server.host)) {
            val handled = SmbjTurboEngine.streamRange(
                server = item.server,
                smbUrl = item.smbUrl,
                startOffset = start,
                length = contentLength,
                isAborted = { aborted.get() || !running.get() },
                onChunk = { chunk -> enqueue(chunk) }
            )
            if (handled) return
        }

        // 2. Repli unique jcifs-ng (NAS SMBv1) — jamais de double-flux après le 1er octet envoyé
        val smbFile = SmbRepository.openSmbFile(item.server, item.smbUrl)
        var pushedAny = false

        val rafOpened = runCatching { smbFile.openRandomAccess("r") }.getOrNull()
        if (rafOpened != null) {
            try {
                if (start > 0L) rafOpened.seek(start)
                val buf = ByteArray(128 * 1024)
                var remaining = contentLength
                while (remaining > 0L && !aborted.get() && running.get()) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = rafOpened.read(buf, 0, toRead)
                    if (n <= 0) break
                    pushedAny = true
                    if (!enqueue(buf.copyOf(n))) break
                    remaining -= n
                }
                return
            } catch (_: Exception) {
                if (pushedAny) return
            } finally {
                runCatching { rafOpened.close() }
            }
        }

        // Repli InputStream uniquement si openRandomAccess a échoué AVANT tout envoi
        if (!pushedAny && !aborted.get()) {
            runCatching {
                BufferedInputStream(smbFile.inputStream, 256 * 1024).use { input ->
                    var skipped = 0L
                    while (skipped < start && !aborted.get()) {
                        val sCount = input.skip(start - skipped)
                        if (sCount <= 0L) break
                        skipped += sCount
                    }
                    val buf = ByteArray(128 * 1024)
                    var remaining = contentLength
                    while (remaining > 0L && !aborted.get() && running.get()) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = input.read(buf, 0, toRead)
                        if (n <= 0) break
                        if (!enqueue(buf.copyOf(n))) break
                        remaining -= n
                    }
                }
            }
        }
    }

    private fun writeSimpleResponse(out: BufferedOutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val hdr = buildString {
            append("HTTP/1.1 $status").append(CRLF)
            append("Content-Type: text/plain").append(CRLF)
            append("Content-Length: ${bytes.size}").append(CRLF)
            append("Connection: close").append(CRLF).append(CRLF)
        }
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}
