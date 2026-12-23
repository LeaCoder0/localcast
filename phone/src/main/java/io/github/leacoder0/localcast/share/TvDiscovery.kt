package io.github.leacoder0.localcast.share

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

/**
 * NSD discovery of `_localcast-tv._tcp`. Found services are resolved strictly one at a time (NsdManager rejects
 * concurrent resolves before API 34), then labelled with the TV's `/api/info` name. Holds a MulticastLock while
 * running. [start]/[stop] are idempotent.
 */
class TvDiscovery(context: Context, private val client: TvClient = TvClient()) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "localcast-tv-info").apply { isDaemon = true } }

    private val _tvs = MutableStateFlow<Map<String, Tv>>(emptyMap())
    val tvs: StateFlow<Map<String, Tv>> = _tvs.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    private var listener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    @Synchronized
    fun start() {
        if (listener != null || nsd == null) return
        multicastLock = wifi?.createMulticastLock("localcast:tv-discovery")?.apply { setReferenceCounted(false); acquire() }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { _searching.value = true }
            override fun onDiscoveryStopped(serviceType: String) { _searching.value = false }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "TV discovery failed to start: $errorCode")
                _searching.value = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "TV discovery failed to stop: $errorCode")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                Log.i(TAG, "TV found: ${info.serviceName}")
                enqueue(info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                Log.i(TAG, "TV lost: ${info.serviceName}")
                _tvs.update { it - info.serviceName }
            }
        }
        listener = l
        runCatching { nsd.discoverServices(LocalcastProtocol.TV_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { Log.w(TAG, "discoverServices: $it"); listener = null }
    }

    @Synchronized
    fun stop() {
        listener?.let { l -> runCatching { nsd?.stopServiceDiscovery(l) } }
        listener = null
        pending.clear()
        multicastLock?.takeIf { it.isHeld }?.release()
        multicastLock = null
        _searching.value = false
    }

    /** "Add TV by IP": checks `/api/info` first; returns the TV or null if nothing answers there. */
    fun addManual(host: String, port: Int): Tv? {
        val info = client.info(host, port) ?: return null
        val tv = Tv(key = "$host:$port", name = info.name, host = host, port = port)
        _tvs.update { it + (tv.key to tv) }
        return tv
    }

    @Synchronized
    private fun enqueue(info: NsdServiceInfo) {
        if (pending.any { it.serviceName == info.serviceName }) return
        pending.addLast(info)
        resolveNext()
    }

    @Synchronized
    private fun resolveNext() {
        if (resolving || listener == null) return
        val next = pending.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION") // resolveService is fine for one-at-a-time resolves on every API level we support
        nsd?.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "resolve ${info.serviceName} failed: $errorCode")
                done()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = hostOf(info)
                if (host != null) io.execute { label(info.serviceName, host, info.port) }
                done()
            }
        })
    }

    @Synchronized
    private fun done() {
        resolving = false
        resolveNext()
    }

    private fun label(serviceName: String, host: String, port: Int) {
        val name = client.info(host, port)?.name ?: serviceName
        Log.i(TAG, "TV resolved: $name at $host:$port")
        _tvs.update { it + (serviceName to Tv(key = serviceName, name = name, host = host, port = port)) }
    }

    private fun hostOf(info: NsdServiceInfo): String? {
        val addrs = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else @Suppress("DEPRECATION") listOfNotNull(info.host)
        // Prefer IPv4: simplest to put in a URL and what the TVs listen on.
        return (addrs.firstOrNull { it is java.net.Inet4Address } ?: addrs.firstOrNull())?.hostAddress
    }

    companion object {
        private const val TAG = "localcast"
    }
}
