package com.zxhhyj.storm.error

/**
 * 失败的语句，附在 [StormException] 上。
 *
 * 已分类的异常告诉你"出了什么问题"，这里说明"问题出在哪"。args 是绑定的参数值，
 * 因此日志与错误上报可以自行决定展示多少。
 *
 * The statement that failed, attached to a [StormException].
 *
 * A classified exception tells you *what* went wrong; this says *where*. The args are
 * the bound values, so loggers and error reporters can decide how much of them to
 * show.
 */
public class SqlFailureContext(
    /** 失败的语句文本。 Statement text that failed. */
    public val sql: String,
    /** 绑定到该语句的参数值。 Values bound to that statement. */
    public val args: List<Any?>,
)

/**
 * Storm 自身能分类的失败类型的基类。
 *
 * Storm 无法分类的异常会原样重新抛出，因此驱动特有的异常仍会以原始类型抵达调用方。
 * 一旦被分类，原始异常会保留为 [cause]——偏好直接查看 `SQLState` 或驱动自有错误类型的
 * 调用方依然可以这样做。
 *
 * Base type for failures Storm itself classifies.
 *
 * Anything Storm cannot classify is rethrown unchanged, so driver-specific
 * exceptions still reach the caller with their original type. When classified, the
 * original is kept as [cause] — callers that prefer to inspect `SQLState` or a
 * driver's own error type can still do so.
 */
public open class StormException(
    message: String,
    cause: Throwable? = null,
    /** 可定位到具体语句时为其上下文，否则为 `null`。 Failing statement, when one can be identified; `null` otherwise. */
    public val context: SqlFailureContext? = null,
) : RuntimeException(message, cause) {

    override fun toString(): String {
        val base = super.toString()
        val context = context ?: return base
        return buildString {
            append(base)
            append("\n  sql: ").append(context.sql)
            if (context.args.isNotEmpty()) append("\n  bound parameters: ").append(context.args.size)
        }
    }
}

/**
 * 约束被违反，但传输层只能报告公共的错误码。
 *
 * 捕获本类型是可移植的；只有在后端能区分具体类型时，才可能捕获子类型。
 *
 * A constraint was violated, but the transport could only report the shared code.
 *
 * Catching this is portable; catching a subtype is only possible where the backend
 * distinguishes them.
 */
public open class ConstraintViolation(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : StormException(message, cause, context)

/** 唯一约束或主键约束被违反。 A unique or primary-key constraint was violated. */
public class UniqueConstraintViolation(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : ConstraintViolation(message, cause, context)

/** 外键约束被违反。 A foreign-key constraint was violated. */
public class ForeignKeyViolation(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : ConstraintViolation(message, cause, context)

/** `NOT NULL` 约束被违反。 A `NOT NULL` constraint was violated. */
public class NotNullViolation(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : ConstraintViolation(message, cause, context)

/** `CHECK`（或排他）约束被违反。 A `CHECK` (or exclusion) constraint was violated. */
public class CheckConstraintViolation(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : ConstraintViolation(message, cause, context)

/**
 * 标记那些重放事务后可能成功的失败。
 *
 * 是否重试由调用方决定——事务体归调用方所有——但该标记让每个调用方不必自行推断
 * 哪些数据库错误是暂时性的。
 *
 * Marker for failures that can succeed if the transaction is replayed.
 *
 * Retrying is the caller's decision — it owns the transaction body — but this
 * saves every caller from re-deriving which database errors are transient.
 */
public interface Retryable

/**
 * 提交已成功，但随后的连接或会话清理失败。绝不要自动重放。
 *
 * The commit succeeded, but subsequent connection or session cleanup failed. Never replay automatically.
 */
public class TransactionCommittedException(
    message: String,
    cause: Throwable,
    /** 抛出该失败的驱动，调用方按引用比较。 Driver that raised the failure; callers match it by identity. */
    public val driver: com.zxhhyj.storm.driver.StormDriver,
) : IllegalStateException(message, cause)

/** 事务被选为死锁牺牲者。 The transaction was chosen as a deadlock victim. */
public class DeadlockDetected(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : StormException(message, cause, context), Retryable

/** 事务无法与并发事务串行化。 The transaction could not be serialised against concurrent ones. */
public class SerializationFailure(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : StormException(message, cause, context), Retryable

/** 未能在超时前获取锁。 A lock could not be acquired in time. */
public class LockTimeout(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : StormException(message, cause, context), Retryable

/**
 * 乐观锁更新没有匹配到任何行。
 *
 * 该行自读取以来已被修改或删除；请重新读取后重试，或将其作为冲突呈现给用户。
 *
 * An optimistic-locking update matched no row.
 *
 * The row was changed or deleted since it was read; reload and retry, or surface it
 * to the user as a conflict.
 */
public class OptimisticLockException(
    message: String,
    cause: Throwable? = null,
    context: SqlFailureContext? = null,
) : StormException(message, cause, context)
