package com.zxhhyj.storm.error

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 只有 [Retryable] 的失败才会被重放。重试唯一约束冲突只会在注定失败的事情上
 * 白白消耗重试次数；而不重试序列化失败则会把本来短暂的冲突暴露给用户。
 *
 * Only [Retryable] failures are replayed. Retrying a unique-constraint violation would
 * burn attempts on something that cannot succeed; not retrying a serialization failure
 * would surface a transient conflict to the user.
 */
class RetryOnTransientTest {

    @Test
    fun retriesUntilItSucceeds() = runBlocking {
        var attempts = 0

        val result = retryOnTransient(initialDelayMillis = 0) {
            attempts++
            if (attempts < 3) throw SerializationFailure("conflict")
            "ok"
        }

        assertEquals("ok", result)
        assertEquals(3, attempts)
    }

    @Test
    fun doesNotRetryNonRetryableFailures() = runBlocking {
        var attempts = 0

        assertFailsWith<UniqueConstraintViolation> {
            retryOnTransient(initialDelayMillis = 0) {
                attempts++
                throw UniqueConstraintViolation("duplicate")
            }
        }

        assertEquals(1, attempts)
    }

    @Test
    fun givesUpAfterMaxAttempts() = runBlocking {
        var attempts = 0

        assertFailsWith<DeadlockDetected> {
            retryOnTransient(maxAttempts = 2, initialDelayMillis = 0) {
                attempts++
                throw DeadlockDetected("victim")
            }
        }

        assertEquals(2, attempts)
    }

    @Test
    fun returnsImmediatelyWhenTheFirstAttemptWorks() = runBlocking {
        var attempts = 0

        val result = retryOnTransient {
            attempts++
            "first"
        }

        assertEquals("first", result)
        assertEquals(1, attempts)
    }
}
