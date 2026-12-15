package com.surrealdb.kotlin.query

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Convert a value into a [JsonElement] for binding: a [JsonElement], `String`, `Boolean`
 * or `Number`. Throws for anything JSON cannot represent, including [Table], [RecordId] and
 * [RecordIdRange]; interpolate those with `surql { value(...) }` or a query builder instead.
 */
public fun toJson(value: Any?): JsonElement = when (value) {
    null -> kotlinx.serialization.json.JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    // shortcut: JSON has no table or record link type, so the server would store a plain
    // object or string; refuse until P6 sends CBOR, which can carry them.
    is Table, is RecordId, is RecordIdRange -> throw IllegalArgumentException(
        "A ${value::class.simpleName} cannot be sent as a JSON parameter. Interpolate it with " +
            "surql { value(...) } or pass it to a query builder, which writes type::table/type::record."
    )
    else -> throw IllegalArgumentException(
        "Cannot bind value of type ${value::class.simpleName}: $value - pass a JsonElement or a primitive."
    )
}

/**
 * Append [value] to the query, choosing the right SurrealQL expression based
 * on the value's type. Strings/numbers/booleans become bound parameters;
 * [Table], [RecordId], and [RecordIdRange] expand into the SurrealQL type
 * constructors with their fields bound separately.
 */
private val IDENT = Regex("""[A-Za-z_][A-Za-z0-9_]*""")

internal fun BoundQuery.appendValue(value: Any?): BoundQuery = apply {
    when (value) {
        is Table -> {
            appendLiteral("type::table(")
            bind(JsonPrimitive(value.name))
            appendLiteral(")")
        }
        is RecordId -> {
            // SurrealDB v3 calls this `type::record`; the older `type::thing`
            // is gone. We bind both halves so callers can't inject.
            appendLiteral("type::record(")
            bind(JsonPrimitive(value.table))
            appendLiteral(", ")
            bind(toJson(value.id))
            appendLiteral(")")
        }
        is RecordIdRange -> {
            // Range literals in v3 are `tb:start..end` — there's no
            // type::range constructor that accepts table+start+end. Inline
            // the table after validating it as an identifier.
            require(IDENT.matches(value.table)) {
                "RecordIdRange.table must be a plain identifier (got '${value.table}')"
            }
            appendLiteral(value.table)
            appendLiteral(":")
            if (value.start != null) bind(toJson(value.start)) else appendLiteral("..")
            if (value.start != null) appendLiteral(if (value.includeEnd) "..=" else "..")
            if (value.end != null) bind(toJson(value.end))
        }
        else -> bind(toJson(value))
    }
}

// `ONLY` makes the server return one value instead of an array, and fails when a table holds
// more than one record, so it is only for a single record (as in the JavaScript SDK).
internal fun BoundQuery.appendTarget(what: Any): BoundQuery = apply {
    if (what is RecordId) appendLiteral("ONLY ")
    appendValue(what)
}

/**
 * DSL receiver for assembling a [BoundQuery]:
 * ```
 * val q = surql {
 *     +"SELECT * FROM "
 *     value(Table("user"))
 *     +" WHERE age > "; value(18)
 * }
 * ```
 */
public class SurqlBuilder internal constructor() {
    private val query = BoundQuery()

    /** Append a raw SurrealQL fragment. */
    public operator fun String.unaryPlus() {
        query.appendLiteral(this)
    }

    /** Append a raw SurrealQL fragment (no escaping). */
    public fun literal(text: String): SurqlBuilder = apply { query.appendLiteral(text) }

    /** Append a value, automatically binding non-literal types. */
    public fun value(value: Any?): SurqlBuilder = apply { query.appendValue(value) }

    /** Bind [value] under [name] and emit `$<name>`. */
    public fun param(name: String, value: Any?): SurqlBuilder = apply {
        query.bindNamed(name, toJson(value))
    }

    /** Splice another [BoundQuery] fragment, merging bindings. */
    public fun fragment(fragment: BoundQuery): SurqlBuilder = apply { query.append(fragment) }

    internal fun build(): BoundQuery = query
}

/** Build a [BoundQuery] using the DSL. */
public fun surql(block: SurqlBuilder.() -> Unit): BoundQuery =
    SurqlBuilder().apply(block).build()

/**
 * Build a [BoundQuery] from a raw SurrealQL string and a set of pre-named
 * bindings. The string is sent as-is; callers must ensure `$name` placeholders
 * are present for each binding.
 */
public fun surql(sql: String, vararg bindings: Pair<String, Any?>): BoundQuery {
    val builder = BoundQuery().appendLiteral(sql)
    for ((name, value) in bindings) builder.attachBinding(name, toJson(value))
    return builder
}
