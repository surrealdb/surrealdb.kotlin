package com.surrealdb.kotlin.engine

import com.surrealdb.kotlin.SurrealClientConfig
import com.surrealdb.kotlin.error.SurrealAuthenticationException
import com.surrealdb.kotlin.error.SurrealErrorKind.NotAllowed
import com.surrealdb.kotlin.error.SurrealTransportException
import com.surrealdb.kotlin.internal.SurrealCodec
import com.surrealdb.kotlin.internal.normalizeRpcEndpoint
import com.surrealdb.kotlin.model.SurrealRpcRequest
import com.surrealdb.kotlin.model.SurrealRpcResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlin.concurrent.Volatile

internal class HttpEngine(
    config: SurrealClientConfig,
    httpClient: HttpClient,
    codec: SurrealCodec,
) : RpcEngine(config, httpClient, codec) {

    override val features: Set<SurrealFeature> = emptySet()

    @Volatile private var started = false

    override suspend fun start() {
        if (started) return
        started = true
        publishEvent(SurrealConnectionEvent.Connected)
    }

    override suspend fun dispatch(
        request: SurrealRpcRequest,
        session: SessionSnapshot,
    ): SurrealRpcResponse {
        val endpoint = normalizeRpcEndpoint(config.url)
        val payload = codec.encodeHttpPayload(request)
        val contentType = codec.contentTypeHeader()

        val response = httpClient.post(endpoint) {
            headers {
                append(HttpHeaders.ContentType, contentType)
                append(HttpHeaders.Accept, contentType)
                session.token?.let { append(HttpHeaders.Authorization, "Bearer $it") }
                session.namespace?.let { append("Surreal-NS", it) }
                session.database?.let { append("Surreal-DB", it) }
            }
            setBody(payload)
        }

        val bytes = response.body<ByteArray>()
        // SurrealDB answers 401, with a plain-text reason, when it rejects the request's token.
        // Typed like the WebSocket's rejection, so automatic sign-in can replace the token.
        if (response.status == HttpStatusCode.Unauthorized) {
            val reason = bytes.decodeToString()
            throw SurrealAuthenticationException(
                code = response.status.value,
                message = reason,
                kind = NotAllowed(NotAllowed.Detail.Auth(NotAllowed.AuthReason.Unrecognized(reason))),
            )
        }
        if (!response.status.isSuccess()) {
            throw SurrealTransportException(
                "SurrealDB request failed with HTTP ${response.status.value}: ${bytes.decodeToString()}"
            )
        }

        return codec.decodeHttpPayload(bytes)
    }

    override fun close() {
        publishEvent(SurrealConnectionEvent.Disconnected)
    }
}
