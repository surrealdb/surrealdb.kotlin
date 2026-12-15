package com.surrealdb.kotlin

import com.surrealdb.kotlin.engine.ReconnectConfig
import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json

public data class SurrealClientConfig(
    val url: String,
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = true
    },
    val autoAuthenticate: Boolean = false,
    val credentialProvider: (suspend () -> SurrealAuthInput?)? = null,
    val httpClientFactory: ((SurrealClientConfig) -> HttpClient)? = null,
    /**
     * Fail a request that has not been answered after this many milliseconds. `0`, the
     * default, means no limit, as in surrealdb.js, so a long query is not cut off.
     */
    val requestTimeoutMillis: Long = 0,
    val reconnect: ReconnectConfig = ReconnectConfig(),
    /**
     * Schedule automatic JWT renewal this many milliseconds before the access
     * token's `exp` claim. Ignored when no refresh token is available.
     */
    val tokenRenewalLeadMillis: Long = 60_000,
    /**
     * Connect to the engine eagerly during `SurrealClient` construction.
     * Default is true to mirror surrealdb.js behavior.
     */
    val autoConnect: Boolean = true,
)
