package com.shilapi.xcertplay.vehicle.abrp

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.vehicle.Mg4Vehicle
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Tiny LAN HTTP endpoint the iPhone (iOS Shortcut in the Share Sheet) posts a Maps share link to:
 *   POST http://<car-ip>:8765/abrp-target   url=<shared text/url> (or multipart/json/lat=&lon=)
 *   POST http://<car-ip>:8765/abrp-clear
 *   GET  http://<car-ip>:8765/              Interactive Turkish setup & test page for iPhone Safari
 * Only private / link-local clients are accepted.
 */
object AbrpTargetServer {
    const val PORT = 8765
    private const val TAG = "AbrpTargetServer"
    private const val MAX_HEADER_BYTES = 16_384
    private const val MAX_BODY_BYTES = 65_536
    private val EXCLUDED_IFACE_PREFIXES = listOf(
        "lo", "dummy", "rmnet", "r_rmnet", "ccmni", "tun", "ppp", "sit", "ip6", "bond", "clat",
    )

    @Volatile private var server: ServerSocket? = null
    private val workers = Executors.newCachedThreadPool { r ->
        Thread(r, "diplay-abrp-http").apply { isDaemon = true }
    }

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
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                workers.execute { handle(app, client) }
            }
        }, "diplay-abrp-accept").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    /** Active hotspot/LAN IPv4 addresses sorted with AP/hotspot interfaces first. */
    fun localAddresses(): List<String> = runCatching {
        val candidates = mutableListOf<Pair<Int, String>>()
        for (iface in NetworkInterface.getNetworkInterfaces().toList()) {
            val up = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!up) continue
            val name = iface.name.orEmpty()
            if (EXCLUDED_IFACE_PREFIXES.any { name.startsWith(it, ignoreCase = true) }) continue
            for (addr in iface.inetAddresses.toList()) {
                if (addr !is Inet4Address || !addr.isSiteLocalAddress) continue
                val host = addr.hostAddress?.takeIf { it.isNotEmpty() } ?: continue
                var score = when {
                    name.startsWith("ap", ignoreCase = true) || name.contains("softap", ignoreCase = true) -> 100
                    name.startsWith("p2p", ignoreCase = true) -> 80
                    name.startsWith("wlan", ignoreCase = true) -> 70
                    else -> 20
                }
                val bytes = addr.address
                if (bytes.size == 4 && bytes[0] == 192.toByte() && bytes[1] == 168.toByte()) {
                    score += 30
                }
                candidates.add(score to host)
            }
        }
        candidates.sortedByDescending { it.first }.map { it.second }.distinct()
    }.getOrDefault(emptyList())

    fun primaryAddress(): String = localAddresses().firstOrNull() ?: "192.168.43.1"

    fun primaryShareUrl(): String = "http://${primaryAddress()}:$PORT/abrp-target"

    fun primarySetupUrl(): String = "http://${primaryAddress()}:$PORT/"

    private fun allowed(a: InetAddress) = a.isSiteLocalAddress || a.isLinkLocalAddress || a.isLoopbackAddress

    private fun handle(context: Context, client: Socket) {
        client.use { s ->
            try {
                s.soTimeout = 8_000
                if (!allowed(s.inetAddress)) return
                val input = BufferedInputStream(s.getInputStream())
                val headerBytes = readUntilHeadersEnd(input) ?: return
                val headText = headerBytes.toString(Charsets.ISO_8859_1)
                val lines = headText.split("\r\n")
                val parts = lines.firstOrNull().orEmpty().split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "")

                if (method == "OPTIONS") {
                    writeResponse(s, 204, "No Content", "text/plain; charset=utf-8", ByteArray(0))
                    return
                }

                var length = 0
                var chunked = false
                var contentType = ""
                var hostHeader: String? = null
                for (l in lines.drop(1)) {
                    val k = l.substringBefore(':').trim().lowercase(Locale.US)
                    val v = l.substringAfter(':', "").trim()
                    when (k) {
                        "content-length" -> length = v.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
                        "transfer-encoding" -> if (v.contains("chunked", ignoreCase = true)) chunked = true
                        "content-type" -> contentType = v
                        "host" -> hostHeader = v.takeIf { it.isNotBlank() }
                    }
                }

                val bodyBytes = when {
                    chunked -> readChunkedBody(input)
                    length > 0 -> readFixedBody(input, length)
                    else -> ByteArray(0)
                }
                val body = bodyBytes.toString(Charsets.UTF_8)
                val params = extractParams(query, contentType, body)
                val (code, mime, reply) = route(context, method, path, params, hostHeader)
                val bytes = reply.toByteArray(Charsets.UTF_8)
                val statusText = when (code) {
                    200 -> "OK"
                    400 -> "Bad Request"
                    422 -> "Unprocessable Entity"
                    else -> "Error"
                }
                writeResponse(s, code, statusText, mime, bytes)
            } catch (e: Exception) {
                Log.d(TAG, "request failed", e)
            }
        }
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (baos.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return baos.toByteArray() else if (b == '\r'.code) 1 else 0
                else -> 0
            }
        }
        return null
    }

    private fun readFixedBody(input: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val r = input.read(buf, read, length - read)
            if (r < 0) break
            read += r
        }
        return if (read == length) buf else buf.copyOf(read)
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        while (baos.size() < 1024) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString(Charsets.ISO_8859_1)
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (out.size() < MAX_BODY_BYTES) {
            val sizeLine = readLineAscii(input)?.substringBefore(';')?.trim() ?: break
            val size = sizeLine.toIntOrNull(16) ?: break
            if (size <= 0) break
            val toRead = minOf(size, MAX_BODY_BYTES - out.size())
            val chunk = readFixedBody(input, toRead)
            out.write(chunk)
            // Consume remaining bytes if truncated at MAX_BODY_BYTES, then trailing CRLF.
            if (size > toRead) readFixedBody(input, size - toRead)
            readLineAscii(input)
        }
        return out.toByteArray()
    }

    private fun writeResponse(
        s: Socket,
        code: Int,
        statusText: String,
        contentType: String,
        bytes: ByteArray,
    ) {
        val headers = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: $contentType\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            "Cache-Control: no-store\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    internal fun extractParams(query: String, contentType: String, body: String): Map<String, String> {
        val params = mutableMapOf<String, String>()
        fun parseForm(text: String) {
            text.split('&').filter { it.contains('=') }.forEach { pair ->
                val k = runCatching { URLDecoder.decode(pair.substringBefore('='), "UTF-8") }.getOrDefault("").trim()
                val v = runCatching { URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrDefault("").trim()
                if (k.isNotEmpty() && v.isNotEmpty()) params[k] = v
            }
        }
        parseForm(query)

        val lowerType = contentType.lowercase(Locale.US)
        val trimmedBody = body.trim()
        if (trimmedBody.isEmpty()) return params

        when {
            lowerType.contains("multipart/form-data") -> {
                val boundary = Regex("boundary=(\"?)([^\";\\s]+)\\1", RegexOption.IGNORE_CASE)
                    .find(contentType)?.groupValues?.get(2)
                if (!boundary.isNullOrEmpty()) {
                    parseMultipart(trimmedBody, boundary, params)
                } else if (!params.containsKey("text")) {
                    params["text"] = trimmedBody
                }
            }
            (lowerType.contains("json") || trimmedBody.startsWith("{")) && trimmedBody.startsWith("{") -> {
                runCatching {
                    val j = JSONObject(trimmedBody)
                    j.keys().forEach { k ->
                        val v = j.opt(k)?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                        if (v != null) params[k] = v
                    }
                }.onFailure {
                    if (!params.containsKey("text")) params["text"] = trimmedBody
                }
            }
            lowerType.contains("x-www-form-urlencoded") || (
                !trimmedBody.startsWith("http", ignoreCase = true) &&
                    !trimmedBody.contains("BEGIN:VCARD", ignoreCase = true) &&
                    Regex("^(?:url|text|q|lat|lon|lng|long|olat|olon|name|address)=", RegexOption.IGNORE_CASE)
                        .containsMatchIn(trimmedBody)
                ) -> parseForm(trimmedBody)
            else -> if (!params.containsKey("url") && !params.containsKey("text")) {
                params["text"] = trimmedBody
            }
        }
        return params
    }

    private fun parseMultipart(body: String, boundary: String, params: MutableMap<String, String>) {
        val parts = body.split("--$boundary")
        for (rawPart in parts) {
            val part = rawPart.removePrefix("\r\n").removePrefix("\n")
            if (part.isEmpty() || part.startsWith("--")) continue
            val sep = part.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: part.indexOf("\n\n").takeIf { it >= 0 } ?: continue
            val sepLen = if (part.startsWith("\r\n\r\n", sep)) 4 else 2
            val partHeaders = part.substring(0, sep)
            val partValue = part.substring(sep + sepLen)
                .removeSuffix("\r\n")
                .removeSuffix("\n")
                .trim()
            if (partValue.isEmpty()) continue
            val fieldName = Regex("name=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                .find(partHeaders)?.groupValues?.get(1)
            if (!fieldName.isNullOrEmpty()) {
                params[fieldName] = partValue
            } else if (!params.containsKey("text")) {
                params["text"] = partValue
            }
        }
    }

    internal fun route(
        context: Context,
        method: String,
        path: String,
        params: Map<String, String>,
        hostHeader: String? = null,
    ): Triple<Int, String, String> {
        if (path == "/abrp-clear" || params["clear"] == "1") {
            AbrpArrival.setDestination(context, null)
            return Triple(200, "text/plain; charset=utf-8", "OK cleared")
        }
        if (path == "/abrp-target" || path == "/abrp/target") {
            if (!AbrpArrivalSettings.enabled(context)) {
                AbrpArrivalSettings.setEnabled(context, true)
            }
            val lat = AbrpShareParser.parseCoordComponent(params["lat"])
            val lon = AbrpShareParser.parseCoordComponent(params["lon"] ?: params["lng"] ?: params["long"])
            val olat = AbrpShareParser.parseCoordComponent(params["olat"] ?: params["origin_lat"])
            val olon = AbrpShareParser.parseCoordComponent(
                params["olon"] ?: params["origin_lon"] ?: params["origin_lng"],
            )
            val explicitName = params["name"]?.trim()?.takeIf { it.isNotEmpty() }?.take(60)
            val target: AbrpTarget? = if (
                lat != null && lon != null &&
                lat in -90.0..90.0 && lon in -180.0..180.0 &&
                !(lat == 0.0 && lon == 0.0)
            ) {
                AbrpTarget(lat, lon, explicitName)
            } else {
                val urlPart = params["url"]?.trim()?.takeIf { it.isNotEmpty() }
                val textPart = params["text"]?.trim()?.takeIf { it.isNotEmpty() }
                val combined = when {
                    urlPart != null && textPart != null && urlPart != textPart -> "$textPart\n$urlPart"
                    else -> urlPart ?: textPart ?: params["raw"] ?: params["q"] ?: params["address"]
                }
                if (combined.isNullOrBlank()) {
                    return Triple(400, "text/plain; charset=utf-8", "ERR url veya adres yok")
                }
                AbrpShareParser.resolve(combined)?.let { resolved ->
                    if (explicitName != null && resolved.name == null) {
                        resolved.copy(name = explicitName)
                    } else {
                        resolved
                    }
                }
            }
            if (target == null) {
                return Triple(422, "text/plain; charset=utf-8", "ERR koordinat veya adres bulunamadi")
            }
            AbrpArrival.setDestination(context, target, olat, olon)
            val label = target.name ?: target.address ?: "Hedef"
            val coordsText = if (target.hasCoordinates) {
                " %.5f,%.5f".format(Locale.US, target.lat, target.lon)
            } else {
                ""
            }
            return Triple(200, "text/plain; charset=utf-8", "OK $label$coordsText")
        }

        if (method == "GET" && (path == "/" || path == "/setup" || path == "/index.html")) {
            return Triple(200, "text/html; charset=utf-8", buildSetupHtml(context, hostHeader))
        }

        return Triple(
            200,
            "text/plain; charset=utf-8",
            "MG4CPlay ABRP varis sarji\nPOST /abrp-target url=<harita paylasim linki>\nPOST /abrp-clear\n",
        )
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun buildSetupHtml(context: Context, hostHeader: String?): String {
        val host = hostHeader?.takeIf { it.isNotBlank() } ?: "${primaryAddress()}:$PORT"
        val shareUrl = "http://$host/abrp-target"
        val socText = Mg4Vehicle.snapshot()?.batteryPercent?.let { "%${it.roundToInt()}" } ?: "Okunuyor / Bağlantı bekleniyor"
        val linkedText = if (AbrpArrivalSettings.linked(context)) {
            "Bağlı (ABRP hesabınız kullanılıyor)"
        } else {
            "Bağlı değil (Varsayılan MG4 profiliyle çalışır)"
        }
        val dest = AbrpArrivalSettings.destination(context)
        val destText = dest?.let { it.name ?: it.address ?: "%.5f, %.5f".format(Locale.US, it.lat, it.lon) } ?: "Yok"
        val badgeText = AbrpArrival.badgeText(AbrpArrival.state) ?: "Hesaplanmadı"
        val errHtml = AbrpArrival.lastError?.let {
            "<p class='warn'>⚠ ${escapeHtml(it)}</p>"
        }.orEmpty()

        return """
            <!doctype html>
            <html lang="tr">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <title>MG4CPlay · ABRP Varış Şarjı Kurulumu</title>
              <style>
                body{margin:0;padding:18px;font-family:-apple-system,BlinkMacSystemFont,sans-serif;background:#0c111b;color:#f1f5fc;line-height:1.45}
                .card{background:#151e2c;border:1px solid #2a384b;border-radius:16px;padding:16px;margin-bottom:14px}
                h1{font-size:20px;margin:0 0 12px}
                h2{font-size:16px;margin:0 0 8px;color:#a6c8ff}
                .url{background:#0c111b;border:1px solid #2a384b;border-radius:10px;padding:10px;font-family:monospace;font-size:13px;word-break:break-all;margin:8px 0}
                button,input{width:100%;box-sizing:border-box;border-radius:10px;border:none;font-size:15px}
                input{background:#0c111b;color:#fff;border:1px solid #2a384b;padding:12px;margin:8px 0}
                button{background:#a6c8ff;color:#0c111b;font-weight:600;padding:12px;margin-top:6px;cursor:pointer}
                button.sec{background:#243247;color:#f1f5fc}
                ol{margin:6px 0 0 18px;padding:0}
                li{margin:6px 0;font-size:14px;color:#d6e0ef}
                .meta{font-size:14px;color:#a8b6ca;margin:4px 0}
                .warn{color:#ffb4a9;font-size:13px;margin:6px 0 0}
                .ok{color:#9ef0ba;font-size:14px;margin-top:8px}
              </style>
            </head>
            <body>
              <h1>⚡ MG4CPlay · ABRP Varış Şarjı</h1>
              <div class="card">
                <h2>Anlık Durum</h2>
                <div class="meta"><b>Sunucu:</b> ✅ Bağlı</div>
                <div class="meta"><b>Araç Bataryası:</b> ${escapeHtml(socText)}</div>
                <div class="meta"><b>ABRP Hesabı:</b> ${escapeHtml(linkedText)}</div>
                <div class="meta"><b>Aktif Hedef:</b> ${escapeHtml(destText)}</div>
                <div class="meta"><b>Hesaplanan Varış:</b> ${escapeHtml(badgeText)}</div>
                $errHtml
              </div>
              <div class="card">
                <h2>1. Paylaşım Adresi</h2>
                <div class="url" id="surl">${escapeHtml(shareUrl)}</div>
                <button onclick="copyUrl()">Paylaşım Adresini Kopyala</button>
                <div id="cp" class="meta"></div>
              </div>
              <div class="card">
                <h2>2. iPhone Kestirmesi (Tek Seferlik)</h2>
                <ol>
                  <li>iPhone'da <b>Kestirmeler</b> uygulamasını açın ve <b>+</b> ile yeni kestirme oluşturun (adı örn. <b>MG4 Varış Şarjı</b>).</li>
                  <li>Üstteki ⓘ / ok menüsünden <b>Paylaşma Sayfasında Göster</b>'i açın; türleri <b>URL'ler, Konumlar, Metin</b> seçin.</li>
                  <li><b>URL'nin İçeriğini Al</b> eylemini ekleyin ve üstteki adresi yapıştırın.</li>
                  <li><b>Daha Fazla Göster &gt; Yöntem: POST</b> seçin.</li>
                  <li><b>İstek Gövdesi: Form</b> (veya JSON) yapın, alan adını <b>url</b>, değerini <b>Kestirme Girişi</b> seçin.</li>
                </ol>
                <div class="meta" style="margin-top:8px">Artık Yandex Haritalar, Google Maps ve Apple Harita'da <b>Paylaş → MG4 Varış Şarjı</b> dediğinizde CarPlay ekranında varış şarjı görünür.</div>
              </div>
              <div class="card">
                <h2>3. Hemen Test Et</h2>
                <input id="inp" placeholder="Harita linki veya adres (örn. Ankara, AŞTİ)">
                <button onclick="sendTest()">Hedefi Araca Gönder</button>
                <button class="sec" onclick="clearDest()">Hedefi Temizle</button>
                <div id="res" class="ok"></div>
              </div>
              <script>
                function copyUrl(){
                  var t=document.getElementById('surl').innerText;
                  if(navigator.clipboard){navigator.clipboard.writeText(t).then(function(){document.getElementById('cp').innerText='Kopyalandı!';}).catch(fallbackCopy);}
                  else{fallbackCopy();}
                  function fallbackCopy(){
                    var a=document.createElement('textarea');a.value=t;document.body.appendChild(a);a.select();
                    try{document.execCommand('copy');document.getElementById('cp').innerText='Kopyalandı!';}
                    catch(e){document.getElementById('cp').innerText='Adresi basılı tutup kopyalayın.';}
                    document.body.removeChild(a);
                  }
                }
                function sendTest(){
                  var v=document.getElementById('inp').value.trim();
                  if(!v)return;
                  document.getElementById('res').innerText='Gönderiliyor...';
                  fetch('/abrp-target',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'url='+encodeURIComponent(v)})
                    .then(function(r){return r.text().then(function(tx){document.getElementById('res').innerText=r.status+': '+tx;});})
                    .catch(function(e){document.getElementById('res').innerText='Hata: '+e;});
                }
                function clearDest(){
                  fetch('/abrp-clear',{method:'POST'})
                    .then(function(r){return r.text().then(function(tx){document.getElementById('res').innerText=tx;});});
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
