package com.surrealdb.kotlin.engine

import com.surrealdb.kotlin.SurrealClientConfig
import com.surrealdb.kotlin.error.SurrealProtocolException
import com.surrealdb.kotlin.error.SurrealTransportException
import com.surrealdb.kotlin.internal.SurrealCodec
import com.surrealdb.kotlin.internal.deriveWsEndpoint
import com.surrealdb.kotlin.internal.parseLiveNotification
import com.surrealdb.kotlin.live.LiveQuerySubscription
import com.surrealdb.kotlin.model.SurrealLiveNotification
import com.surrealdb.kotlin.model.SurrealRpcRequest
import com.surrealdb.kotlin.model.SurrealRpcResponse
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal class WebSocketEngine(
    config: SurrealClientConfig,
    httpClient: HttpClient,
    codec: SurrealCodec,
    private val scope: CoroutineScope,
) : RpcEngine(config, httpClient, codec) {

    override val features: Set<SurrealFeature> = setOf(
        SurrealFeature.LiveQueries,
        SurrealFeature.Sessions,
        SurrealFeature.Transactions,
        SurrealFeature.RefreshTokens,
    )

    private val reconnect = ReconnectContext(config.reconnect)
    private val stateMutex = Mutex()
    private var wsSession: DefaultClientWebSocketSession? = null
    private var connectLoopJob: Job? = null
    @Volatile private var terminated = false
    @Volatile private var ready = false

    // Pending RPC calls — buffered so they survive reconnects.
    private val pendingRequests = mutableMapOf<String, BufferedCall>()
    private val liveChannels = mutableMapOf<String, Channel<SurrealLiveNotification>>()

    // Every SDK session shares one server session, so each request must run under its own
    // session's token, namespace and database. The server runs a socket's requests concurrently,
    // so requests sharing the applied context may overlap, but a request needing another context
    // waits until they have all answered. `gate` is FIFO, so a waiting switch holds back newcomers.
    private val gate = Mutex()
    private val inFlightMutex = Mutex()
    private var inFlight = 0
    private var idle = CompletableDeferred(Unit)
    // False after a call that changes the server session, until the next request re-applies it.
    private var contextKnown = true
    private var appliedToken: String? = null
    private var appliedNamespace: String? = null
    private var appliedDatabase: String? = null

    @Volatile private var readyDeferred: CompletableDeferred<Unit> = CompletableDeferred()

    private data class BufferedCall(
        val request: SurrealRpcRequest,
        val deferred: CompletableDeferred<SurrealRpcResponse>,
    )

    override suspend fun start() {
        stateMutex.withLock {
            if (connectLoopJob == null && !terminated) {
                connectLoopJob = scope.launch { connectLoop() }
            }
        }
    }

    override suspend fun dispatch(
        request: SurrealRpcRequest,
        session: SessionSnapshot,
    ): SurrealRpcResponse {
        return resending { inContext(session, exclusive = request.method in CONTEXT_METHODS) { sendBuffered(request) } }
    }

    override suspend fun liveQuery(
        table: String,
        diff: Boolean?,
        session: SessionSnapshot,
    ): LiveQuerySubscription {
        val params = buildList {
            add(JsonPrimitive(table))
            if (diff != null) add(JsonPrimitive(diff))
        }
        val response = resending { inContext(session, exclusive = false) { sendBuffered(newRequest("live", params)) } }
        response.error?.let { throw mapRpcError(it) }
        val id = response.result?.jsonPrimitive?.content
            ?: throw SurrealProtocolException("Live query did not return a subscription id")

        val channel = Channel<SurrealLiveNotification>(capacity = Channel.BUFFERED)
        stateMutex.withLock { liveChannels[id] = channel }

        return LiveQuerySubscription(id = id, events = channel.receiveAsFlow()) {
            runCatching { sendBuffered(newRequest("kill", listOf(JsonPrimitive(id)))) }
            stateMutex.withLock { liveChannels.remove(id) }
            channel.close()
        }
    }

    override fun close() {
        terminated = true
        scope.launch { teardown() }
    }

    // ── Connection loop ───────────────────────────────────────────────────────

    private suspend fun connectLoop() {
        try {
            while (!terminated) {
                publishEvent(SurrealConnectionEvent.Connecting)
                val newSession = try {
                    httpClient.webSocketSession(urlString = deriveWsEndpoint(config.url))
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    publishEvent(SurrealConnectionEvent.Error(cause))
                    if (!reconnect.allowed) {
                        giveUp(SurrealTransportException("Failed to connect", cause))
                        return
                    }
                    val delayMs = reconnect.nextDelay()
                    publishEvent(SurrealConnectionEvent.Reconnecting(reconnect.attempt, delayMs))
                    delay(delayMs)
                    continue
                }

                // Like a context switch: once the old socket's requests have failed, start from the new
                // socket's empty session, so no request goes out under a context it does not have.
                gate.withLock {
                    inFlightMutex.withLock { idle }.await()
                    resetAppliedContext()
                    stateMutex.withLock { wsSession = newSession }
                }

                publishEvent(SurrealConnectionEvent.Connected)
                ready = true
                readyDeferred.complete(Unit)
                reconnect.reset()

                val cause = runCatching { readLoop(newSession) }.exceptionOrNull()
                ready = false
                readyDeferred = CompletableDeferred()

                val lost = stateMutex.withLock {
                    if (wsSession === newSession) wsSession = null
                    pendingRequests.values.toList()
                }
                lost.forEach { it.deferred.completeExceptionally(ConnectionLost(cause)) }
                // shortcut: live queries die with the socket and are not registered again, so they
                // end with an error rather than going quiet; restarting them needs P3's sessions.
                endLiveQueries(SurrealTransportException("The connection was lost, which ended this live query", cause))

                publishEvent(SurrealConnectionEvent.Disconnected)
                if (cause != null && cause !is CancellationException) {
                    publishEvent(SurrealConnectionEvent.Error(cause))
                }

                if (terminated || !reconnect.allowed) {
                    giveUp(SurrealTransportException("WebSocket terminated", cause))
                    return
                }

                val delayMs = reconnect.nextDelay()
                publishEvent(SurrealConnectionEvent.Reconnecting(reconnect.attempt, delayMs))
                delay(delayMs)
            }
        } finally {
            // Always release any awaitReady() callers so they don't hang.
            terminated = true
            ready = false
            if (!readyDeferred.isCompleted) {
                readyDeferred.completeExceptionally(SurrealTransportException("Engine terminated"))
            }
        }
    }

    private suspend fun readLoop(activeSession: DefaultClientWebSocketSession) {
        for (frame in activeSession.incoming) {
            when (frame) {
                is Frame.Text -> routeIncoming(codec.decodeWsText(frame.readText()))
                is Frame.Close -> throw SurrealTransportException("WebSocket closed by server")
                else -> Unit
            }
        }
        throw SurrealTransportException("WebSocket closed unexpectedly")
    }

    private suspend fun routeIncoming(response: SurrealRpcResponse) {
        val responseId = response.id
        if (responseId != null) {
            val pending = stateMutex.withLock { pendingRequests.remove(responseId) }
            pending?.deferred?.complete(response)
            return
        }
        val live = parseLiveNotification(response)
        if (live != null) {
            val channel = stateMutex.withLock { liveChannels[live.liveQueryId] }
            channel?.trySend(live)
        }
    }

    // ── Sending ──────────────────────────────────────────────────────────────

    private suspend fun sendBuffered(request: SurrealRpcRequest): SurrealRpcResponse {
        val deferred = CompletableDeferred<SurrealRpcResponse>()
        val call = BufferedCall(request, deferred)

        val socket = stateMutex.withLock {
            wsSession?.also { pendingRequests[request.id] = call }
        } ?: throw ConnectionLost(null)

        // A send that fails is followed by the drop, which fails the call with ConnectionLost.
        runCatching { socket.send(Frame.Text(codec.encodeWsText(request))) }

        return try {
            if (config.requestTimeoutMillis > 0) withTimeout(config.requestTimeoutMillis) { deferred.await() }
            else deferred.await()
        } finally {
            stateMutex.withLock { pendingRequests.remove(request.id) }
        }
    }

    // ── Session context ──────────────────────────────────────────────────────

    private suspend fun awaitReady() {
        if (terminated) throw SurrealTransportException("Engine has been closed")
        if (ready) return
        if (connectLoopJob == null) start()
        readyDeferred.await()
    }

    // A request the server never answered is sent again once the connection is back, through
    // inContext, so it runs under its own session's auth, namespace and database. As in the
    // JavaScript SDK, a write the server ran before the connection dropped then runs twice.
    private suspend fun <T> resending(block: suspend () -> T): T {
        while (true) {
            awaitReady()
            try {
                return block()
            } catch (_: ConnectionLost) {
                // The next pass waits for the new connection.
            }
        }
    }

    private class ConnectionLost(cause: Throwable?) : Exception("The connection was lost before the reply", cause)

    private suspend fun <T> inContext(snap: SessionSnapshot, exclusive: Boolean, block: suspend () -> T): T {
        gate.withLock {
            if (exclusive || !contextMatches(snap)) {
                inFlightMutex.withLock { idle }.await()
                applyContext(snap)
            }
            if (exclusive) {
                try {
                    return block()
                } finally {
                    contextKnown = false
                }
            }
            inFlightMutex.withLock { if (inFlight++ == 0) idle = CompletableDeferred() }
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                inFlightMutex.withLock { if (--inFlight == 0) idle.complete(Unit) }
            }
        }
    }

    private fun contextMatches(snap: SessionSnapshot): Boolean =
        contextKnown && snap.token == appliedToken &&
            snap.namespace == appliedNamespace && snap.database == appliedDatabase

    // Called with `gate` held and nothing in flight. The previous session's auth is dropped and
    // its namespace and database cleared before authenticating, because a token can set its own
    // namespace and database; the session's own are selected afterwards, if it chose any. If a
    // call fails part way, the context stays unknown and the next request applies all of it.
    // shortcut: a switch costs up to four round trips; P3 sends the session id on the wire instead.
    private suspend fun applyContext(snap: SessionSnapshot) {
        val clean = contextKnown && appliedToken == null && appliedNamespace == null && appliedDatabase == null
        contextKnown = false
        if (!clean) {
            send(newRequest("invalidate", emptyList()))
            send(newRequest("use", listOf(JsonNull, JsonNull)))
        }
        if (snap.token != null) send(newRequest("authenticate", listOf(JsonPrimitive(snap.token))))
        if (snap.namespace != null || snap.database != null) {
            send(newRequest("use", listOf(JsonPrimitive(snap.namespace), JsonPrimitive(snap.database))))
        }
        appliedToken = snap.token
        appliedNamespace = snap.namespace
        appliedDatabase = snap.database
        contextKnown = true
    }

    private suspend fun send(request: SurrealRpcRequest) {
        sendBuffered(request).error?.let { throw mapRpcError(it) }
    }

    // A new socket has a fresh server session: no token, namespace or database.
    private fun resetAppliedContext() {
        contextKnown = true
        appliedToken = null
        appliedNamespace = null
        appliedDatabase = null
    }

    private companion object {
        // Methods that change the server session's token, namespace or database.
        val CONTEXT_METHODS = setOf("use", "signin", "signup", "authenticate", "refresh", "invalidate", "reset")
    }

    // ── Cleanup ──────────────────────────────────────────────────────────────

    // Requests waiting to be sent again get the reason too, rather than the bare "Engine terminated".
    private suspend fun giveUp(cause: SurrealTransportException) {
        readyDeferred.completeExceptionally(cause)
        failAllPending(cause)
    }

    private suspend fun failAllPending(cause: SurrealTransportException) {
        val pending: List<BufferedCall>
        val channels: List<Channel<SurrealLiveNotification>>

        stateMutex.withLock {
            pending = pendingRequests.values.toList()
            channels = liveChannels.values.toList()
            pendingRequests.clear()
            liveChannels.clear()
        }

        pending.forEach { it.deferred.completeExceptionally(cause) }
        channels.forEach { it.close(cause) }
    }

    private suspend fun endLiveQueries(cause: SurrealTransportException) {
        val channels = stateMutex.withLock { liveChannels.values.toList().also { liveChannels.clear() } }
        channels.forEach { it.close(cause) }
    }

    private suspend fun teardown() {
        terminated = true
        connectLoopJob?.cancel()
        val (sessionToClose, channelsToClose) = stateMutex.withLock {
            val s = wsSession
            val ch = liveChannels.values.toList()
            pendingRequests.values.forEach {
                it.deferred.completeExceptionally(SurrealTransportException("Engine closed"))
            }
            pendingRequests.clear()
            liveChannels.clear()
            wsSession = null
            s to ch
        }
        channelsToClose.forEach { it.close() }
        sessionToClose?.close(CloseReason(CloseReason.Codes.NORMAL, "Client closed"))
        publishEvent(SurrealConnectionEvent.Disconnected)
    }
}

