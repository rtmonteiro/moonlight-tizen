package com.moonlight.tizen.installer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal SDB (Samsung Debug Bridge) client over TCP port 26101.
 * Uses the ADB-compatible wire framing (CNXN / OPEN / OKAY / WRTE / CLSE).
 */
class SdbClient private constructor(
    val host: String,
    private val socket: Socket
) {
    companion object {
        const val SDB_PORT = 26101
        private const val A_CNXN = 0x4e584e43 // "CNXN"
        private const val A_OPEN = 0x4e45504f // "OPEN"
        private const val A_OKAY = 0x59414b4f // "OKAY"
        private const val A_CLSE = 0x45534c43 // "CLSE"
        private const val A_WRTE = 0x45545257 // "WRTE"
        private const val VERSION = 0x01000000
        private const val MAX_PAYLOAD = 256 * 1024

        suspend fun connect(host: String, timeoutMs: Int = 8_000): SdbClient = withContext(Dispatchers.IO) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, SDB_PORT), timeoutMs)
                socket.soTimeout = 0
                val client = SdbClient(host, socket)
                client.startReader()
                client.handshake(timeoutMs.toLong())
                client
            } catch (e: Exception) {
                try { socket.close() } catch (_: Exception) {}
                throw InstallerException(
                    "Could not connect to Samsung TV at $host:$SDB_PORT. " +
                        "Make sure Developer Mode is ON, Host PC IP is set to this phone's IP, and the TV was restarted. (${e.message})",
                    e
                )
            }
        }
    }

    private data class Packet(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private class StreamState(val localId: Int) {
        @Volatile var remoteId: Int = 0
        val openSignal = CompletableDeferred<Unit>()
        var writeAck: CompletableDeferred<Unit>? = null
        val closedSignal = CompletableDeferred<Unit>()
        var onData: ((ByteArray) -> Unit)? = null
        val buffer = ByteArrayOutputStream()
    }

    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, StreamState>()
    private val cnxnSignal = CompletableDeferred<Unit>()
    private val writeLock = Any()
    @Volatile private var closed = false
    @Volatile private var maxData = 4096

    private fun startReader() {
        Thread({
            try {
                val input = socket.getInputStream()
                while (!closed) {
                    val pkt = readPacket(input) ?: break
                    handlePacket(pkt)
                }
            } catch (_: Exception) {
            } finally {
                close()
            }
        }, "sdb-reader-$host").apply { isDaemon = true }.start()
    }

    private fun readPacket(input: InputStream): Packet? {
        val header = ByteArray(24)
        if (!readFully(input, header)) return null
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        bb.int // crc32
        bb.int // magic
        val data = if (len > 0) {
            ByteArray(len).also {
                if (!readFully(input, it)) throw EOFException("Unexpected EOF in SDB payload")
            }
        } else ByteArray(0)
        return Packet(cmd, arg0, arg1, data)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) return false
            offset += n
        }
        return true
    }

    private fun handlePacket(pkt: Packet) {
        when (pkt.cmd) {
            A_CNXN -> {
                if (pkt.arg1 > 0) maxData = minOf(pkt.arg1, MAX_PAYLOAD)
                cnxnSignal.complete(Unit)
            }
            A_OKAY -> {
                val s = streams[pkt.arg1] ?: return
                if (s.remoteId == 0) {
                    s.remoteId = pkt.arg0
                    s.openSignal.complete(Unit)
                } else {
                    s.writeAck?.complete(Unit)
                }
            }
            A_WRTE -> {
                val s = streams[pkt.arg1] ?: return
                if (s.remoteId == 0) s.remoteId = pkt.arg0
                sendPacket(A_OKAY, s.localId, s.remoteId, null)
                val callback = s.onData
                if (callback != null) {
                    callback(pkt.data)
                } else {
                    synchronized(s.buffer) { s.buffer.write(pkt.data) }
                }
            }
            A_CLSE -> {
                val s = streams.remove(pkt.arg1) ?: return
                if (!s.openSignal.isCompleted) {
                    s.openSignal.completeExceptionally(InstallerException("SDB stream closed before opening"))
                }
                s.writeAck?.completeExceptionally(InstallerException("SDB stream closed"))
                s.closedSignal.complete(Unit)
            }
        }
    }

    private fun sendPacket(cmd: Int, arg0: Int, arg1: Int, data: ByteArray?) {
        val payload = data ?: ByteArray(0)
        var sum = 0
        for (b in payload) sum += (b.toInt() and 0xFF)
        val bb = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(cmd)
        bb.putInt(arg0)
        bb.putInt(arg1)
        bb.putInt(payload.size)
        bb.putInt(sum)
        bb.putInt(cmd xor -1)
        if (payload.isNotEmpty()) bb.put(payload)
        val bytes = bb.array()
        synchronized(writeLock) {
            if (closed) throw InstallerException("SDB connection closed")
            socket.getOutputStream().write(bytes)
            socket.getOutputStream().flush()
        }
    }

    private suspend fun handshake(timeoutMs: Long) {
        sendPacket(A_CNXN, VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray(Charsets.UTF_8))
        withTimeout(timeoutMs) { cnxnSignal.await() }
    }

    private suspend fun openStream(service: String, onData: ((ByteArray) -> Unit)? = null): StreamState {
        val localId = nextLocalId.getAndIncrement()
        val state = StreamState(localId).also { it.onData = onData }
        streams[localId] = state
        sendPacket(A_OPEN, localId, 0, (service + "\u0000").toByteArray(Charsets.UTF_8))
        withTimeout(10_000) { state.openSignal.await() }
        return state
    }

    private suspend fun writeStream(state: StreamState, data: ByteArray) {
        var offset = 0
        val chunkLimit = maxOf(1024, maxData)
        while (offset < data.size) {
            val end = minOf(offset + chunkLimit, data.size)
            val chunk = data.copyOfRange(offset, end)
            val ack = CompletableDeferred<Unit>()
            state.writeAck = ack
            sendPacket(A_WRTE, state.localId, state.remoteId, chunk)
            withTimeout(30_000) { ack.await() }
            offset = end
        }
    }

    private fun closeStream(state: StreamState) {
        streams.remove(state.localId)
        if (state.remoteId != 0 && !closed) {
            try { sendPacket(A_CLSE, state.localId, state.remoteId, null) } catch (_: Exception) {}
        }
    }

    suspend fun shell(
        command: String,
        timeoutMs: Long = 30_000L,
        completeRegex: Regex? = null
    ): String = withContext(Dispatchers.IO) {
        val out = ByteArrayOutputStream()
        val done = CompletableDeferred<Unit>()
        val state = openStream("shell:$command") { chunk ->
            synchronized(out) {
                out.write(chunk)
                if (completeRegex != null) {
                    val text = out.toString(Charsets.UTF_8.name())
                    if (completeRegex.containsMatchIn(text)) {
                        done.complete(Unit)
                    }
                }
            }
        }
        try {
            withTimeout(timeoutMs) {
                while (!state.closedSignal.isCompleted && !done.isCompleted) {
                    delay(50)
                }
            }
        } catch (_: Exception) {
            // Return whatever output we collected so far if timeout occurs
        } finally {
            closeStream(state)
        }
        synchronized(out) { out.toString(Charsets.UTF_8.name()) }
    }

    suspend fun pushFile(
        remotePath: String,
        bytes: ByteArray,
        onProgress: ((sent: Long, total: Long) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        val syncOut = ByteArrayOutputStream()
        val syncDone = CompletableDeferred<String>()
        val state = openStream("sync:") { chunk ->
            synchronized(syncOut) {
                syncOut.write(chunk)
                val arr = syncOut.toByteArray()
                if (arr.size >= 8) {
                    val tag = String(arr, 0, 4, Charsets.US_ASCII)
                    if (tag == "OKAY") {
                        syncDone.complete("OKAY")
                    } else if (tag == "FAIL") {
                        val msgLen = ByteBuffer.wrap(arr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        if (arr.size >= 8 + msgLen) {
                            val msg = String(arr, 8, msgLen, Charsets.UTF_8)
                            syncDone.completeExceptionally(InstallerException("SDB push failed: $msg"))
                        }
                    }
                }
            }
        }
        try {
            fun leHeader(tag: String, value: Int): ByteArray =
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    .put(tag.toByteArray(Charsets.US_ASCII))
                    .putInt(value)
                    .array()

            val spec = "$remotePath,33261".toByteArray(Charsets.UTF_8)
            writeStream(state, leHeader("SEND", spec.size) + spec)

            val total = bytes.size.toLong()
            var offset = 0
            val chunkSize = 64 * 1024
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                val len = end - offset
                val packet = ByteBuffer.allocate(8 + len).order(ByteOrder.LITTLE_ENDIAN)
                    .put("DATA".toByteArray(Charsets.US_ASCII))
                    .putInt(len)
                    .put(bytes, offset, len)
                    .array()
                writeStream(state, packet)
                offset = end
                onProgress?.invoke(offset.toLong(), total)
            }

            val mtime = (System.currentTimeMillis() / 1000L).toInt()
            writeStream(state, leHeader("DONE", mtime))
            withTimeout(30_000) { syncDone.await() }
            try { writeStream(state, leHeader("QUIT", 0)) } catch (_: Exception) {}
        } finally {
            closeStream(state)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        streams.values.forEach {
            if (!it.openSignal.isCompleted) it.openSignal.completeExceptionally(InstallerException("Connection closed"))
            it.writeAck?.completeExceptionally(InstallerException("Connection closed"))
            it.closedSignal.complete(Unit)
        }
        streams.clear()
        try { socket.close() } catch (_: Exception) {}
    }
}
