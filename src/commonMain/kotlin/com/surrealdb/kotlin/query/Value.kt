package com.surrealdb.kotlin.query

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A SurrealDB table reference (e.g. `user`).
 *
 * Used as a query target — the builder will emit it via `type::table($_n)` with
 * the name bound as a parameter, never inlined into the SurrealQL string, so
 * user-supplied table names cannot be used for injection.
 */
public data class Table(public val name: String) {
    override fun toString(): String = name
}

/**
 * A SurrealDB record id (e.g. `user:alice`, `user:1`, `temperature:['London', 2026]`).
 *
 * [id] keeps its type: a `String`, an `Int` or `Long`, or a `JsonArray` or `JsonObject` for
 * array and object keys, so `RecordId("user", 1)` is `user:1` and `RecordId("user", "1")` is
 * the different record `` user:`1` ``. The builder emits the pair via
 * `type::record($_tb, $_id)` (SurrealDB v3) with both halves bound.
 */
public data class RecordId(public val table: String, public val id: Any) {
    init { requireKey(id, "RecordId.id") }

    override fun toString(): String = "$table:${keyText(id)}"
}

/**
 * A range of record ids on a single table (e.g. `user:alice..zara`, `user:1..=5`).
 * [start] and [end] take the same key types as [RecordId.id].
 */
public data class RecordIdRange(
    public val table: String,
    public val start: Any? = null,
    public val end: Any? = null,
    public val includeEnd: Boolean = false,
) {
    init {
        start?.let { requireKey(it, "RecordIdRange.start") }
        end?.let { requireKey(it, "RecordIdRange.end") }
    }
}

private fun requireKey(key: Any, name: String) = require(
    key is String || key is Int || key is Long || key is JsonArray || key is JsonObject ||
        (key is JsonPrimitive && key !is JsonNull),
) { "$name must be a String, Int, Long, JsonArray or JsonObject (got ${key::class.simpleName})" }

private fun keyText(key: Any): String = if (key is JsonPrimitive && key.isString) key.content else key.toString()
