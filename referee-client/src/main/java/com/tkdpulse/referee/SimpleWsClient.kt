package com.tkdpulse.referee

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors

class SimpleWsClient(
    private val host: String,
    private val port: Int,
    private val onOpen: () -> Unit,
    private val onMessage: (String) -> Unit,
    private val onClose: () -> Unit
) {
    @Volatile private var running = false
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private val writeLock = Any()
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val rng = SecureRandom()

    fun connect() {
        running = true
        ioExecutor.execute {
            while (running) {
                try {
                    val s = Socket()
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(host, port), 3500)
                    socket = s
                    val inp = BufferedInputStream(s.getInputStream())
                    val out = s.getOutputStream()
                    output = out

                    val keyBytes = ByteArray(16)
                    rng.nextBytes(keyBytes)
                    val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
                    val req = "GET / HTTP/1.1
" +
                        "Host: $host:$port
" +
                        "Upgrade: websocket
" +
                        "Connection: Upgrade
" +
                        "Sec-WebSocket-Key: $wsKey
" +
                        "Sec-WebSocket-Version: 13

"
                    out.write(req.toByteArray(Charsets.UTF_8))
                    out.flush()

                    // Consume HTTP 101 response header
                    val hdr = readHeader(inp)
                    if (hdr == null || !hdr.contains("101")) {
                        s.close()
                        throw RuntimeException("Handshake failed")
                    }

                    onOpen()
                    readLoop(inp)
                } catch (_: Exception) {
                } finally {
                    try { socket?.close() } catch (_: Exception) {}
                    output = null
                    onClose()
                }
                if (running) {
                    try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                }
            }
        }
    }

    fun send(text: String) {
        sendExecutor.execute {
            try {
                val out = output ?: return@execute
                val frame = encodeMaskedFrame(text)
                synchronized(writeLock) {
                    out.write(frame)
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun close() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        ioExecutor.shutdownNow()
        sendExecutor.shutdownNow()
    }

    private fun readHeader(inp: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var m = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (buf.size() < 8192) {
            val b = inp.read()
            if (b == -1) return null
            buf.write(b)
            m = if (b.toByte() == end[m]) m + 1 else if (b == 13) 1 else 0
            if (m == 4) return String(buf.toByteArray(), Charsets.UTF_8)
        }
        return null
    }

    private fun readExact(inp: InputStream, count: Int): ByteArray? {
        val arr = ByteArray(count)
        var r = 0
        while (r < count) {
            val n = inp.read(arr, r, count - r)
            if (n == -1) return null
            r += n
        }
        return arr
    }

    private fun readLoop(inp: InputStream) {
        while (running) {
            val head = readExact(inp, 2) ?: break
            val opcode = head[0].toInt() and 0x0F
            val masked = (head[1].toInt() and 0x80) != 0
            var len = (head[1].toInt() and 0x7F).toLong()
            if (len == 126L) {
                val e = readExact(inp, 2) ?: break
                len = (((e[0].toInt() and 0xFF) shl 8) or (e[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                val e = readExact(inp, 8) ?: break
                len = 0L
                for (i in 0..7) len = (len shl 8) or (e[i].toInt() and 0xFF).toLong()
            }
            val mask = if (masked) readExact(inp, 4) ?: break else null
            if (len > 2_097_152L) break
            val payload = readExact(inp, len.toInt()) ?: break
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            when (opcode) {
                0x8 -> break
                0x1 -> onMessage(String(payload, Charsets.UTF_8))
            }
        }
    }

    private fun encodeMaskedFrame(text: String): ByteArray {
        val payload = text.toByteArray(Charsets.UTF_8)
        val mask = ByteArray(4)
        rng.nextBytes(mask)
        val out = ByteArrayOutputStream(payload.size + 14)
        out.write(0x81)
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size < 65536 -> {
                out.write(0x80 or 126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                val l = payload.size.toLong()
                for (i in 7 downTo 0) out.write(((l shr (i * 8)) and 0xFF).toInt())
            }
        }
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i % 4].toInt())
        }
        return out.toByteArray()
    }
}
