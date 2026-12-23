package io.github.leacoder0.localcast.tv.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.github.leacoder0.localcast.protocol.LocalcastProtocol
import io.github.leacoder0.localcast.protocol.PlayRequest
import io.github.leacoder0.localcast.tv.data.PlayCheck
import io.github.leacoder0.localcast.tv.data.RemoteLogic
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/**
 * Phone-as-remote endpoint, alive while the TV app's activity exists:
 *   GET  /api/info -> {"name","platform":"androidtv","protocol":2}
 *   POST /play     -> PlayRequest JSON, 202 {"status":"playing"} (playback itself happens on the main thread)
 * Announced over NSD as `_localcast-tv._tcp` with TXT protocol=2.
 *
 * SECURITY: no authentication — anyone on the LAN can ask the TV to play a video. Mitigations: requests may only
 * point at literal LAN addresses (RFC1918 / link-local / loopback), bodies are capped at 8 KB, and the endpoint only
 * exists while the app is open. Don't expose this port beyond the home network.
 */
class TvRemoteServer(private val context: Context, private val onPlay: (PlayRequest) -> Unit) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var http: Http? = null
    private var registration: NsdManager.RegistrationListener? = null

    val name: String = RemoteLogic.serviceName(
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull(),
        Build.MODEL,
    )

    @Synchronized
    fun start() {
        if (http != null) return
        for (port in RemoteLogic.portCandidates()) {
            val server = Http(port)
            try {
                server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                http = server
                Log.i(TAG, "remote endpoint listening on 0.0.0.0:$port")
                register(port)
                return
            } catch (e: IOException) {
                Log.w(TAG, "port $port busy: ${e.message}")
            }
        }
        Log.w(TAG, "no free port for the remote endpoint; phone-as-remote disabled")
    }

    @Synchronized
    fun stop() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        http?.stop()
        if (http != null) Log.i(TAG, "remote endpoint stopped")
        http = null
    }

    private fun register(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = LocalcastProtocol.TV_SERVICE_TYPE
            setPort(port)
            setAttribute("protocol", LocalcastProtocol.VERSION.toString())
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) {
                Log.i(TAG, "NSD registered ${si.serviceName} ${LocalcastProtocol.TV_SERVICE_TYPE} port $port")
            }
            override fun onRegistrationFailed(si: NsdServiceInfo, code: Int) { Log.w(TAG, "NSD registration failed $code") }
            override fun onServiceUnregistered(si: NsdServiceInfo) { Log.i(TAG, "NSD unregistered ${si.serviceName}") }
            override fun onUnregistrationFailed(si: NsdServiceInfo, code: Int) { Log.w(TAG, "NSD unregister failed $code") }
        }
        registration = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { Log.w(TAG, "NSD", it) }
    }

    private inner class Http(port: Int) : NanoHTTPD("0.0.0.0", port) {
        override fun serve(session: IHTTPSession): Response = try {
            when {
                session.method == Method.GET && session.uri == LocalcastProtocol.PATH_INFO -> json(
                    Response.Status.OK,
                    buildJsonObject {
                        put("name", name); put("platform", "androidtv"); put("protocol", LocalcastProtocol.VERSION)
                    }.toString(),
                )
                session.uri == LocalcastProtocol.PATH_TV_PLAY && session.method == Method.POST -> play(session)
                session.uri == LocalcastProtocol.PATH_TV_PLAY -> error(Response.Status.METHOD_NOT_ALLOWED, "use POST")
                else -> error(Response.Status.NOT_FOUND, "not found")
            }
        } catch (e: Exception) {
            Log.w(TAG, "request failed", e)
            error(Response.Status.INTERNAL_ERROR, "internal error")
        }

        private fun play(session: IHTTPSession): Response {
            val len = session.headers["content-length"]?.toLongOrNull() ?: -1
            if (len < 0) return error(Response.Status.BAD_REQUEST, "Content-Length required")
            if (len > RemoteLogic.MAX_BODY_BYTES) return error(Response.Status.BAD_REQUEST, "body too large")
            // Read exactly the declared bytes (never more than the cap) — NanoHTTPD's parseBody would buffer anything.
            val buf = ByteArray(len.toInt())
            var off = 0
            while (off < buf.size) {
                val n = session.inputStream.read(buf, off, buf.size - off)
                if (n < 0) break
                off += n
            }
            return when (val c = RemoteLogic.check(String(buf, 0, off, Charsets.UTF_8), len)) {
                is PlayCheck.Bad -> {
                    Log.i(TAG, "POST /play rejected from ${session.remoteIpAddress}: ${c.reason}")
                    error(Response.Status.BAD_REQUEST, c.reason)
                }
                is PlayCheck.Ok -> {
                    Log.i(TAG, "POST /play from ${session.remoteIpAddress}: ${c.request}")
                    onPlay(c.request)
                    json(Response.Status.ACCEPTED, """{"status":"playing"}""")
                }
            }
        }

        private fun json(status: Response.Status, body: String) = newFixedLengthResponse(status, "application/json", body)
        private fun error(status: Response.Status, msg: String) =
            json(status, buildJsonObject { put("error", msg) }.toString())
    }

    private companion object { const val TAG = "LocalcastRemote" }
}
