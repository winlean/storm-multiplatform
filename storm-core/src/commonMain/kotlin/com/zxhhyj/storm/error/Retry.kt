package com.zxhhyj.storm.error

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * 运行 [block]，只重试标记了 [Retryable] 的失败。死锁、序列化失败或锁超时可能在重放后成功；
 * 唯一约束冲突永远不会，因此立即抛出。这就是它与"无差别重试所有数据库错误"的区别：Storm 已做的
 * 分类决定了重试是否可能有效。每次重试前延迟翻倍，上限为 [maxDelayMillis]。自己持有事务的调用方
 * 应包住整个 `transaction { }` 调用，而不是事务内的某条语句：已回滚的事务无法继续。
 *
 * Runs [block], retrying only the failures marked [Retryable].
 *
 * A deadlock, a serialization failure or a lock timeout may succeed on replay; a
 * unique-constraint violation never will, so it is thrown immediately. That is the
 * difference from a blanket "retry every database error" loop: the classification
 * Storm already did decides whether a retry can help.
 *
 * The delay doubles between attempts, capped at [maxDelayMillis]. Callers that own a
 * transaction should wrap the whole `transaction { }` call, not a statement inside
 * it: a rolled-back transaction cannot be resumed.
 *
 * @throws CancellationException 调用方协程被取消时立即抛出。 / immediately when the calling coroutine is cancelled.
 */
public suspend fun <T> retryOnTransient(
    maxAttempts: Int = 3,
    initialDelayMillis: Long = 50,
    maxDelayMillis: Long = 1_000,
    block: suspend () -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be >= 1, got $maxAttempts" }
    require(initialDelayMillis >= 0) {
        "initialDelayMillis must be >= 0, got $initialDelayMillis"
    }
    require(maxDelayMillis >= 0) { "maxDelayMillis must be >= 0, got $maxDelayMillis" }

    var delayMillis = initialDelayMillis.coerceAtMost(maxDelayMillis)
    var attempt = 1
    while (true) {
        try {
            return block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            val retryable = failure is Retryable
            if (!retryable || attempt >= maxAttempts) throw failure

            if (delayMillis > 0) delay(delayMillis)
            delayMillis = if (delayMillis > maxDelayMillis / 2) maxDelayMillis else delayMillis * 2
            attempt++
        }
    }
}
