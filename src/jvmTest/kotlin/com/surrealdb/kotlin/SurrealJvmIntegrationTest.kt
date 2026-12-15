package com.surrealdb.kotlin

import com.surrealdb.kotlin.engine.SurrealConnectionEvent
import com.surrealdb.kotlin.engine.SurrealFeature
import com.surrealdb.kotlin.query.RecordId
import com.surrealdb.kotlin.query.RecordIdRange
import com.surrealdb.kotlin.query.Table
import kotlinx.coroutines.flow.firstOrNull
import com.surrealdb.kotlin.error.SurrealAuthenticationException
import com.surrealdb.kotlin.error.SurrealRpcException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class SurrealJvmIntegrationTest {
    @Test
    fun `runs full rpc and live integration flow`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val endpoint = System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000"

        val client = SurrealClient(SurrealClientConfig(url = endpoint))
        try {
            // The HTTP engine advertises no optional features.
            assertTrue(client.features.isEmpty())

            client.signin(
                buildJsonObject {
                    put("user", JsonPrimitive("root"))
                    put("pass", JsonPrimitive("root"))
                },
            )
            client.use("main", "main")
            client.ping()
            client.version()
            assertNotNull(client.auth())

            client.query("DEFINE TABLE person SCHEMALESS")
            client.query("DEFINE TABLE likes SCHEMALESS")

            // Each CRUD builder compiles to a `query` RPC carrying SurrealQL.
            client.create(RecordId("person", "chiru"))
                .content(buildJsonObject {
                    put("name", JsonPrimitive("Chiru"))
                    put("age", JsonPrimitive(30))
                })
                .await()

            client.insert(
                Table("person"),
                buildJsonArray {
                    add(buildJsonObject {
                        put("id", JsonPrimitive("person:ada"))
                        put("name", JsonPrimitive("Ada"))
                    })
                },
            ).await()

            client.upsert(RecordId("person", "chiru"))
                .content(buildJsonObject {
                    put("name", JsonPrimitive("Chiru B"))
                    put("age", JsonPrimitive(31))
                })
                .await()

            client.update(RecordId("person", "chiru"))
                .content(buildJsonObject { put("name", JsonPrimitive("Chiru C")) })
                .await()

            client.merge(
                RecordId("person", "chiru"),
                buildJsonObject { put("active", JsonPrimitive(true)) },
            ).await()

            client.patch(
                RecordId("person", "chiru"),
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("op", JsonPrimitive("replace"))
                            put("path", JsonPrimitive("/name"))
                            put("value", JsonPrimitive("Chiru D"))
                        },
                    ),
                ),
            ).await()

            client.relate(
                RecordId("person", "chiru"),
                Table("likes"),
                RecordId("person", "ada"),
            )
                .content(buildJsonObject { put("strength", JsonPrimitive("high")) })
                .await()

            client.`let`("tb", JsonPrimitive("person"))
            val queryResult = client.query("SELECT * FROM type::table(\$tb)")
            assertTrue(queryResult.jsonArray.isNotEmpty())
            client.unset("tb")

            // Multi-session — sessionB shares the connection but has independent state
            val sessionB = client.newSession()
            sessionB.signin(
                buildJsonObject {
                    put("user", JsonPrimitive("root"))
                    put("pass", JsonPrimitive("root"))
                },
            )
            sessionB.use("main", "main")
            // Both sessions see the same data — compare the inner result, not the
            // outer envelope (which includes per-call timing).
            val countA = client.query("SELECT count() FROM person GROUP ALL")
                .jsonArray[0].jsonObject["result"]
            val countB = sessionB.query("SELECT count() FROM person GROUP ALL")
                .jsonArray[0].jsonObject["result"]
            assertEquals(countA.toString(), countB.toString())
            client.closeSession(sessionB)

            client.delete(RecordId("person", "chiru")).await()
            client.invalidate()
        } finally {
            client.close()
        }
    }

    @Test
    fun `client side transactions over websocket commit and cancel`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val httpEndpoint = System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000"
        val wsEndpoint = httpEndpoint.replace("http://", "ws://").replace("https://", "wss://")

        val client = SurrealClient(SurrealClientConfig(url = wsEndpoint, autoConnect = true))
        try {
            assumeTrue(client.serverMajor() >= 3, "SurrealDB 2.x has no begin or commit RPC")
            assertTrue(SurrealFeature.Transactions in client.features)

            client.signin(
                buildJsonObject {
                    put("user", JsonPrimitive("root"))
                    put("pass", JsonPrimitive("root"))
                },
            )
            client.use("main", "main")
            client.query("DEFINE TABLE tx_person SCHEMALESS")
            client.query("DELETE tx_person")

            // Commit path
            client.transaction {
                create(RecordId("tx_person", "alice"))
                    .content(buildJsonObject { put("name", JsonPrimitive("Alice")) })
                    .await()
            }
            val afterCommit = client.query("SELECT * FROM tx_person")
                .jsonArray[0].jsonObject["result"]!!.jsonArray
            assertEquals(1, afterCommit.size)

            // Cancel path — the inner exception cancels the transaction.
            val cancelled = runCatching {
                client.transaction {
                    create(RecordId("tx_person", "bob"))
                        .content(buildJsonObject { put("name", JsonPrimitive("Bob")) })
                        .await()
                    error("bail out")
                }
            }
            assertTrue(cancelled.isFailure)
            val afterCancel = client.query("SELECT * FROM tx_person")
                .jsonArray[0].jsonObject["result"]!!.jsonArray
            assertEquals(1, afterCancel.size, "cancel should have rolled back bob")

            // Explicit handle form
            val tx = client.beginTransaction()
            tx.create(RecordId("tx_person", "carol"))
                .content(buildJsonObject { put("name", JsonPrimitive("Carol")) })
                .await()
            tx.commit()
            val afterExplicit = client.query("SELECT * FROM tx_person")
                .jsonArray[0].jsonObject["result"]!!.jsonArray
            assertEquals(2, afterExplicit.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun `live queries and connection events over websocket`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val httpEndpoint = System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000"
        val wsEndpoint = httpEndpoint.replace("http://", "ws://").replace("https://", "wss://")

        val client = SurrealClient(SurrealClientConfig(url = wsEndpoint, autoConnect = true))
        try {
            assertTrue(SurrealFeature.LiveQueries in client.features)

            // Wait for the engine to publish Connected
            val firstEvent = withTimeoutOrNull(5_000) {
                client.connectionEvents.firstOrNull { it is SurrealConnectionEvent.Connected }
            }
            assertNotNull(firstEvent)

            client.signin(
                buildJsonObject {
                    put("user", JsonPrimitive("root"))
                    put("pass", JsonPrimitive("root"))
                },
            )
            client.use("main", "main")
            client.query("DEFINE TABLE live_person SCHEMALESS")

            val subscription = client.live("live_person")
            client.create(RecordId("live_person", "one"))
                .content(buildJsonObject { put("name", JsonPrimitive("Live")) })
                .await()

            val event = withTimeout(10_000) { subscription.events.first() }
            assertEquals("CREATE", event.action)

            client.kill(subscription.id)
            subscription.cancel()
            client.delete(RecordId("live_person", "one")).await()
        } finally {
            client.close()
        }
    }

    @Test
    fun `sessions sharing a websocket never run with each other's context`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val wsEndpoint = (System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000")
            .replace("http://", "ws://").replace("https://", "wss://")
        val root = buildJsonObject {
            put("user", JsonPrimitive("root"))
            put("pass", JsonPrimitive("root"))
        }

        val client = SurrealClient(SurrealClientConfig(url = wsEndpoint))
        try {
            val a = client.newSession().apply { signin(root); use("ns_a", "db_a"); `let`("who", JsonPrimitive("a")) }
            val b = client.newSession().apply { signin(root); use("ns_b", "db_b") }
            val anonymous = client.newSession()
            // 2.x sends no error `kind`, so it refuses with a plain SurrealRpcException.
            val typedErrors = client.serverMajor() >= 3

            // Before the fix, a context switch could land between another session's
            // authenticate/use and its query, so queries ran as the wrong session.
            coroutineScope {
                repeat(30) {
                    launch {
                        val result = a.query("RETURN [session::ns(), session::db(), \$who]").jsonArray[0].jsonObject["result"]
                        assertEquals("""["ns_a","db_a","a"]""", result.toString())
                    }
                    launch {
                        val result = b.query("RETURN [session::ns(), session::db(), \$who]").jsonArray[0].jsonObject["result"]
                        assertEquals("""["ns_b","db_b",null]""", result.toString())
                    }
                    launch {
                        val failure = runCatching { anonymous.query("RETURN session::ns()") }.exceptionOrNull()
                        val refused = if (typedErrors) failure is SurrealAuthenticationException
                            else failure is SurrealRpcException && "Not enough permissions" in failure.message.orEmpty()
                        assertTrue(refused, "an anonymous query ran: $failure")
                    }
                }
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `access tokens are renewed with the refresh token`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val httpEndpoint = System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000"
        val wsEndpoint = httpEndpoint.replace("http://", "ws://").replace("https://", "wss://")

        val admin = SurrealClient(SurrealClientConfig(url = httpEndpoint))
        try {
            assumeTrue(admin.serverMajor() >= 3, "SurrealDB 2.x has no refresh tokens")
            admin.signin(buildJsonObject {
                put("user", JsonPrimitive("root"))
                put("pass", JsonPrimitive("root"))
            })
            admin.query("DEFINE NAMESPACE IF NOT EXISTS renewal; USE NS renewal; DEFINE DATABASE IF NOT EXISTS renewal")
            admin.use("renewal", "renewal")
            admin.query(
                "DEFINE ACCESS OVERWRITE account ON DATABASE TYPE RECORD " +
                    "SIGNUP (CREATE user SET name = \$name) " +
                    "SIGNIN (SELECT * FROM user WHERE name = \$name) " +
                    "WITH REFRESH DURATION FOR TOKEN 10s, FOR SESSION 1h",
            )
        } finally {
            admin.close()
        }

        // The token lasts 10s; renewing 9s before it expires starts the renewal after about 1s.
        val client = SurrealClient(SurrealClientConfig(url = wsEndpoint, tokenRenewalLeadMillis = 9_000))
        try {
            client.signup(buildJsonObject {
                put("ns", JsonPrimitive("renewal"))
                put("db", JsonPrimitive("renewal"))
                put("ac", JsonPrimitive("account"))
                put("name", JsonPrimitive("ada"))
            })
            val first = client.accessToken()
            withTimeout(8_000) { while (client.accessToken() == first) delay(50) }

            // The renewed token works, and the namespace it carries is in use.
            val result = client.query("RETURN [\$access, session::ns()]").jsonArray[0].jsonObject["result"]
            assertEquals("""["account","renewal"]""", result.toString())
        } finally {
            client.close()
        }
    }

    @Test
    fun `signing in again replaces an expired token`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val httpEndpoint = System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000"
        val wsEndpoint = httpEndpoint.replace("http://", "ws://").replace("https://", "wss://")
        val ada = buildJsonObject {
            put("ns", JsonPrimitive("stale"))
            put("db", JsonPrimitive("stale"))
            put("ac", JsonPrimitive("account"))
            put("name", JsonPrimitive("ada"))
        }

        val admin = SurrealClient(SurrealClientConfig(url = httpEndpoint))
        val major = try {
            admin.signin(buildJsonObject {
                put("user", JsonPrimitive("root"))
                put("pass", JsonPrimitive("root"))
            })
            admin.query("DEFINE NAMESPACE IF NOT EXISTS stale; USE NS stale; DEFINE DATABASE IF NOT EXISTS stale")
            admin.use("stale", "stale")
            admin.query(
                "DEFINE ACCESS OVERWRITE account ON DATABASE TYPE RECORD " +
                    "SIGNIN (SELECT * FROM user WHERE name = \$name) " +
                    "DURATION FOR TOKEN 1s, FOR SESSION 1h; " +
                    "UPSERT user:ada SET name = 'ada'",
            )
            admin.serverMajor()
        } finally {
            admin.close()
        }

        suspend fun SurrealSession.access() = query("RETURN \$access").jsonArray[0].jsonObject["result"].toString()

        for (endpoint in listOf(httpEndpoint, wsEndpoint)) {
            // 2.x sends no error kind over WebSocket, so the rejection is not typed and automatic
            // sign-in cannot recognise it. HTTP answers 401 on every version.
            val typedRejection = endpoint == httpEndpoint || major >= 3
            val client = SurrealClient(
                SurrealClientConfig(
                    url = endpoint,
                    autoAuthenticate = true,
                    credentialProvider = { SurrealAuthInput.SignIn(ada) },
                ),
            )
            try {
                val manual = client.newSession()
                manual.signin(ada)
                client.signin(ada)
                delay(1_500)

                // Switching sessions makes the WebSocket send each session's token again, as a
                // reconnect does; over HTTP every request carries it. The server now rejects it.
                client.newSession().ping()
                manual.signin(ada)
                assertEquals("\"account\"", manual.access(), endpoint)

                if (typedRejection) {
                    client.newSession().ping()
                    assertEquals("\"account\"", client.access(), endpoint)
                }
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `builders reach whole tables and keys of every type`(): Unit = runBlocking {
        assumeTrue(System.getenv("SURREAL_RUN_INTEGRATION") == "true")
        val endpoint = System.getenv("SURREAL_JVM_ENDPOINT") ?: "http://127.0.0.1:8000"

        val client = SurrealClient(SurrealClientConfig(url = endpoint))
        try {
            client.signin(buildJsonObject {
                put("user", JsonPrimitive("root"))
                put("pass", JsonPrimitive("root"))
            })
            client.use("main", "main")
            client.query("CREATE target:1 SET key = 'int'; CREATE target:`1` SET key = 'string'")
            // Records are told apart by a field: 2.0 prints `target:⟨1⟩` where later versions print `target:`1``.
            suspend fun keyOf(id: Any) = client.select(id).await().jsonObject["key"]?.jsonPrimitive?.content

            // An integer key and a string key are different records.
            assertEquals("int", keyOf(RecordId("target", 1)))
            assertEquals("string", keyOf(RecordId("target", "1")))

            // A key that needs escaping, and a range, which goes into the query as escaped text.
            client.create(RecordId("target", "a`b\\c")).content(buildJsonObject { put("key", JsonPrimitive("escaped")) }).await()
            assertEquals("escaped", keyOf(RecordId("target", "a`b\\c")))
            assertEquals("[\"int\"]", client.select(RecordIdRange("target", 1, 2)).value("key").await().toString())

            // A whole table with more than one record: `ONLY` would make these fail.
            assertEquals(3, client.select(Table("target")).await().jsonArray.size)
            assertEquals(3, client.update(Table("target")).content(buildJsonObject { put("n", JsonPrimitive(3)) }).await().jsonArray.size)
        } finally {
            client.close()
        }
    }
}

/** The server's major version, from `version` (such as "surrealdb-2.7.0"), to skip what older servers lack. */
private suspend fun SurrealClient.serverMajor(): Int =
    Regex("""(\d+)\.\d+\.\d+""").find(version().toString())!!.groupValues[1].toInt()
