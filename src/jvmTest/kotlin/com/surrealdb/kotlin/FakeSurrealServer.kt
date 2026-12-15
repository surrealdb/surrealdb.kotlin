package com.surrealdb.kotlin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A SurrealDB stand-in for WebSocket tests, so a test can drop the connection or hold back a
 * reply, which a real server cannot be made to do. It speaks just enough of RFC 6455 for the
 * SDK: unfragmented text frames, and a close frame.
 *
 * [reply] answers each request with its `result`, or with null to send no reply at all.
 */
internal class FakeSurrealServer(
    private val reply: Connection.(request: JsonObject) -> JsonElement?,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val url = "ws://127.0.0.1:${server.localPort}"
    val connections = CopyOnWriteArrayList<Connection>()

    init {
        thread(isDaemon = true, name = "fake-surreal-accept") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val connection = Connection(socket)
                connections += connection
                thread(isDaemon = true, name = "fake-surreal-conn") { connection.serve() }
            }
        }
    }

    override fun close() {
        server.close()
        connections.forEach { it.drop() }
    }

    inner class Connection(private val socket: Socket) {
        /** The method of every request this connection received, in order. */
        val methods = CopyOnWriteArrayList<String>()
        private val output: OutputStream = socket.getOutputStream()

        /** Closes the TCP connection without a close frame, as a network failure does. */
        fun drop() {
            runCatching { socket.close() }
        }

        internal fun serve() {
            runCatching {
                val input = DataInputStream(socket.getInputStream())
                handshake(input)
                while (true) {
                    val text = readTextFrame(input) ?: break
                    val request = Json.parseToJsonElement(text).jsonObject
                    methods += request["method"]!!.jsonPrimitive.content
                    reply(request)?.let { result ->
                        send(
                            buildJsonObject {
                                put("id", request["id"]!!)
                                put("result", result)
                            }.toString()
                        )
                    }
                }
            }
            drop()
        }

        private fun handshake(input: DataInputStream) {
            var key = ""
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) key = line.substringAfter(':').trim()
            }
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray()),
            )
            output.write(
                (
                    "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    ).toByteArray(),
            )
            output.flush()
        }

        private fun readLine(input: DataInputStream): String {
            val line = StringBuilder()
            while (true) {
                val c = input.readByte().toInt().toChar()
                if (c == '\n') return line.toString().trimEnd('\r')
                line.append(c)
            }
        }

        // Returns null on a close frame. Client frames are always masked.
        private fun readTextFrame(input: DataInputStream): String? {
            while (true) {
                val opcode = input.readUnsignedByte() and 0x0F
                val second = input.readUnsignedByte()
                val length = when (val short = second and 0x7F) {
                    126 -> input.readUnsignedShort().toLong()
                    127 -> input.readLong()
                    else -> short.toLong()
                }
                val mask = ByteArray(4).also { input.readFully(it) }
                val payload = ByteArray(length.toInt()).also { input.readFully(it) }
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (opcode) {
                    0x1 -> return payload.decodeToString()
                    0x8 -> return null
                    else -> continue
                }
            }
        }

        @Synchronized
        fun send(text: String) {
            val payload = text.toByteArray()
            output.write(0x81)
            when {
                payload.size < 126 -> output.write(payload.size)
                payload.size < 65_536 -> {
                    output.write(126)
                    output.write(payload.size shr 8)
                    output.write(payload.size and 0xFF)
                }
                else -> {
                    output.write(127)
                    for (shift in 56 downTo 0 step 8) output.write((payload.size.toLong() shr shift).toInt() and 0xFF)
                }
            }
            output.write(payload)
            output.flush()
        }
    }

    private companion object {
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}

/** A `query` result holding one successful statement. */
internal fun okQuery(result: JsonElement): JsonElement =
    kotlinx.serialization.json.buildJsonArray {
        add(
            buildJsonObject {
                put("status", JsonPrimitive("OK"))
                put("result", result)
            }
        )
    }
