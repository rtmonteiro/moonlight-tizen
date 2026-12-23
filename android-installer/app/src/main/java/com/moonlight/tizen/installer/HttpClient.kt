package com.moonlight.tizen.installer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class HttpResponse(
    val status: Int,
    val body: String
) {
    val isOk: Boolean get() = status in 200..299
}

object HttpClient {
    private const val USER_AGENT = "Moonlight-Tizen-Installer/1.0"

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 10_000
    ): HttpResponse = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadFile(
        url: String,
        dest: File,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
        timeoutMs: Int = 60_000
    ): File = withContext(Dispatchers.IO) {
        dest.parentFile?.mkdirs()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw InstallerException("Download failed (HTTP $code): $err")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        onProgress?.invoke(downloaded, total)
                    }
                }
            }
            dest
        } finally {
            conn.disconnect()
        }
    }

    suspend fun postMultipart(
        url: String,
        fields: List<Pair<String, String>>,
        fileField: String,
        fileName: String,
        fileBytes: ByteArray,
        timeoutMs: Int = 30_000
    ): HttpResponse = withContext(Dispatchers.IO) {
        val boundary = "----MoonlightBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val bodyOut = ByteArrayOutputStream()
        fun writeStr(s: String) = bodyOut.write(s.toByteArray(Charsets.UTF_8))

        for ((name, value) in fields) {
            writeStr("--$boundary\r\n")
            writeStr("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
            writeStr("$value\r\n")
        }
        writeStr("--$boundary\r\n")
        writeStr("Content-Disposition: form-data; name=\"$fileField\"; filename=\"$fileName\"\r\n")
        writeStr("Content-Type: application/octet-stream\r\n\r\n")
        bodyOut.write(fileBytes)
        writeStr("\r\n--$boundary--\r\n")

        val payload = bodyOut.toByteArray()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setFixedLengthStreamingMode(payload.size)
        }
        try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }
}

class InstallerException(message: String, cause: Throwable? = null) : Exception(message, cause)
