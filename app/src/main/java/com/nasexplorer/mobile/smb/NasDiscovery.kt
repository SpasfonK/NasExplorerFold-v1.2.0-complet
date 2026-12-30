package com.nasexplorer.mobile.smb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.nasexplorer.mobile.data.NasServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Découverte multi-protocoles (zéro saisie IP) :
 * 1. mDNS / NSD (_smb._tcp.)
 * 2. Scan parallèle TCP 445 (SMB2/3) & 139 (SMB1) sur le sous-réseau Wi-Fi local (/24)
 * 3. Résolution du nom NetBIOS UDP 137 (idéal pour anciens NAS LaCie / WD My Book)
 */
object NasDiscovery {

    suspend fun discoverAll(context: Context): List<NasServer> = withContext(Dispatchers.IO) {
        val found = ConcurrentHashMap<String, NasServer>()

        coroutineScope {
            val mdnsJob = async { discoverViaMdns(context, found) }
            val subnetJob = async { discoverViaSubnetScan(found) }
            mdnsJob.await()
            subnetJob.await()
        }

        found.values.sortedBy { it.name.lowercase() }
    }

    private suspend fun discoverViaMdns(
        context: Context,
        found: ConcurrentHashMap<String, NasServer>
    ) {
        val nsd = runCatching {
            context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull() ?: return

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                runCatching {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {}
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val ip = resolved.host?.hostAddress ?: return
                            val name = resolved.serviceName.orEmpty().ifBlank { ip }
                            found.putIfAbsent(
                                ip,
                                NasServer(
                                    id = ip,
                                    name = name,
                                    host = ip,
                                    discoveredMethod = "mDNS"
                                )
                            )
                        }
                    })
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        }

        runCatching {
            nsd.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            delay(2200L)
            nsd.stopServiceDiscovery(listener)
        }
    }

    private suspend fun discoverViaSubnetScan(found: ConcurrentHashMap<String, NasServer>) {
        val localIp = findLocalIpv4() ?: return
        val parts = localIp.split(".")
        if (parts.size != 4) return
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val sem = Semaphore(48)

        coroutineScope {
            (1..254).map { octet ->
                async(Dispatchers.IO) {
                    val ip = "$prefix.$octet"
                    if (ip == localIp) return@async
                    sem.withPermit {
                        val port445 = isPortOpen(ip, 445, 210)
                        val port139 = if (!port445) isPortOpen(ip, 139, 210) else false
                        if (port445 || port139) {
                            val nbName = queryNetBiosName(ip)
                            val dnsName = if (nbName.isNullOrBlank()) {
                                runCatching {
                                    val h = InetAddress.getByName(ip).canonicalHostName
                                    if (h != ip) h.substringBefore('.') else null
                                }.getOrNull()
                            } else null
                            val displayName = nbName ?: dnsName ?: "NAS ($ip)"
                            val method = if (port445) "SMB (445)" else "SMBv1 (139)"
                            found.compute(ip) { _, existing ->
                                if (existing != null) existing else NasServer(
                                    id = ip,
                                    name = displayName,
                                    host = ip,
                                    discoveredMethod = method
                                )
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Envoie une requête NetBIOS Node Status (NBSTAT) UDP port 137 pour lire le nom du NAS.
     */
    private fun queryNetBiosName(ip: String): String? {
        return try {
            val query = byteArrayOf(
                0x13, 0x37, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x20, 0x43, 0x4b, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x00,
                0x00, 0x21, 0x00, 0x01
            )
            DatagramSocket().use { sock ->
                sock.soTimeout = 300
                val addr = InetAddress.getByName(ip)
                sock.send(DatagramPacket(query, query.size, addr, 137))
                val buf = ByteArray(1024)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                if (resp.length > 57) {
                    val count = buf[56].toInt() and 0xFF
                    var offset = 57
                    for (i in 0 until count) {
                        if (offset + 18 > resp.length) break
                        val suffix = buf[offset + 15].toInt() and 0xFF
                        val flags = ((buf[offset + 16].toInt() and 0xFF) shl 8) or (buf[offset + 17].toInt() and 0xFF)
                        val isGroup = (flags and 0x8000) != 0
                        if (!isGroup && (suffix == 0x20 || suffix == 0x00)) {
                            val name = String(buf, offset, 15, Charsets.US_ASCII).trim()
                            if (name.isNotBlank()) return name
                        }
                        offset += 18
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun findLocalIpv4(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }
}
