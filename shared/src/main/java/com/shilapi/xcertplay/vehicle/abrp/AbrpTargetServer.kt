package com.shilapi.xcertplay.vehicle.abrp

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Tiny LAN HTTP endpoint the iPhone (iOS Shortcut in the Share Sheet) posts a Maps share link to:
 *   POST http://<car-ip>:8765/abrp-target   url=<shared text/url>      (or lat=&lon=&name=)
 *   POST http://<car-ip>:8765/abrp-clear
 * Only private / link-local clients are accepted.
 */
object AbrpTargetServer {
    const val PORT = 8765
    private const val TAG = "AbrpTargetServer"
    @Volatile private var server: ServerSocket? = null
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "diplay-abrp-http").apply { isDaemon = true } }

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val app = context.applicationContext
        val socket = try {
            ServerSocket(PORT, 8).apply { reuseAddress = true }
        } catch (e: Exception) {
            Log.w(TAG, "cannot bind $PORT", e)
            return
        }
        server = socket
        Thread({
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                workers.execute { handle(app, client) }
            }
        }, "diplay-abrp-accept").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    /** Non-loopback private IPv4 addresses, e.g. the MG4 hotspot (usually 192.168.43.1). */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }
            .map { it.hostAddress.orEmpty() }.filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())

    private fun allowed(a: InetAddress) = a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress

    private fun handle(context: Context, client: Socket) {
        client.use { s ->
            try {
                s.soTimeout = 8000
                if (!allowed(s.inetAddress)) return
                val input = BufferedInputStream(s.getInputStream())
                val head = StringBuilder()
                var b: Int
                while (head.length < 8192) {
                    b = input.read()
                    if (b < 0) break
                    head.append(b.toChar())
                    if (head.endsWith("\r\n\r\n")) break
                }
                val lines = head.toString().split("\r\n")
                val parts = lines.firstOrNull().orEmpty().split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "")
                var length = 0
                var contentType = ""
                for (l in lines.drop(1)) {
                    val k = l.substringBefore(':').trim().lowercase()
                    val v = l.substringAfter(':', "").trim()
                    if (k == "content-length") length = v.toIntOrNull()?.coerceIn(0, 8192) ?: 0
                    if (k == "content-type") contentType = v.lowercase()
                }
                val bodyBytes = ByteArray(length)
                var read = 0
                while (read < length) {
                    val r = input.read(bodyBytes, read, length - read)
                    if (r < 0) break
                    read += r
                }
                val body = String(bodyBytes, 0, read, Charsets.UTF_8)
                val params = mutableMapOf<String, String>()
                fun parseForm(text: String) = text.split('&').filter { it.contains('=') }.forEach {
                    val k = runCatching { URLDecoder.decode(it.substringBefore('='), "UTF-8") }.getOrDefault("")
                    val v = runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
                    if (k.isNotEmpty()) params[k] = v
                }
                parseForm(query)
                val trimmedBody = body.trim()
                when {
                    contentType.contains("json") && trimmedBody.startsWith("{") ->
                        runCatching { JSONObject(trimmedBody).let { j -> j.keys().forEach { k -> params[k] = j.optString(k) } } }
                    contentType.contains("x-www-form-urlencoded") -> parseForm(body)
                    trimmedBody.isNotEmpty() && !params.containsKey("url") && !params.containsKey("text") -> params["text"] = trimmedBody
                }
                val (code, reply) = route(context, method, path, params)
                val bytes = reply.toByteArray(Charsets.UTF_8)
                val out = s.getOutputStream()
                out.write(
                    ("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                        "Access-Control-Allow-Origin: *\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(),
                )
                out.write(bytes)
                out.flush()
            } catch (e: Exception) {
                Log.d(TAG, "request failed", e)
            }
        }
    }

    private fun route(context: Context, method: String, path: String, params: Map<String, String>): Pair<Int, String> {
        if (path == "/abrp-clear" || params["clear"] == "1") {
            AbrpArrival.setDestination(context, null)
            return 200 to "OK cleared"
        }
        if (path != "/abrp-target") {
            return 200 to "MG4CPlay ABRP varis sarji\nPOST /abrp-target url=<harita paylasim linki>\nPOST /abrp-clear\n"
        }
        if (!AbrpArrivalSettings.enabled(context)) return 409 to "ERR ABRP varis sarji ayarlardan kapali"
        val lat = params["lat"]?.toDoubleOrNull()
        val lon = params["lon"]?.toDoubleOrNull() ?: params["lng"]?.toDoubleOrNull()
        val target: AbrpTarget? = if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
            AbrpTarget(lat, lon, params["name"])
        } else {
            val text = params["url"] ?: params["text"] ?: params["q"]
            if (text.isNullOrBlank()) return 400 to "ERR url yok"
            AbrpShareParser.resolve(text)
        }
        if (target == null) return 422 to "ERR koordinat bulunamadi"
        AbrpArrival.start(context)
        AbrpArrival.setDestination(context, target)
        return 200 to "OK ${target.name ?: ""} ${"%.5f".format(java.util.Locale.US, target.lat)},${"%.5f".format(java.util.Locale.US, target.lon)}"
    }
}
