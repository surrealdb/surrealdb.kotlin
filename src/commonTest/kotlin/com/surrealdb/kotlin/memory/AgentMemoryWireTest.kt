package com.surrealdb.kotlin.memory

import com.surrealdb.kotlin.memory.model.MemoryCategory
import com.surrealdb.kotlin.memory.model.ResultKind
import com.surrealdb.kotlin.memory.model.Tier
import com.surrealdb.kotlin.memory.model.Triple
import com.surrealdb.kotlin.memory.model.TripleEntity
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Request and response shapes checked against the server's OpenAPI spec (as the JavaScript SDK uses it). */
class AgentMemoryWireTest {

    private fun client(body: String, record: MutableList<HttpRequestData> = mutableListOf()) =
        AgentMemory(
            "ctx", "sk", "https://api.memory.dev",
            httpClient = HttpClient(
                MockEngine { request ->
                    record += request
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            ),
        )

    @Test
    fun listsReadTheObjectShapeTheServerSends() = runTest {
        val body = """{"principals":[{"displayName":"Bot","id":"bot","kind":"agent"}],"page":{"hasMore":false}}"""
        assertEquals("bot", client(body).principals.list().single().id)
    }

    @Test
    fun documentListsUseTheServersParameterNamesAndPageMeta() = runTest {
        val record = mutableListOf<HttpRequestData>()
        val page = client("""{"documents":[],"page":{"hasMore":true,"nextCursor":"c2"}}""", record)
            .documents.list(mimeType = "application/pdf", pageSize = 5)

        assertEquals("c2", page.page?.nextCursor)
        val parameters = record.single().url.parameters
        assertEquals("application/pdf", parameters["mimeType"])
        assertEquals("5", parameters["pageSize"])
    }

    @Test
    fun tripleAndEnumsUseTheServersNames() {
        val json = defaultAgentMemoryJson
        val triple = Triple(TripleEntity("Ada", "person"), "likes", "tea", memoryCategory = MemoryCategory.IDENTITY)
        assertTrue("\"memory_category\":\"identity\"" in json.encodeToString(Triple.serializer(), triple))
        assertEquals(Tier.ESCALATED, json.decodeFromString(Tier.serializer(), "\"escalated\""))
        assertEquals(ResultKind.TURN, json.decodeFromString(ResultKind.serializer(), "\"turn\""))
        assertEquals(ResultKind.ACTION, json.decodeFromString(ResultKind.serializer(), "\"action\""))
    }

    @Test
    fun aStatusNoSubclassCoversIsNotAServerError() {
        assertIs<AgentMemoryHttpException>(errorFromResponse(409, null, emptyMap()))
        assertIs<AgentMemoryHttpException>(errorFromResponse(415, null, emptyMap()))
        assertIs<AgentMemoryServerException>(errorFromResponse(503, null, emptyMap()))
    }

    @Test
    fun anUnexpectedBodyIsAnAgentMemoryException() = runTest {
        assertFailsWith<AgentMemoryTransportException> { client("""{"unexpected":true}""").documents.get("doc:1") }
    }
}
