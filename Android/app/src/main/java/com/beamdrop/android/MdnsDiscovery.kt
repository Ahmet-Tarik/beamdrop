package com.beamdrop.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

data class DiscoveredMac(
    val serviceName: String,
    val host: String,
    val port: Int,
    val fingerprint: String?,
    val caPrefix: String?,
)

internal fun matchesMdnsAttributes(
    attrs: Map<String, String>,
    expectedFp: String,
    expectedCaFull: String?,
): Boolean {
    val fp = attrs["fp"]?.trim().orEmpty()
    if (!fp.equals(expectedFp, ignoreCase = true)) return false
    if (!expectedCaFull.isNullOrBlank()) {
        val ca = attrs["ca"]?.trim().orEmpty()
        if (ca.isEmpty()) return false
        // Accept only the exact 16-char prefix or the exact full 43-char digest.
        val matchesFull = ca == expectedCaFull
        val matchesPrefix16 = ca.length == 16 && expectedCaFull.startsWith(ca)
        if (!matchesFull && !matchesPrefix16) return false
    }
    return true
}

internal fun selectPreferredHost(addrs: List<InetAddress>): String? {
    val nonLoopback = addrs.filter { !it.isLoopbackAddress }
    val chosen = nonLoopback.firstOrNull { it is Inet4Address }
        ?: nonLoopback.firstOrNull { it is Inet6Address && !it.isLinkLocalAddress }
        ?: nonLoopback.firstOrNull()
        ?: addrs.firstOrNull()
    val raw = chosen?.hostAddress ?: return null
    // Link-local scope suffixes (%wlan0) aren't valid in RFC 3986 HTTP hosts; prefer IPv4/global IPv6 above.
    return raw.substringBefore('%')
}

object MdnsDiscovery {
    const val SERVICE_TYPE = "_beamdrop._tcp."

    private fun extractHost(info: NsdServiceInfo): String? {
        val addrs: List<InetAddress> = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        return selectPreferredHost(addrs)
    }

    private fun extractAttrs(info: NsdServiceInfo): Map<String, String> =
        info.attributes.mapNotNull { (k, v) ->
            v?.let { k to String(it, Charsets.UTF_8) }
        }.toMap()

    private suspend fun resolveOne(nsd: NsdManager, info: NsdServiceInfo): DiscoveredMac? {
        val done = CompletableDeferred<DiscoveredMac?>()
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    done.complete(null)
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val host = extractHost(resolved)
                    val port = resolved.port
                    if (host.isNullOrBlank() || port <= 0) {
                        done.complete(null)
                        return
                    }
                    val attrs = extractAttrs(resolved)
                    done.complete(
                        DiscoveredMac(
                            serviceName = resolved.serviceName,
                            host = host,
                            port = port,
                            fingerprint = attrs["fp"],
                            caPrefix = attrs["ca"],
                        )
                    )
                }
            })
        } catch (_: Exception) {
            done.complete(null)
        }
        return withTimeoutOrNull(2_500L) { done.await() }
    }

    /**
     * Scans local Wi-Fi via mDNS for a BeamDrop server whose key fingerprint matches [expectedFp].
     */
    suspend fun findMatchingMac(
        ctx: Context,
        expectedFp: String,
        expectedCaFull: String?,
        timeoutMs: Long = 4_500L,
    ): DiscoveredMac? {
        val nsd = ctx.getSystemService(NsdManager::class.java) ?: return null
        val queue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val result = CompletableDeferred<DiscoveredMac?>()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                result.complete(null)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                queue.trySend(serviceInfo)
            }
        }

        return try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            withTimeoutOrNull(timeoutMs) {
                val mutex = Mutex()
                while (!result.isCompleted) {
                    val candidate = queue.receive()
                    val resolved = mutex.withLock { resolveOne(nsd, candidate) } ?: continue
                    val attrs = buildMap {
                        resolved.fingerprint?.let { put("fp", it) }
                        resolved.caPrefix?.let { put("ca", it) }
                    }
                    if (matchesMdnsAttributes(attrs, expectedFp, expectedCaFull)) {
                        return@withTimeoutOrNull resolved
                    }
                }
                result.await()
            }
        } catch (_: Exception) {
            null
        } finally {
            queue.close()
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    /** Live list of BeamDrop Macs currently advertising on the local network. */
    fun observeLocalMacs(ctx: Context): Flow<List<DiscoveredMac>> = callbackFlow {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        if (nsd == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val resolveMutex = Mutex()
        val found = LinkedHashMap<String, DiscoveredMac>()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                trySend(emptyList())
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                launch {
                    resolveMutex.withLock {
                        if (found.remove(serviceInfo.serviceName) != null) {
                            trySend(found.values.toList())
                        }
                    }
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                launch {
                    val resolved = resolveMutex.withLock { resolveOne(nsd, serviceInfo) } ?: return@launch
                    resolveMutex.withLock {
                        found[resolved.serviceName] = resolved
                        trySend(found.values.toList())
                    }
                }
            }
        }

        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { trySend(emptyList()) }

        awaitClose {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }
}
