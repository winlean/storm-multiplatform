@file:Suppress("level:noCatchThrowable")

// 回滚绝不能掩盖原始失败，回滚自身的任意 Throwable 需作为 suppressed 挂到原始异常上。
// Rollback must never mask the primary failure; any rollback Throwable is attached to it as suppressed.

package com.zxhhyj.storm.internal

/**
 * 执行 [rollback]，并把它自身的失败作为被抑制异常挂在 [this] 上。
 *
 * 回滚绝不能掩盖导致它的原始失败，但回滚本身坏掉也需要被记录下来。
 *
 * Runs [rollback], attaching any failure to [this] as a suppressed exception.
 *
 * A rollback must never mask the failure that caused it, but a broken rollback is
 * worth knowing about.
 */
internal fun Throwable.attemptRollback(origin: String, rollback: () -> Unit) {
    try {
        rollback()
    } catch (rollbackError: Throwable) {
        addSuppressed(
            IllegalStateException(
                "ROLLBACK failed in $origin (after $this): " +
                        "${rollbackError::class.simpleName}: ${rollbackError.message}",
                rollbackError,
            )
        )
    }
}
