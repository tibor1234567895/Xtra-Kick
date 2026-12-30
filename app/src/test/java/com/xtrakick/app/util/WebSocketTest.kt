package com.xtrakick.app.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.Inflater

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class WebSocketTest {
    @Test
    fun outgoingCompressedMessagesCanBeDecodedByOnePersistentInflater() = runBlocking {
        val socket = socket(byteArrayOf())
        val output = ByteArrayOutputStream()
        WebSocket::class.java.getDeclaredField("socket").apply { isAccessible = true; set(socket, Socket()) }
        WebSocket::class.java.getDeclaredField("outputStream").apply { isAccessible = true; set(socket, output) }
        WebSocket::class.java.getDeclaredField("useCompression").apply { isAccessible = true; set(socket, true) }
        val inflater = Inflater(true)
        try {
            for (message in listOf("hello ".repeat(2000), "different ".repeat(2000))) {
                output.reset()
                socket.write(message)
                val frame = ByteBuffer.wrap(output.toByteArray())
                assertEquals(0xc1, frame.get().toInt() and 0xff)
                val sizeByte = frame.get().toInt() and 0x7f
                val size = when (sizeByte) {
                    126 -> frame.short.toInt() and 0xffff
                    127 -> frame.long.toInt()
                    else -> sizeByte
                }
                val mask = ByteArray(4).also(frame::get)
                val compressed = ByteArray(size) { (frame.get().toInt() xor mask[it % 4].toInt()).toByte() }
                inflater.setInput(compressed + byteArrayOf(0, 0, -1, -1))
                val decoded = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (!inflater.needsInput()) {
                    val count = inflater.inflate(buffer)
                    decoded.write(buffer, 0, count)
                }
                assertEquals(message, decoded.toString("UTF-8"))
            }
        } finally {
            inflater.end()
        }
    }

    @Test
    fun handshakeReaderLeavesFirstFrameUntouched() {
        val input = ByteArrayInputStream("Upgrade: websocket\r\n\r\n".toByteArray() + byteArrayOf(0x81.toByte()))
        assertEquals("Upgrade: websocket", WebSocket.readHandshakeLine(input))
        assertEquals("", WebSocket.readHandshakeLine(input))
        assertEquals(129, input.read())
    }

    @Test
    fun compressedMessageCanSpanFrames() = runBlocking {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val compressed = try {
            deflater.setInput("hello hello hello".toByteArray())
            val buffer = ByteArray(100)
            val size = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
            buffer.copyOf(size - 4)
        } finally {
            deflater.end()
        }
        val split = compressed.size / 2
        val frames = byteArrayOf(0x41, split.toByte()) + compressed.copyOfRange(0, split) +
            byteArrayOf(0x80.toByte(), (compressed.size - split).toByte()) + compressed.copyOfRange(split, compressed.size)
        val messages = mutableListOf<String>()
        val socket = socket(frames, messages)
        WebSocket::class.java.getDeclaredField("useCompression").apply { isAccessible = true; set(socket, true) }
        socket.readNextFrame()
        socket.readNextFrame()
        assertEquals(listOf("hello hello hello"), messages)
    }

    private fun socket(bytes: ByteArray, messages: MutableList<String> = mutableListOf()): WebSocket {
        val socket = WebSocket("wss://example.com", null, object : WebSocket.Listener {
            override suspend fun onMessage(webSocket: WebSocket, message: String) {
                messages.add(message)
            }
        })
        WebSocket::class.java.getDeclaredField("dataInputStream").apply {
            isAccessible = true
            set(socket, java.io.DataInputStream(ByteArrayInputStream(bytes)))
        }
        return socket
    }

    @Test
    fun rejectsOversizedLengthBeforeAllocatingPayload() {
        val frame = byteArrayOf(0x81.toByte(), 127) + ByteBuffer.allocate(8).putLong(1L shl 32).array()
        assertThrows(IOException::class.java) { runBlocking { socket(frame).readNextFrame() } }
    }

    @Test
    fun rejectsTruncatedLength() {
        assertThrows(EOFException::class.java) {
            runBlocking { socket(byteArrayOf(0x81.toByte(), 126, 0)).readNextFrame() }
        }
    }

    @Test
    fun rejectsTruncatedPayload() {
        assertThrows(EOFException::class.java) {
            runBlocking { socket(byteArrayOf(0x81.toByte(), 3, 65)).readNextFrame() }
        }
    }

    @Test
    fun rejectsMaskedServerFrame() {
        assertThrows(IOException::class.java) {
            runBlocking { socket(byteArrayOf(0x81.toByte(), 0x80.toByte())).readNextFrame() }
        }
    }

    @Test
    fun deliversFragmentedTextOnce() = runBlocking {
        val messages = mutableListOf<String>()
        val socket = socket(byteArrayOf(1, 1, 65, 0x80.toByte(), 1, 66), messages)
        socket.readNextFrame()
        assertEquals(emptyList<String>(), messages)
        socket.readNextFrame()
        assertEquals(listOf("AB"), messages)
    }

    @Test
    fun emptyAndOneByteCloseFramesEchoEmptyPayload() = runBlocking {
        for (incoming in listOf(byteArrayOf(0x88.toByte(), 0x00), byteArrayOf(0x88.toByte(), 0x01, 0x42))) {
            val output = ByteArrayOutputStream()
            val rawSocket = Socket()
            val ws = socket(incoming)
            WebSocket::class.java.getDeclaredField("socket").apply { isAccessible = true; set(ws, rawSocket) }
            WebSocket::class.java.getDeclaredField("outputStream").apply { isAccessible = true; set(ws, output) }
            assertTrue(ws.readNextFrame())
            assertEquals(6, output.toByteArray().size)
            assertTrue(rawSocket.isClosed)
        }
    }

    @Test
    fun disconnectClosesSocketWhenCancelledDuringGraceDelay() = runBlocking {
        val output = ByteArrayOutputStream()
        val rawSocket = Socket()
        val ws = socket(byteArrayOf())
        WebSocket::class.java.getDeclaredField("socket").apply { isAccessible = true; set(ws, rawSocket) }
        WebSocket::class.java.getDeclaredField("outputStream").apply { isAccessible = true; set(ws, output) }

        val disconnectJob = async { ws.disconnect() }
        var waitedMs = 0L
        while (output.size() == 0 && waitedMs < 1_000L) {
            delay(10)
            waitedMs += 10
        }
        disconnectJob.cancelAndJoin()
        assertTrue(disconnectJob.isCancelled)
        assertTrue(rawSocket.isClosed)
    }

    @Test
    fun installSocketAfterDisconnectImmediatelyClosesSocket() = runBlocking {
        val ws = socket(byteArrayOf())
        ws.disconnect()
        val lateSocket = Socket()
        val install = WebSocket::class.java.getDeclaredMethod("installSocket", Socket::class.java).apply {
            isAccessible = true
        }
        install.invoke(ws, lateSocket)
        assertTrue(lateSocket.isClosed)
    }

    @Test
    fun reconnectClosesCurrentSocketWithoutMarkingDisconnected() = runBlocking {
        val ws = socket(byteArrayOf())
        val firstSocket = Socket()
        val secondSocket = Socket()
        val install = WebSocket::class.java.getDeclaredMethod("installSocket", Socket::class.java).apply {
            isAccessible = true
        }
        install.invoke(ws, firstSocket)
        ws.reconnect()
        assertTrue(firstSocket.isClosed)
        install.invoke(ws, secondSocket)
        assertTrue(!secondSocket.isClosed)
        ws.disconnect()
        assertTrue(secondSocket.isClosed)
    }

    @Test
    fun startReconnectsAfterReconnectAndExitsCleanlyOnDisconnect() = runBlocking {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverJob = launch(Dispatchers.IO) {
            repeat(2) {
                val client = server.accept()
                launch(Dispatchers.IO) {
                    client.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        var key = ""
                        generateSequence { reader.readLine() }
                            .takeWhile { it.isNotEmpty() }
                            .forEach { line ->
                                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                                    key = line.substringAfter(":").trim()
                                }
                            }
                        val digest = MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                        val accept = Base64.getEncoder().encodeToString(digest)
                        s.getOutputStream().write(
                            ("HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
                        )
                        s.getOutputStream().flush()
                        val _ = runCatching { s.getInputStream().readBytes() }
                    }
                }
            }
        }
        val connectCount = AtomicInteger(0)
        val disconnectCallbacks = AtomicInteger(0)
        val disconnectReturnedAtMs = AtomicLong(0L)
        val ws = WebSocket(
            url = "ws://127.0.0.1:${server.localPort}/test",
            trustManager = null,
            listener = object : WebSocket.Listener {
                override suspend fun onConnect(webSocket: WebSocket) {
                    if (connectCount.incrementAndGet() == 1) {
                        webSocket.reconnect()
                    } else {
                        webSocket.disconnect()
                        disconnectReturnedAtMs.set(System.currentTimeMillis())
                    }
                }

                override suspend fun onDisconnect(webSocket: WebSocket, message: String, fullMsg: String?) {
                    disconnectCallbacks.incrementAndGet()
                }
            },
        )
        try {
            val startJob = launch(Dispatchers.IO) { ws.start() }
            withTimeout(10_000L) {
                startJob.join()
            }
            val exitLagMs = System.currentTimeMillis() - disconnectReturnedAtMs.get()
            assertEquals(2, connectCount.get())
            assertEquals(0, disconnectCallbacks.get())
            assertTrue("Expected immediate exit after disconnect(), took ${exitLagMs}ms", exitLagMs < 1_000L)
        } finally {
            server.close()
            serverJob.cancelAndJoin()
        }
    }
}
