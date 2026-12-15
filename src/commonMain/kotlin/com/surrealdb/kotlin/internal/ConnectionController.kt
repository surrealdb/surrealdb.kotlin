package com.surrealdb.kotlin.internal

import com.surrealdb.kotlin.SurrealClientConfig
import com.surrealdb.kotlin.engine.HttpEngine
import com.surrealdb.kotlin.engine.SessionSnapshot
import com.surrealdb.kotlin.engine.SurrealConnectionEvent
import com.surrealdb.kotlin.engine.SurrealEngine
import com.surrealdb.kotlin.engine.SurrealFeature
import com.surrealdb.kotlin.engine.WebSocketEngine
import com.surrealdb.kotlin.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.live.LiveQuerySubscription
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonElement

internal class MutableSessionState {
    var namespace: String? = null
    var database: String? = null
    var accessToken: String? = null
    var refreshToken: String? = null
    var variables: MutableMap<String, JsonElement> = mutableMapOf()
    var renewalJob: Job? = null
}

internal class ConnectionController(
    val config: SurrealClientConfig,
) : AutoCloseable {
    private val ownsHttpClient = config.httpClientFactory == null
    private val httpClient: HttpClient = config.httpClientFactory?.invoke(config) ?: defaultHttpClient(config)
    private val codec = SurrealCodec(config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val engine: SurrealEngine = when {
        isWsUrl(config.url) -> WebSocketEngine(config, httpClient, codec, scope)
        else -> HttpEngine(config, httpClient, codec)
    }

    val features: Set<SurrealFeature> get() = engine.features
    val events: SharedFlow<SurrealConnectionEvent> get() = engine.events

    private val sessionsMutex = Mutex()
    private val sessions = mutableMapOf<String, MutableSessionState>()

    @OptIn(ExperimentalUuidApi::class)
    private fun newSessionId(): String = Uuid.random().toString()

    val rootSessionId: String = newSessionId()

    init {
        sessions[rootSessionId] = MutableSessionState()
        if (config.autoConnect) {
            scope.launch { engine.start() }
        }
    }

    suspend fun connect() {
        engine.start()
    }

    suspend fun newSession(): String {
        val id = newSessionId()
        sessionsMutex.withLock { sessions[id] = MutableSessionState() }
        return id
    }

    suspend fun removeSession(sessionId: String) {
        if (sessionId == rootSessionId) return
        sessionsMutex.withLock {
            sessions.remove(sessionId)?.renewalJob?.cancel()
        }
    }

    fun supports(feature: SurrealFeature): Boolean = feature in engine.features

    // ── Typed protocol passthroughs ──────────────────────────────────────────

    suspend fun health(sessionId: String): JsonElement =
        engine.health(snapshot(sessionId))

    suspend fun version(sessionId: String): JsonElement =
        engine.version(snapshot(sessionId))

    suspend fun use(sessionId: String, namespace: String, database: String): JsonElement =
        engine.use(namespace, database, snapshot(sessionId))

    suspend fun signup(sessionId: String, params: kotlinx.serialization.json.JsonObject): JsonElement =
        engine.signup(params, withoutToken(sessionId))

    suspend fun signin(sessionId: String, params: kotlinx.serialization.json.JsonObject): JsonElement =
        engine.signin(params, withoutToken(sessionId))

    suspend fun authenticate(sessionId: String, token: String): JsonElement =
        engine.authenticate(token, withoutToken(sessionId))

    suspend fun refresh(sessionId: String, tokens: kotlinx.serialization.json.JsonObject): JsonElement =
        engine.refresh(tokens, snapshot(sessionId))

    suspend fun invalidate(sessionId: String): JsonElement =
        engine.invalidate(withoutToken(sessionId))

    suspend fun reset(sessionId: String): JsonElement =
        engine.reset(withoutToken(sessionId))

    // The calls above replace or clear the session's auth, so its token is not sent with them. A
    // token the server now rejects (it expired, or the server restarted) would otherwise fail
    // them too: HTTP answers 401, and the WebSocket re-authenticates with it first.
    private suspend fun withoutToken(sessionId: String): SessionSnapshot = snapshot(sessionId).copy(token = null)

    suspend fun query(
        sessionId: String,
        sql: String,
        vars: kotlinx.serialization.json.JsonObject?,
        txn: String? = null,
    ): JsonElement {
        val snap = snapshot(sessionId)
        // Session variables live here, not on the server: an HTTP request runs in a fresh server
        // session, and over WebSocket every SDK session shares one. A query's own vars win.
        val merged = if (snap.variables.isEmpty()) vars else kotlinx.serialization.json.JsonObject(snap.variables + vars.orEmpty())
        return engine.query(sql, merged, snap, txn)
    }

    // ── Client-side transactions ─────────────────────────────────────────────

    private fun requireTransactionSupport() {
        if (SurrealFeature.Transactions !in engine.features) {
            throw SurrealFeatureNotSupportedException(
                "Transactions are not supported by the active engine — use a ws:// or wss:// URL"
            )
        }
    }

    suspend fun begin(sessionId: String): String {
        requireTransactionSupport()
        return engine.begin(snapshot(sessionId))
    }

    suspend fun commit(sessionId: String, txnId: String) {
        requireTransactionSupport()
        engine.commit(txnId, snapshot(sessionId))
    }

    suspend fun cancel(sessionId: String, txnId: String) {
        requireTransactionSupport()
        engine.cancel(txnId, snapshot(sessionId))
    }

    suspend fun live(sessionId: String, table: String, diff: Boolean?): LiveQuerySubscription {
        if (SurrealFeature.LiveQueries !in engine.features) {
            throw SurrealFeatureNotSupportedException(
                "Live queries are not supported by the active engine — use a ws:// or wss:// URL"
            )
        }
        return engine.liveQuery(table, diff, snapshot(sessionId))
    }

    suspend fun kill(sessionId: String, liveQueryId: String): JsonElement =
        engine.kill(liveQueryId, snapshot(sessionId))

    suspend fun snapshot(sessionId: String): SessionSnapshot = sessionsMutex.withLock {
        val s = sessions[sessionId] ?: error("Unknown session $sessionId")
        SessionSnapshot(
            token = s.accessToken,
            namespace = s.namespace,
            database = s.database,
            variables = s.variables.toMap(),
        )
    }

    suspend fun update(sessionId: String, block: MutableSessionState.() -> Unit) {
        sessionsMutex.withLock {
            sessions[sessionId]?.block()
        }
    }

    /**
     * Schedule JWT renewal for a session: cancels any existing renewal job and
     * schedules a new one based on the access token's `exp` claim.
     */
    suspend fun scheduleRenewal(sessionId: String, onRenew: suspend () -> Unit) {
        sessionsMutex.withLock {
            val s = sessions[sessionId] ?: return@withLock
            s.renewalJob?.cancel()
            val token = s.accessToken ?: return@withLock
            val expiryMs = parseJwtExpiryMillis(token) ?: return@withLock
            val now = Clock.System.now().toEpochMilliseconds()
            val fireAt = expiryMs - config.tokenRenewalLeadMillis
            val delayMs = (fireAt - now).coerceAtLeast(0)
            s.renewalJob = scope.launch {
                kotlinx.coroutines.delay(delayMs)
                try {
                    onRenew()
                } catch (cause: kotlinx.coroutines.CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    engine.publishEvent(SurrealConnectionEvent.Error(cause))
                }
            }
        }
    }

    override fun close() {
        scope.launch {
            sessionsMutex.withLock {
                sessions.values.forEach { it.renewalJob?.cancel() }
                sessions.clear()
            }
            engine.close()
            if (ownsHttpClient) httpClient.close()
            scope.cancel()
        }
    }

    private fun defaultHttpClient(config: SurrealClientConfig): HttpClient = HttpClient {
        install(WebSockets)
        install(HttpTimeout) {
            // 0 means no limit; HttpTimeout would otherwise fall back to the engine's own default.
            val limit = config.requestTimeoutMillis.takeIf { it > 0 }
            requestTimeoutMillis = limit ?: HttpTimeout.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = limit ?: HttpTimeout.INFINITE_TIMEOUT_MS
            connectTimeoutMillis = limit ?: 30_000
        }
        expectSuccess = false
    }
}

