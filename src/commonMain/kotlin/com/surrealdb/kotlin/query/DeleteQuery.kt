package com.surrealdb.kotlin.query

import kotlinx.serialization.json.JsonElement

/**
 * Builder for `DELETE` queries. It returns the deleted records (`RETURN BEFORE`), as the
 * JavaScript SDK does; without it a `DELETE ONLY` fails on SurrealDB 2.x, which returns nothing.
 */
public class DeleteQuery internal constructor(
    @PublishedApi internal val dispatcher: QueryDispatcher,
    private val what: Any,
    private val cond: Expr? = null,
    private val returnMode: ReturnMode? = ReturnMode.Before,
) {
    public fun where(expr: Expr): DeleteQuery = copy(cond = expr)
    public fun returnMode(mode: ReturnMode): DeleteQuery = copy(returnMode = mode)

    public fun compile(): BoundQuery {
        val q = BoundQuery()
        q.appendLiteral("DELETE ")
        q.appendTarget(what)
        cond?.let { q.appendLiteral(" WHERE "); it.compile(q) }
        returnMode?.render(q)
        return q
    }

    public suspend fun await(): JsonElement = firstQueryResult(dispatcher.dispatch(compile()))
    public suspend fun awaitRaw(): JsonElement = dispatcher.dispatch(compile())

    private fun copy(
        cond: Expr? = this.cond,
        returnMode: ReturnMode? = this.returnMode,
    ): DeleteQuery = DeleteQuery(dispatcher, what, cond, returnMode)
}
