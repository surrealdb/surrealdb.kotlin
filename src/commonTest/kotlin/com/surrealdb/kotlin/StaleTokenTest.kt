package com.surrealdb.kotlin

import com.surrealdb.kotlin.error.SurrealAuthenticationException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A token the server rejects (it expired, or the server restarted) must not stop the sign-in
 * that replaces it. SurrealDB answers any HTTP request carrying such a token with 401, even a
 * `signin`, so the SDK must not send the old token with the calls that replace it.
 */
class StaleTokenTest {

    /** Accepts every request, except one carrying the token "expired", which gets SurrealDB's 401. */
    private class Server {
        val calls = mutableListOf<Pair<String, String?>>()

        val engine = MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val method = Json.parseToJsonElement(body).jsonObject["method"]!!.jsonPrimitive.content
            val auth = request.headers[HttpHeaders.Authorization]
            calls += method to auth
            if (auth == "Bearer expired") {
                respond("The token has expired", HttpStatusCode.Unauthorized)
            } else {
                respond(
                    content = """{"id":"1","result":"fresh"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }

        fun client(autoAuthenticate: Boolean = false) = SurrealClient(
            SurrealClientConfig(
                url = "http://localhost:8000",
                autoConnect = false,
                autoAuthenticate = autoAuthenticate,
                credentialProvider = { SurrealAuthInput.SignIn(buildJsonObject { put("user", JsonPrimitive("ada")) }) },
                httpClientFactory = { _ -> HttpClient(engine) },
            ),
        )
    }

    @Test
    fun `a rejected token is reported as an authentication failure`() = runTest {
        val server = Server()
        val client = server.client()
        client.authenticate("expired")

        assertFailsWith<SurrealAuthenticationException> { client.query("RETURN 1") }
    }

    @Test
    fun `signin replaces a rejected token`() = runTest {
        val server = Server()
        val client = server.client()
        client.authenticate("expired")

        client.signin(buildJsonObject { put("user", JsonPrimitive("ada")) })
        client.query("RETURN 1")

        assertEquals("fresh", client.accessToken())
        assertEquals("signin" to null, server.calls[server.calls.size - 2])
        assertEquals("query" to "Bearer fresh", server.calls.last())
    }

    @Test
    fun `automatic sign-in replaces a rejected token`() = runTest {
        val server = Server()
        val client = server.client(autoAuthenticate = true)
        client.authenticate("expired")

        client.query("RETURN 1")

        assertEquals(
            listOf("query" to "Bearer expired", "signin" to null, "query" to "Bearer fresh"),
            server.calls.drop(1),
        )
    }

    @Test
    fun `calls that replace or clear the session's auth do not send the old token`() = runTest {
        val server = Server()
        val client = server.client()
        val calls = listOf<suspend SurrealClient.() -> Unit>(
            { signup(buildJsonObject { put("user", JsonPrimitive("ada")) }) },
            { authenticate("other") },
            { invalidate() },
            { reset() },
        )

        for (call in calls) {
            client.authenticate("expired")
            client.call()
        }

        val replacing = server.calls.filterIndexed { i, _ -> i % 2 == 1 }.map { it.first }
        assertEquals(listOf("signup", "authenticate", "invalidate", "reset"), replacing)
        assertEquals(listOf<String?>(null), server.calls.map { it.second }.distinct())
    }
}
