package com.surrealdb.kotlin.engine

public enum class SurrealFeature {
    LiveQueries,
    Transactions,
    Sessions,
    RefreshTokens,
    /** Not advertised yet: import and export are not implemented. */
    ExportImport,

    @Deprecated("SurrealDB 4.0 removed SurrealML, and this SDK never implemented it. No engine advertises it.")
    SurrealML,
}
