package io.github.leacoder0.localcast.tv.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * `_localcast._tcp` discovery via NsdManager.
 *
 * API < 34 NsdManager only allows one resolve at a time (FAILURE_ALREADY_ACTIVE otherwise),
 * so found services go through a channel and are resolved sequentially.
 * Holds a Wi-Fi MulticastLock while discovering (some TVs drop multicast otherwise).
 */
class NsdDiscovery(context: Context, private val scope: CoroutineScope) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val lock = wifi.createMulticastLock("localcast-nsd").apply { setReferenceCounted(false) }

    /** serviceName -> resolved address. */
    private val _services = MutableStateFlow<Map<String, HostPort>>(emptyMap())
    val services: StateFlow<Map<String, HostPort>> = _services

    private var listener: NsdManager.DiscoveryListener? = null
    private var resolver: Job? = null

    fun start() {
        if (listener != null) return
        _services.value = emptyMap()
        lock.acquire()
        val queue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        resolver = scope.launch {
            for (info in queue) {
                val hp = resolve(info) ?: continue
                _services.update { it + (info.serviceName to hp) }
            }
        }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { Log.i(TAG, "discovery started") }
            override fun onDiscoveryStopped(serviceType: String) { Log.i(TAG, "discovery stopped") }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "start failed $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "stop failed $errorCode") }
            override fun onServiceFound(info: NsdServiceInfo) {
                Log.i(TAG, "found ${info.serviceName}")
                queue.trySend(info)
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                Log.i(TAG, "lost ${info.serviceName}")
                _services.update { it - info.serviceName }
            }
        }
        listener = l
        try {
            nsd.discoverServices(LocalcastProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: RuntimeException) {
            Log.w(TAG, "discoverServices failed", e)
        }
    }

    fun stop() {
        val l = listener ?: return
        listener = null
        resolver?.cancel()
        resolver = null
        try { nsd.stopServiceDiscovery(l) } catch (e: RuntimeException) { Log.w(TAG, "stop", e) }
        if (lock.isHeld) lock.release()
    }

    private suspend fun resolve(info: NsdServiceInfo): HostPort? {
        repeat(4) { attempt ->
            val result = resolveOnce(info)
            when {
                result.isSuccess -> return result.getOrNull()
                result.exceptionOrNull() is AlreadyActive -> delay(250L * (attempt + 1))
                else -> return null
            }
        }
        return null
    }

    private class AlreadyActive : Exception()

    @Suppress("DEPRECATION") // resolveService is the only option below API 34
    private suspend fun resolveOnce(info: NsdServiceInfo): Result<HostPort?> = suspendCancellableCoroutine { cont ->
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "resolve ${si.serviceName} failed $errorCode")
                if (cont.isActive) cont.resume(
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) Result.failure(AlreadyActive())
                    else Result.success(null)
                )
            }
            override fun onServiceResolved(si: NsdServiceInfo) {
                val host = si.host?.hostAddress
                Log.i(TAG, "resolved ${si.serviceName} -> $host:${si.port}")
                if (cont.isActive) cont.resume(Result.success(host?.let { HostPort(it.substringBefore('%'), si.port) }))
            }
        })
    }

    private companion object { const val TAG = "LocalcastNsd" }
}
