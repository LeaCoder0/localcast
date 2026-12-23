package io.github.leacoder0.localcast.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import java.io.IOException

/**
 * Foreground service: NanoHTTPD on 0.0.0.0:[LocalcastProtocol.PHONE_DEFAULT_PORT] + NSD announcement,
 * holding Wi-Fi / multicast / CPU locks while sharing.
 */
class ShareService : Service() {
    private var server: LocalcastServer? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSharing()
            stopSelf()
            return START_NOT_STICKY
        }
        if (server != null) return START_NOT_STICKY
        val port = LocalcastProtocol.PHONE_DEFAULT_PORT
        val ip = Net.lanIpv4(this)
        val url = ip?.let { "http://$it:$port" }
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(url, null),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        val name = Prefs.serverName(this)
        val library = SafLibrary(this)
        val srv = LocalcastServer(port, library, { name })
        try {
            srv.start(NANO_SOCKET_TIMEOUT_MS, true)
        } catch (e: IOException) {
            Log.e(TAG, "cannot listen on $port", e)
            ShareState.set(ShareState.Status(error = "Cannot listen on port $port: ${e.message}"))
            stopSelf()
            return START_NOT_STICKY
        }
        server = srv
        acquireLocks()
        registerNsd(name, port)
        Log.i(TAG, "sharing '$name' on ${url ?: "port $port"}")
        ShareState.set(ShareState.Status(running = true, url = url, host = ip, port = port))
        Thread({
            val summary = Folders.summary(this, Folders.trees(this).size, library.countVideos())
            if (server === srv) {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(url, summary))
            }
        }, "localcast-count").apply { isDaemon = true }.start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopSharing()
        super.onDestroy()
    }

    private fun stopSharing() {
        nsdListener?.let { l ->
            runCatching { nsd?.unregisterService(l) }.onFailure { Log.w(TAG, "NSD unregister: $it") }
        }
        nsdListener = null
        server?.let {
            it.stop()
            Log.i(TAG, "server stopped")
        }
        server = null
        releaseLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (ShareState.status.value.running) ShareState.set(ShareState.Status())
    }

    // ---------------------------------------------------------------- NSD

    private fun registerNsd(name: String, port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = LocalcastProtocol.SERVICE_TYPE
            setPort(port)
            setAttribute("protocol", LocalcastProtocol.VERSION.toString())
            setAttribute("platform", LocalcastServer.PLATFORM)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) {
                Log.i(TAG, "NSD registered '${si.serviceName}' ${LocalcastProtocol.SERVICE_TYPE} port $port")
            }

            override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
            }

            override fun onServiceUnregistered(si: NsdServiceInfo) {
                Log.i(TAG, "NSD unregistered '${si.serviceName}'")
            }

            override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed: $errorCode")
            }
        }
        val manager = getSystemService(NsdManager::class.java) ?: return
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsd = manager
            nsdListener = listener
        } catch (e: RuntimeException) {
            Log.w(TAG, "NSD register: $e") // best effort: add-by-IP on the TV still works
        }
    }

    // ---------------------------------------------------------------- locks

    @Suppress("DEPRECATION") // HIGH_PERF is the only mode that also holds while the screen is off.
    private fun acquireLocks() {
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "localcast:wifi")?.apply {
            setReferenceCounted(false); acquire()
        }
        multicastLock = wifi?.createMulticastLock("localcast:mdns")?.apply { setReferenceCounted(false); acquire() }
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localcast:serve")
            ?.apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        wifiLock?.takeIf { it.isHeld }?.release()
        multicastLock?.takeIf { it.isHeld }?.release()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock = null; multicastLock = null; wakeLock = null
    }

    // ---------------------------------------------------------------- notification

    private fun notification(url: String?, summary: String?): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, ShareService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(url ?: getString(R.string.no_wifi))
            .setSubText(summary)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.stop), stop)
            .build()
    }

    companion object {
        private const val TAG = "localcast"
        private const val CHANNEL_ID = "sharing"
        private const val NOTIFICATION_ID = 1
        /** Idle keep-alive connections are dropped after this; players simply reconnect. */
        private const val NANO_SOCKET_TIMEOUT_MS = 30_000
        const val ACTION_START = "io.github.leacoder0.localcast.share.START"
        const val ACTION_STOP = "io.github.leacoder0.localcast.share.STOP"

        fun start(context: Context) = ContextCompat.startForegroundService(
            context, Intent(context, ShareService::class.java).setAction(ACTION_START),
        )

        fun stop(context: Context) {
            context.startService(Intent(context, ShareService::class.java).setAction(ACTION_STOP))
        }
    }
}
