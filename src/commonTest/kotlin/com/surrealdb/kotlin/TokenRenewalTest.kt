package com.surrealdb.kotlin

import com.surrealdb.kotlin.engine.SurrealConnectionEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class TokenRenewalTest {

    @Test
    fun `renewal exchanges the token pair over the refresh RPC`() = runTest {
        val expiring = jwt(exp = 1) // already expired, so renewal runs at once
        val renewed = jwt(exp = 4_102_444_800) // 2100, so renewal is not scheduled again
        val sentPair = CompletableDeferred<JsonObject>()
        val client = client { method, params ->
            when (method) {
                "signin" -> """{"access":"$expiring","refresh":"r1"}"""
                "refresh" -> {
                    sentPair.complete(params[0].jsonObject)
                    """{"access":"$renewed","refresh":"r2"}"""
                }
                else -> "null"
            }
        }

        client.signin(buildJsonObject { put("user", JsonPrimitive("root")) })

        val pair = realTime { sentPair.await() }
        assertEquals(expiring, pair["access"]?.jsonPrimitive?.content)
        assertEquals("r1", pair["refresh"]?.jsonPrimitive?.content)
        realTime { while (client.accessToken() != renewed) delay(10) }
        client.close()
    }

    @Test
    fun `a failed renewal is published as an error event`() = runTest {
        val client = client { method, _ ->
            when (method) {
                "signin" -> """{"access":"${jwt(exp = 1)}","refresh":"spent"}"""
                else -> null // refresh fails
            }
        }

        client.signin(buildJsonObject { put("user", JsonPrimitive("root")) })

        val event = realTime { client.connectionEvents.first { it is SurrealConnectionEvent.Error } }
        assertEquals("refresh refused", (event as SurrealConnectionEvent.Error).cause.message)
        client.close()
    }

    /** Serves each RPC from [answer]: a JSON result, or null for an error response. */
    private fun client(answer: (method: String, params: List<kotlinx.serialization.json.JsonElement>) -> String?): SurrealClient {
        val engine = MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val rpc = json.parseToJsonElement(body).jsonObject
            val method = rpc["method"]!!.jsonPrimitive.content
            val result = answer(method, rpc["params"]?.jsonArray.orEmpty())
            respond(
                content = if (result != null) """{"id":"1","result":$result}"""
                else """{"id":"1","error":{"code":-32000,"message":"refresh refused"}}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        return SurrealClient(
            SurrealClientConfig(
                url = "http://localhost:8000",
                autoConnect = false,
                httpClientFactory = { _ -> HttpClient(engine) },
            ),
        )
    }

    // Renewal runs on the client's own dispatcher, outside runTest's virtual time.
    private suspend fun <T> realTime(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeout(5_000) { block() } }

    @OptIn(ExperimentalEncodingApi::class)
    private fun jwt(exp: Long): String {
        fun part(text: String) = Base64.UrlSafe.encode(text.encodeToByteArray()).trimEnd('=')
        return "${part("""{"alg":"HS256"}""")}.${part("""{"exp":$exp}""")}.${part("sig")}"
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
