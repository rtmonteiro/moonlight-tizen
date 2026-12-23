package com.moonlight.tizen.installer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

data class SamsungAuthInfo(
    val accessToken: String,
    val userId: String,
    val email: String
)

class SamsungAuthServer {
    companion object {
        const val PORT = 4794
        const val AUTH_URL =
            "https://account.samsung.com/mobile/account/check.do?serviceID=v285zxnl3h&actionID=StartOAuth2&accessToken=Y&redirect_uri=http://localhost:$PORT/signin/callback"

        private fun parseQuery(query: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val parts = pair.split('=', limit = 2)
                val k = try { URLDecoder.decode(parts[0], "UTF-8") } catch (_: Exception) { parts[0] }
                val v = if (parts.size > 1) {
                    try { URLDecoder.decode(parts[1], "UTF-8") } catch (_: Exception) { parts[1] }
                } else ""
                if (k.isNotEmpty() && k !in out) out[k] = v
            }
            return out
        }

        private fun parseAccessMap(raw: String?): Map<String, String>? {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return null
            try {
                val obj = JSONObject(s)
                val map = LinkedHashMap<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = obj.optString(k)
                }
                return map
            } catch (_: Exception) {
            }
            return parseQuery(s).takeIf { it.isNotEmpty() }
        }

        private fun extractInfo(target: String, body: String): Map<String, String>? {
            val q = parseQuery(target.substringAfter('?', ""))
            parseAccessMap(q["code"] ?: q["accessInfo"])?.let { return it }
            if (!(q["access_token"] ?: q["accessToken"]).isNullOrEmpty()) return q
            val form = parseQuery(body)
            return parseAccessMap(form["code"] ?: form["accessInfo"]) ?: form
        }

        private fun htmlPage(done: Boolean): String = """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Moonlight Samsung Login</title>
<style>
body{margin:0;min-height:100vh;background:#0b0f17;color:#f3f6fc;font-family:system-ui,-apple-system,sans-serif;display:grid;place-items:center;padding:20px}
.card{max-width:460px;width:100%;background:#141b26;border:1px solid #273244;border-radius:16px;padding:28px;text-align:center}
.dot{display:inline-block;width:10px;height:10px;border-radius:50%;background:${if (done) "#34d399" else "#4ea1ff"};margin-right:8px}
h1{font-size:22px;margin:14px 0 8px}p{color:#9ba7b8;line-height:1.5;margin:0}
</style></head><body><div class="card">
<div><span class="dot"></span><strong>Moonlight Tizen Installer</strong></div>
<h1>${if (done) "Samsung Authorization Complete" else "Waiting for Samsung"}</h1>
<p>${if (done) "You can close this tab and return to Moonlight Tizen Installer. Certificate generation is continuing automatically." else "Please finish signing in to your Samsung account."}</p>
</div></body></html>"""
    }

    private val result = CompletableDeferred<SamsungAuthInfo>()
    private val servers = mutableListOf<ServerSocket>()

    suspend fun waitForCallback(onReady: () -> Unit): SamsungAuthInfo {
        for (addr in listOf("127.0.0.1", "::1")) {
            try {
                val server = ServerSocket(PORT, 16, InetAddress.getByName(addr)).apply { reuseAddress = true }
                servers.add(server)
                Thread({ acceptLoop(server) }, "samsung-auth-$addr").apply { isDaemon = true }.start()
            } catch (_: Exception) {
            }
        }
        if (servers.isEmpty()) {
            throw InstallerException("Unable to bind local Samsung OAuth callback on port $PORT.")
        }
        try {
            onReady()
            return withTimeout(5 * 60 * 1000L) { result.await() }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            throw InstallerException("Samsung login timed out after 5 minutes.")
        } finally {
            Thread {
                try { Thread.sleep(1000) } catch (_: Exception) {}
                close()
            }.start()
        }
    }

    fun close() {
        servers.forEach { try { it.close() } catch (_: Exception) {} }
        servers.clear()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: Exception) { return }
            Thread({ handleClient(socket) }, "samsung-auth-client").apply { isDaemon = true }.start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use {
            it.soTimeout = 15_000
            val input = it.getInputStream()
            val data = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var headerEnd = -1
            var contentLength = 0
            while (true) {
                val n = try { input.read(buf) } catch (_: Exception) { -1 }
                if (n < 0) break
                data.write(buf, 0, n)
                val raw = data.toString("ISO-8859-1")
                if (headerEnd < 0) {
                    headerEnd = raw.indexOf("\r\n\r\n")
                    if (headerEnd >= 0) {
                        val clMatch = Regex("""content-length:\s*(\d+)""", RegexOption.IGNORE_CASE).find(raw.substring(0, headerEnd))
                        contentLength = clMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    }
                }
                if (headerEnd >= 0 && data.size() >= headerEnd + 4 + contentLength) break
            }

            val raw = data.toString("ISO-8859-1")
            val firstLine = raw.substringBefore("\r\n")
            val target = firstLine.split(' ').getOrNull(1).orEmpty()
            val body = if (headerEnd >= 0) raw.substring(headerEnd + 4) else ""
            val info = extractInfo(target, body)
            val token = info?.get("access_token") ?: info?.get("accessToken") ?: ""
            val userId = info?.get("userId") ?: info?.get("user_id") ?: ""
            val email = info?.get("inputEmailID") ?: info?.get("email") ?: userId

            val done = token.isNotEmpty() && userId.isNotEmpty()
            val html = htmlPage(done).toByteArray(Charsets.UTF_8)
            val response = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: text/html; charset=utf-8\r\n")
                append("Content-Length: ${html.size}\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.UTF_8) + html

            try {
                it.getOutputStream().write(response)
                it.getOutputStream().flush()
            } catch (_: Exception) {
            }

            if (done && !result.isCompleted) {
                result.complete(SamsungAuthInfo(token, userId, email))
            }
        }
    }
}
