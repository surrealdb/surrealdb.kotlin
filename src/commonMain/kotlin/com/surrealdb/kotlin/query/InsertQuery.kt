package com.surrealdb.kotlin.query

import kotlinx.serialization.json.JsonElement

/**
 * Builder for `INSERT INTO <table> $data` queries.
 */
public class InsertQuery internal constructor(
    @PublishedApi internal val dispatcher: QueryDispatcher,
    private val into: Table,
    private val data: JsonElement,
) {
    public fun compile(): BoundQuery {
        // `type::table($tb)` does not parse after INSERT INTO, and SurrealDB 2.x refuses a bound
        // string there, so the table name is written as an escaped identifier.
        val q = BoundQuery()
        q.appendLiteral("INSERT INTO ")
        q.appendLiteral(escapeIdent(into.name))
        q.appendLiteral(" ")
        q.bind(data)
        return q
    }

    public suspend fun await(): JsonElement = firstQueryResult(dispatcher.dispatch(compile()))
    public suspend fun awaitRaw(): JsonElement = dispatcher.dispatch(compile())
}

/**
 * Builder for `INSERT RELATION INTO <table> $data` queries.
 */
public class InsertRelationQuery internal constructor(
    @PublishedApi internal val dispatcher: QueryDispatcher,
    private val into: Table,
    private val data: JsonElement,
) {
    public fun compile(): BoundQuery {
        val q = BoundQuery()
        q.appendLiteral("INSERT RELATION INTO ")
        q.appendLiteral(escapeIdent(into.name))
        q.appendLiteral(" ")
        q.bind(data)
        return q
    }

    public suspend fun await(): JsonElement = firstQueryResult(dispatcher.dispatch(compile()))
    public suspend fun awaitRaw(): JsonElement = dispatcher.dispatch(compile())
}
