package com.zxhhyj.storm.error

/**
 * 把结构化的失败信号映射到 Storm 的异常类型。
 *
 * Storm 对接的每个后端都会暴露*某种*结构化信号，但彼此并不相同（见上表）。
 * 因此本类从不按文本匹配，而是基于结果码判断；唯一涉及字符串的地方是 androidx
 * （它没有错误码 API），此处会提取数字扩展错误码（`Error code: 2067`、`(code 2067 …)`），
 * 而不是查找关键词。
 *
 * Maps structured failure signals onto Storm's exception types.
 *
 * Every backend Storm talks to exposes *some* structured signal, but not the same one:
 *
 * | transport | signal |
 * |---|---|
 * | sqlx4k | `SQLError.kind` (portable) |
 * | JDBC (PostgreSQL / MySQL) | `SQLState` |
 * | JDBC (SQLite) | `SQLException.errorCode` — only the primary code |
 * | androidx bundled SQLite | none: the extended code lives in the message |
 * | Android platform SQLite | typed exception for the constraint *class*, not the kind |
 *
 * So this class never matches on prose. It works on result codes, and the one place a
 * string is involved — androidx, which has no code API — it extracts the numeric
 * extended code (`Error code: 2067`, `(code 2067 …)`) rather than looking for words.
 */
public object ErrorClassifier {

    /**
     * 按 SQLite 扩展结果码分类；码未知时返回 `null`。
     *
     * Classifies by a SQLite extended result code; `null` when the code is unknown.
     */
    public fun forExtendedCode(
        code: Int,
        message: String?,
        cause: Throwable?,
        context: SqlFailureContext? = null,
    ): StormException? = when (code) {
        1555, 2067 ->
            UniqueConstraintViolation(message ?: "unique constraint violated", cause, context)

        787 -> ForeignKeyViolation(message ?: "foreign key violated", cause, context)
        1299 -> NotNullViolation(message ?: "not-null constraint violated", cause, context)
        275 -> CheckConstraintViolation(message ?: "check constraint violated", cause, context)
        5, 6, 261, 262, 517 -> LockTimeout(message ?: "database is busy", cause, context)
        else -> null
    }

    /**
     * 按 SQLite 主结果码分类，用于只报告主码的驱动。
     *
     * Classifies by a SQLite primary result code, for drivers that only report that.
     */
    public fun forPrimaryCode(
        code: Int,
        message: String?,
        cause: Throwable?,
        context: SqlFailureContext? = null,
    ): StormException? = when (code) {
        // SQLITE_CONSTRAINT：驱动把唯一、外键、非空、check 这类约束折叠成了同一个错误码，
        // 所以调用方能做的只是捕获它们共同的基础类型。
        // SQLITE_CONSTRAINT: the driver folded unique/foreign-key/not-null/check into
        // one code, so the best a caller can do is catch the shared base type.
        19 -> ConstraintViolation(message ?: "constraint violated", cause, context)
        5, 6 -> LockTimeout(message ?: "database is busy", cause, context)
        else -> null
    }

    /**
     * 兜底方案，用于唯一的结构化信号是消息里内嵌结果码的异常（androidx SQLite）。没有解析到码时
     * 原样返回 [error]。
     *
     * Last resort for exceptions whose only structured signal is a code embedded in a
     * message (androidx SQLite). Returns [error] unchanged when there is no code.
     */
    public fun classify(
        error: Throwable,
        context: SqlFailureContext? = null,
    ): Throwable {
        if (error is StormException) return error
        val code = extendedCode(error.message) ?: return error
        return forExtendedCode(code, error.message, error, context) ?: error
    }

    /**
     * 从 SQLite 绑定使用的消息格式中解析扩展结果码：`Error code: 2067, message: …`
     * （androidx 内置实现）与 `… (code 2067 SQLITE_CONSTRAINT_UNIQUE)`（Android 平台实现）。
     *
     * Reads the extended result code out of the message formats the SQLite bindings use:
     * `Error code: 2067, message: …` (androidx bundled) and
     * `… (code 2067 SQLITE_CONSTRAINT_UNIQUE)` (Android platform).
     */
    public fun extendedCode(message: String?): Int? {
        if (message == null) return null
        for (pattern in CODE_PATTERNS) {
            val match = pattern.find(message) ?: continue
            match.groupValues[1].toIntOrNull()?.let { return it }
        }
        return null
    }

    private val CODE_PATTERNS = listOf(
        Regex("""Error code:\s*(\d+)"""),
        Regex("""\(code\s+(\d+)"""),
    )
}
