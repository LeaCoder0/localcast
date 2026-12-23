package io.github.leacoder0.localcast.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

/** Process-wide sharing status, written by [ShareService] and observed by the UI. */
object ShareState {
    data class Status(
        val running: Boolean = false,
        val url: String? = null,
        val error: String? = null,
        /** This phone's Wi-Fi IPv4 while sharing (what a TV must connect back to). */
        val host: String? = null,
        val port: Int = 0,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    fun set(status: Status) {
        _status.value = status
    }
}

object Prefs {
    private const val FILE = "localcast"
    private const val KEY_NAME = "server_name"

    fun serverName(context: Context): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_NAME, null)
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    fun setServerName(context: Context, name: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_NAME, name.trim()).apply()
    }

    private const val KEY_LAST_TV = "last_tv"

    /** [Tv.key] of the TV last played on, pre-selected next time. */
    fun lastTv(context: Context): String? =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_LAST_TV, null)

    fun setLastTv(context: Context, key: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_LAST_TV, key).apply()
    }
}

object Net {
    /** IPv4 address of the Wi-Fi (or Ethernet) network, falling back to any site-local interface address. */
    fun lanIpv4(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = cm?.allNetworks.orEmpty()
        for (n in networks) {
            val caps = cm?.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            cm.getLinkProperties(n)?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.let { return it.hostAddress }
        }
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedByDescending { it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
