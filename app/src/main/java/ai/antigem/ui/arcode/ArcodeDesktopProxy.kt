package ai.antigem.ui.arcode

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Local loopback HTTP server that ports the bundled Arcode Desktop renderer to Android.
 *
 * Responsibilities:
 *  1. Serves the bundled renderer (`assets/arcode-ui`) on `http://127.0.0.1:<port>`.
 *  2. Injects the preload/RPC shim into `index.html` (and every SPA route).
 *  3. Proxies `/api` (HTTP + SSE) and WebSocket upgrades to the authenticated bridge relay,
 *     adding the framed auth header the relay expects.
 *  4. Implements the license gate and `/auth/connect` pairing natively (prefs-backed).
 */
class ArcodeDesktopProxy(
    private val context: Context,
    requestedPort: Int = PREFERRED_PORT,
) {
    val port: Int = bindPort(requestedPort)

    private val appContext = context.applicationContext
    private val serverSocket: ServerSocket
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "arcode-proxy").apply { isDaemon = true }
    }

    private var running = true

    init {
        serverSocket = ServerSocket()
        serverSocket.reuseAddress = true
        serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        executor.execute { acceptLoop() }
        Log.i(TAG, "Arcode desktop proxy listening on http://127.0.0.1:$port")
    }

    val baseUrl: String get() = "http://127.0.0.1:$port"

    fun stop() {
        running = false
        runCatching { serverSocket.close() }
        executor.shutdownNow()
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                serverSocket.accept()
            } catch (e: Exception) {
                if (running) Log.w(TAG, "accept failed", e)
                break
            }
            executor.execute { handle(socket) }
        }
    }

    // ------------------------------------------------------------------ request parsing

    private class Request(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            val body = readBody(input, headers)
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val request = Request(method, path, query, headers, body)

            when {
                request.path == "/__arcode/preload.js" -> serveAsset(socket, "$SHIM_DIR/preload.js")
                request.path.startsWith("/__arcode/license") -> serveLicense(socket, request)
                request.path == "/auth/connect" || request.path.startsWith("/auth/connect/") ->
                    serveAuthConnect(socket, request)
                // Upgrade must be checked first: websocket traffic also arrives under /api/*.
                isWebSocketUpgrade(request) -> proxyWebSocket(socket, request)
                request.path.startsWith("/api/") -> proxyHttp(socket, request)
                else -> serveAsset(socket, assetPathFor(request.path))
            }
        } catch (e: Exception) {
            Log.w(TAG, "request failed", e)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun isWebSocketUpgrade(r: Request): Boolean =
        r.headers["upgrade"]?.equals("websocket", ignoreCase = true) == true

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("ISO-8859-1")
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length <= 0) return ByteArray(0)
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n <= 0) break
            read += n
        }
        return data
    }

    // ------------------------------------------------------------------ static assets

    private fun assetPathFor(path: String): String {
        val clean = path.trimStart('/')
        if (clean.isEmpty()) return "index.html"
        if (clean.contains("..")) return "index.html"
        // SPA fallback: extensionless paths render the app shell
        val hasExtension = clean.substringAfterLast('/', "").contains('.')
        return if (hasExtension) clean else "index.html"
    }

    private fun serveAsset(socket: Socket, assetPath: String) {
        val stream = runCatching { appContext.assets.open("$ASSET_ROOT/$assetPath") }.getOrNull()
        if (stream == null) {
            writeSimple(socket, 404, "Not Found", "text/plain; charset=utf-8")
            return
        }
        stream.use {
            val bytes = it.readBytes()
            val isHtml = assetPath.endsWith(".html", ignoreCase = true)
            val payload = if (isHtml) injectShim(String(bytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8) else bytes
            writeResponse(socket, 200, "OK", mimeOf(assetPath), payload)
        }
    }

    /**
     * The preload shim must run before the renderer module, so it is inserted right after head.
     */
    private fun injectShim(html: String): String {
        if (html.contains(SHIM_TAG)) return html
        val tag = "$SHIM_TAG\n"
        val headIdx = html.indexOf("<head")
        if (headIdx >= 0) {
            val closeIdx = html.indexOf('>', headIdx)
            if (closeIdx > 0) {
                return html.substring(0, closeIdx + 1) + "\n" + tag + html.substring(closeIdx + 1)
            }
        }
        return tag + html
    }

    private fun mimeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html; charset=utf-8"
        "js", "mjs" -> "application/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json", "map" -> "application/json; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "ico" -> "image/x-icon"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "wasm" -> "application/wasm"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    // ------------------------------------------------------------------ license gate + pairing

    private fun serveLicense(socket: Socket, request: Request) {
        val prefs = appContext.getSharedPreferences(LICENSE_PREFS, Context.MODE_PRIVATE)
        val action = request.path.substringAfterLast('/')
        val result = JSONObject()
        when (action) {
            "status" -> {
                result.put("activated", prefs.getBoolean(KEY_ACTIVATED, false))
                result.put("skipped", prefs.getBoolean(KEY_SKIPPED, false))
                result.put("key", prefs.getString(KEY_LICENSE, ""))
            }
            "activate" -> {
                val payload = runCatching { JSONObject(String(request.body, Charsets.UTF_8)) }.getOrElse { JSONObject() }
                val key = payload.optString("key", "").trim()
                val valid = isValidLicenseKey(key)
                if (valid) {
                    prefs.edit().putBoolean(KEY_ACTIVATED, true).putBoolean(KEY_SKIPPED, false)
                        .putString(KEY_LICENSE, key).apply()
                }
                result.put("ok", valid)
            }
            "skip" -> {
                prefs.edit().putBoolean(KEY_SKIPPED, true).apply()
                result.put("ok", true)
            }
            "pairing" -> {
                val code = newPairingCode()
                prefs.edit().putString(KEY_PAIRING, code).apply()
                result.put("code", code)
            }
            "connect" -> {
                val payload = runCatching { JSONObject(String(request.body, Charsets.UTF_8)) }.getOrElse { JSONObject() }
                val code = payload.optString("code", "").trim().uppercase()
                val expected = prefs.getString(KEY_PAIRING, "").orEmpty().uppercase()
                val ok = code.isNotEmpty() && expected.isNotEmpty() && code == expected
                if (ok) {
                    prefs.edit().putBoolean(KEY_ACTIVATED, true).putBoolean(KEY_SKIPPED, false)
                        .putString(KEY_LICENSE, code).apply()
                }
                result.put("ok", ok)
            }
            else -> {
                writeSimple(socket, 404, "Not Found", "application/json")
                return
            }
        }
        writeResponse(socket, 200, "OK", "application/json; charset=utf-8", result.toString().toByteArray())
    }

    /** Renders the pairing page: shows a code and lets the user submit one. */
    private fun serveAuthConnect(socket: Socket, request: Request) {
        val code = request.path.removePrefix("/auth/connect/").removePrefix("/auth/connect").trim('/')
        if (code.isNotEmpty()) {
            val prefs = appContext.getSharedPreferences(LICENSE_PREFS, Context.MODE_PRIVATE)
            val expected = prefs.getString(KEY_PAIRING, "").orEmpty().uppercase()
            val ok = expected.isNotEmpty() && code.uppercase() == expected
            if (ok) {
                prefs.edit().putBoolean(KEY_ACTIVATED, true).putBoolean(KEY_SKIPPED, false)
                    .putString(KEY_LICENSE, code).apply()
            }
            writeResponse(
                socket, if (ok) 200 else 400, if (ok) "OK" else "Bad Request",
                "application/json; charset=utf-8",
                JSONObject().put("ok", ok).toString().toByteArray(),
            )
            return
        }
        val prefs = appContext.getSharedPreferences(LICENSE_PREFS, Context.MODE_PRIVATE)
        val pairing = prefs.getString(KEY_PAIRING, "").orEmpty().ifEmpty {
            newPairingCode().also { prefs.edit().putString(KEY_PAIRING, it).apply() }
        }
        val html = """
            <!doctype html><meta charset="utf-8"><title>Arcode pairing</title>
            <body style="font-family:sans-serif;padding:24px">
            <h2>Pair this device</h2>
            <p>Enter this code in Arcode → Settings → Pairing:</p>
            <pre style="font-size:24px;letter-spacing:2px">$pairing</pre>
            </body>
        """.trimIndent()
        writeResponse(socket, 200, "OK", "text/html; charset=utf-8", html.toByteArray())
    }

    private fun newPairingCode(): String {
        val charset = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = java.security.SecureRandom()
        return buildString {
            repeat(PAIRING_LENGTH) { append(charset[random.nextInt(charset.length)]) }
        }
    }

    private fun isValidLicenseKey(key: String): Boolean {
        val cleaned = key.replace("-", "").replace(" ", "").trim()
        return cleaned.length >= MIN_LICENSE_LENGTH && cleaned.all { it.isLetterOrDigit() }
    }

    // ------------------------------------------------------------------ HTTP proxy to bridge

    private fun proxyHttp(socket: Socket, request: Request) {
        val bridge = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        if (bridge.isEmpty()) {
            writeSimple(socket, 503, "Bridge unavailable", "text/plain; charset=utf-8")
            return
        }
        val upstreamPath = "/api/opencode/x" + request.path.removePrefix("/api")
        Log.d(TAG, "proxy ${request.method} $upstreamPath")
        val uri = java.net.URI(bridge)
        val host = uri.host ?: "127.0.0.1"
        val port = if (uri.port > 0) uri.port else 80

        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(host, port), 15_000)
            val out = upstream.getOutputStream()
            val header = buildString {
                append("${request.method} $upstreamPath")
                if (request.query.isNotEmpty()) append("?").append(request.query)
                append(" HTTP/1.1\r\n")
                append("Host: $host:$port\r\n")
                append("${AuthPreferences.currentFramedHeader}: true\r\n")
                AuthPreferences.edgeHeader()?.let { (k, v) -> append("$k: $v\r\n") }
                request.headers.forEach { (k, v) ->
                    if (k !in HOP_HEADERS && k != "host" && k != "content-length" &&
                        k != "authorization" && k != "cookie" && !k.startsWith("x-ag")
                    ) {
                        append("$k: $v\r\n")
                    }
                }
                append("Connection: close\r\n")
                if (request.body.isNotEmpty()) append("Content-Length: ${request.body.size}\r\n")
                append("\r\n")
            }
            out.write(header.toByteArray(Charsets.ISO_8859_1))
            if (request.body.isNotEmpty()) out.write(request.body)
            out.flush()

            // Copy the upstream response verbatim: status line, headers and streamed body (SSE friendly).
            val responseInput = upstream.getInputStream()
            val sink = socket.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = responseInput.read(buffer)
                if (n < 0) break
                sink.write(buffer, 0, n)
                sink.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "proxy failed", e)
            runCatching { writeSimple(socket, 502, "Bad Gateway", "text/plain; charset=utf-8") }
        } finally {
            runCatching { upstream.close() }
        }
    }

    // ------------------------------------------------------------------ WebSocket proxy

    private fun proxyWebSocket(socket: Socket, request: Request) {
        val bridge = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        val uri = java.net.URI(bridge)
        val host = uri.host ?: "127.0.0.1"
        val port = if (uri.port > 0) uri.port else 80
        val upstreamPath = "/api/opencode/x" + request.path.removePrefix("/api")

        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(host, port), 15_000)
            val out = upstream.getOutputStream()
            val handshake = buildString {
                append("GET $upstreamPath")
                if (request.query.isNotEmpty()) append("?").append(request.query)
                append(" HTTP/1.1\r\n")
                append("Host: $host:$port\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(request.headers["sec-websocket-key"] ?: "").append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("${AuthPreferences.currentFramedHeader}: true\r\n")
                AuthPreferences.edgeHeader()?.let { (k, v) -> append("$k: $v\r\n") }
                request.headers["sec-websocket-protocol"]?.let { append("Sec-WebSocket-Protocol: $it\r\n") }
                append("\r\n")
            }
            out.write(handshake.toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val clientIn = socket.getInputStream()
            val clientOut = socket.getOutputStream()
            val upstreamIn = upstream.getInputStream()

            // Relay the upstream 101 (or error) response first.
            val head = ByteArrayOutputStream()
            while (true) {
                val b = upstreamIn.read()
                if (b < 0) break
                head.write(b)
                if (head.size() >= 4) {
                    val tail = head.toString("ISO-8859-1").takeLast(4)
                    if (tail == "\r\n\r\n") break
                }
            }
            clientOut.write(head.toByteArray())
            clientOut.flush()
            if (!head.toString("ISO-8859-1").startsWith("HTTP/1.1 101")) {
                Log.w(TAG, "websocket upgrade rejected: ${head.toString("ISO-8859-1").lineSequence().firstOrNull()}")
                return
            }

            val up = Thread {
                runCatching {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = clientIn.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        out.flush()
                    }
                }
                runCatching { upstream.close() }
            }.apply { isDaemon = true }

            val down = Thread {
                runCatching {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = upstreamIn.read(buf)
                        if (n < 0) break
                        clientOut.write(buf, 0, n)
                        clientOut.flush()
                    }
                }
                runCatching { socket.close() }
            }.apply { isDaemon = true }

            up.start()
            down.start()
            up.join()
            down.join()
        } catch (e: Exception) {
            Log.w(TAG, "websocket proxy failed", e)
        } finally {
            runCatching { upstream.close() }
        }
    }

    // ------------------------------------------------------------------ response helpers

    private fun writeSimple(socket: Socket, status: Int, text: String, type: String) {
        writeResponse(socket, status, text, type, text.toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(socket: Socket, status: Int, reason: String, type: String, body: ByteArray) {
        val out: OutputStream = socket.getOutputStream()
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $type\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "ArcodeDesktopProxy"
        private const val ASSET_ROOT = "arcode-ui"

        // AAPT2's default ignoreAssetsPattern skips directories starting with '_', so the shim
        // cannot live in "__arcode": it would be dropped from the APK at packaging time.
        private const val SHIM_DIR = "arcode-shim"
        private const val SHIM_URL = "/__arcode/preload.js"
        private const val PREFERRED_PORT = 8080
        private const val PAIRING_LENGTH = 12
        private const val MIN_LICENSE_LENGTH = 16

        private const val LICENSE_PREFS = "arcode_license"
        private const val KEY_ACTIVATED = "activated"
        private const val KEY_SKIPPED = "skipped"
        private const val KEY_LICENSE = "license_key"
        private const val KEY_PAIRING = "pairing_code"

        // No `defer`: the shim must define window.electron before the renderer module evaluates.
        private const val SHIM_TAG = """<script type="text/javascript" src="$SHIM_URL"></script>"""

        private val HOP_HEADERS = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "content-length", "host",
        )

        /** Prefer a stable port (WebView origin storage survives restarts), fall back to any free one. */
        private fun bindPort(preferred: Int): Int {
            for (candidate in intArrayOf(preferred, preferred + 1, 0)) {
                try {
                    ServerSocket().use { probe ->
                        probe.reuseAddress = true
                        probe.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidate))
                        return probe.localPort
                    }
                } catch (_: Exception) {
                    // try the next candidate
                }
            }
            throw IllegalStateException("No loopback port available for the Arcode proxy")
        }
    }
}
