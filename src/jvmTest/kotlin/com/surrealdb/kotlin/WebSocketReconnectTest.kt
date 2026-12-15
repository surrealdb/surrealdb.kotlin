package com.surrealdb.kotlin

import com.surrealdb.kotlin.engine.ReconnectConfig
import com.surrealdb.kotlin.error.SurrealTransportException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean

/** WebSocket behaviour a real server cannot be made to show: a reply lost with the connection. */
class WebSocketReconnectTest {
    private val root = buildJsonObject {
        put("user", JsonPrimitive("root"))
        put("pass", JsonPrimitive("secret"))
    }

    private fun method(request: kotlinx.serialization.json.JsonObject) = request["method"]!!.jsonPrimitive.content

    @Test
    fun `a request whose reply was lost is sent again once its session is restored`(): Unit = runBlocking {
        val firstQuery = AtomicBoolean(true)
        FakeSurrealServer { request ->
            when (method(request)) {
                "signin" -> JsonPrimitive("token-a")
                // The connection drops while the first query waits for its reply.
                "query" -> if (firstQuery.getAndSet(false)) null.also { drop() } else okQuery(JsonPrimitive("done"))
                else -> JsonNull
            }
        }.use { server ->
            val client = SurrealClient(
                SurrealClientConfig(url = server.url, reconnect = ReconnectConfig(initialDelayMillis = 10))
            )
            try {
                client.signin(root)
                client.use("shop", "main")

                val result = withTimeout(10_000) { client.query("RETURN 1") }

                assertEquals(okQuery(JsonPrimitive("done")), result)
                // A fresh socket has no auth, namespace or database: they must come before the query.
                assertEquals(listOf("authenticate", "use", "query"), server.connections[1].methods.toList())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a request waiting for its reply fails when the client will not reconnect`(): Unit = runBlocking {
        FakeSurrealServer { request ->
            if (method(request) == "query") null.also { drop() } else JsonNull
        }.use { server ->
            val client = SurrealClient(
                SurrealClientConfig(url = server.url, reconnect = ReconnectConfig(enabled = false))
            )
            try {
                assertThrows<SurrealTransportException> {
                    runBlocking { withTimeout(10_000) { client.query("RETURN 1") } }
                }
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a live notification reaches its subscription`(): Unit = runBlocking {
        FakeSurrealServer { request ->
            if (method(request) == "live") JsonPrimitive("lq-1") else JsonNull
        }.use { server ->
            val client = SurrealClient(SurrealClientConfig(url = server.url))
            try {
                val sub = client.live("person")
                server.connections.single().send(
                    """{"result":{"action":"CREATE","id":"lq-1","result":{"id":"person:ada","name":"Ada"}}}""",
                )

                val event = withTimeout(10_000) { sub.events.first() }

                assertEquals("lq-1", sub.id)
                assertEquals("CREATE", event.action)
                assertEquals(
                    "Ada",
                    event.result.let { it as kotlinx.serialization.json.JsonObject }["name"]!!.jsonPrimitive.content
                )
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a live query ends with an error when the connection drops`(): Unit = runBlocking {
        FakeSurrealServer { request ->
            if (method(request) == "live") JsonPrimitive("lq-1") else JsonNull
        }.use { server ->
            val client = SurrealClient(
                SurrealClientConfig(url = server.url, reconnect = ReconnectConfig(initialDelayMillis = 10))
            )
            try {
                val sub = client.live("person")
                server.connections.single().drop()

                assertThrows<SurrealTransportException> {
                    runBlocking { withTimeout(10_000) { sub.events.collect { } } }
                }
            } finally {
                client.close()
            }
        }
    }
}
