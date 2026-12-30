@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要捕获任意异常以断言失败路径、并发结果与跨驱动行为，故在测试文件统一局部豁免这三条规则。
// Test code catches arbitrary exceptions to assert failure paths, concurrency outcomes, and cross-driver behavior; these three rules are locally suppressed in test files.

package com.zxhhyj.storm.observe

import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.toList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class InvalidationTrackerTest {

    @Test
    fun multipleObserversOnSameTableAllReceiveNotification() = runBlocking {
        val tracker = InvalidationTracker()
        val observerCount = 3
        val collected = List(observerCount) { mutableListOf<Unit>() }

        coroutineScope {
            val jobs: List<Job> = collected.mapIndexed { idx, list ->
                launch {
                    tracker.observe(setOf("t_user")).collect { list.add(Unit) }
                }
            }
            delay(100)
            collected.forEach { it.clear() }

            tracker.notify(listOf("t_user"))
            delay(200)

            for ((idx, list) in collected.withIndex()) {
                assertEquals(
                    1,
                    list.size,
                    "Observer $idx should receive exactly 1 notification, got ${list.size}"
                )
            }

            jobs.forEach { it.cancel() }
        }
    }

    @Test
    fun manyObserversAllReceiveNotification() = runBlocking {
        val tracker = InvalidationTracker()
        val observerCount = 32
        val collected = List(observerCount) { mutableListOf<Unit>() }

        coroutineScope {
            val jobs: List<Job> = collected.mapIndexed { idx, list ->
                launch {
                    tracker.observe(setOf("t_shared")).collect { list.add(Unit) }
                }
            }
            delay(200)
            collected.forEach { it.clear() }

            tracker.notify(listOf("t_shared"))
            delay(300)

            for ((idx, list) in collected.withIndex()) {
                assertTrue(
                    list.isNotEmpty(),
                    "Observer $idx should receive at least 1 notification, got ${list.size}"
                )
                assertEquals(
                    1,
                    list.size,
                    "Observer $idx should receive exactly 1 notification, got ${list.size}"
                )
            }

            jobs.forEach { it.cancel() }
        }
    }

    @Test
    fun observerCleanupAllowsReRegistration() = runBlocking {
        val tracker = InvalidationTracker()
        val table = "t_cleanup"

        val firstCollected = mutableListOf<Unit>()
        coroutineScope {
            val firstJob = launch {
                tracker.observe(setOf(table)).collect { firstCollected.add(Unit) }
            }
            delay(50)
            tracker.notify(listOf(table))
            delay(50)
            assertTrue(firstCollected.isNotEmpty(), "First observer should receive notification")
            firstJob.cancel()
        }

        val secondCollected = mutableListOf<Unit>()
        coroutineScope {
            val secondJob = launch {
                tracker.observe(setOf(table)).collect { secondCollected.add(Unit) }
            }
            delay(50)
            secondCollected.clear()
            tracker.notify(listOf(table))
            delay(100)
            assertTrue(
                secondCollected.isNotEmpty(),
                "Re-registered observer should also receive notifications"
            )
            secondJob.cancel()
        }
    }

    @Test
    fun notifyOnOneTableDoesNotTriggerAnotherTablesObserver() = runBlocking {
        val tracker = InvalidationTracker()
        val aCollected = mutableListOf<Unit>()
        val bCollected = mutableListOf<Unit>()

        coroutineScope {
            val jobA = launch {
                tracker.observe(setOf("t_a")).collect { aCollected.add(Unit) }
            }
            val jobB = launch {
                tracker.observe(setOf("t_b")).collect { bCollected.add(Unit) }
            }

            delay(50)
            aCollected.clear()
            bCollected.clear()

            tracker.notify(listOf("t_a"))

            delay(100)

            assertTrue(aCollected.isNotEmpty(), "t_a observer should receive notification")
            assertTrue(bCollected.isEmpty(), "t_b observer should NOT receive notification")

            jobA.cancel()
            jobB.cancel()
        }
    }

    @Test
    fun notifyWithoutObserversIsNoOp() = runBlocking {
        val tracker = InvalidationTracker()
        tracker.notify(listOf("t_x"))
        tracker.notify(listOf("t_x", "t_y"))
        tracker.notify(emptyList())
    }

    @Test
    fun singleObserverReceivesInitialAndChange() = runBlocking {
        val tracker = InvalidationTracker()
        val collected = mutableListOf<Unit>()

        coroutineScope {
            val job = launch {
                tracker.observe(setOf("t_basic")).collect { collected.add(Unit) }
            }
            delay(50)

            val initialCount = collected.size
            assertTrue(initialCount >= 1, "Should receive initial value")

            tracker.notify(listOf("t_basic"))
            withTimeout(1_000) {
                while (collected.size <= initialCount) delay(10)
            }

            assertTrue(collected.size > initialCount, "Should receive change notification")
            job.cancel()
        }
    }

    @Test
    fun observerOnMultipleTablesReceivesAnyTableChange() = runBlocking {
        val tracker = InvalidationTracker()
        val collected = mutableListOf<Unit>()

        coroutineScope {
            val job = launch {
                tracker.observe(setOf("t_a", "t_b")).collect { collected.add(Unit) }
            }
            delay(50)
            collected.clear()

            tracker.notify(listOf("t_a"))
            withTimeout(1_000) {
                while (collected.isEmpty()) delay(10)
            }
            val afterA = collected.size
            assertTrue(afterA >= 1, "Should receive after t_a notify")

            tracker.notify(listOf("t_b"))
            withTimeout(1_000) {
                while (collected.size <= afterA) delay(10)
            }
            assertTrue(collected.size > afterA, "Should receive after t_b notify")
            job.cancel()
        }
    }

    @Test
    fun rapidNotificationsCoalesce() = runBlocking {
        val tracker = InvalidationTracker()
        val collected = mutableListOf<Unit>()

        coroutineScope {
            val job = launch {
                tracker.observe(setOf("t_burst")).collect { collected.add(Unit) }
            }
            delay(50)
            collected.clear()

            repeat(50) { tracker.notify(listOf("t_burst")) }
            delay(100)

            assertTrue(collected.isNotEmpty(), "Should receive at least one notification")

            job.cancel()
        }
    }

    @Test
    fun multipleObserversDoNotThrowOnSecondSubscribe() = runBlocking {
        val tracker = InvalidationTracker()
        try {
            coroutineScope {
                val job1 = launch {
                    tracker.observe(setOf("t_no_throw")).collect { }
                }
                val job2 = launch {
                    tracker.observe(setOf("t_no_throw")).collect { }
                }
                delay(50)
                job1.cancel()
                job2.cancel()
            }
        } catch (e: Throwable) {
            fail("Second observer should not throw, but got: $e")
        }
    }

    @Test
    fun oneCommitInvalidatesMultiTableObserverOnce() = runBlocking {
        withTimeout(2_000) {
            val tracker = InvalidationTracker()
            val events = tracker.observe(setOf("a", "b")).produceIn(this)
            try {
                events.receive()
                tracker.notify(listOf("a", "b"))
                events.receive()
                assertNull(withTimeoutOrNull(100) { events.receive() })
                tracker.notify(listOf("b"))
                events.receive()
            } finally {
                events.cancel()
                tracker.close()
            }
        }
    }

    @Test
    fun closeCompletesActiveAndFutureObservations() = runBlocking {
        withTimeout(2_000) {
            val tracker = InvalidationTracker()
            val events = tracker.observe(setOf("a")).produceIn(this)
            events.receive()
            tracker.close()
            assertTrue(events.receiveCatching().isClosed)
            tracker.notify(listOf("a"))
            assertEquals(emptyList(), tracker.observe(setOf("a")).toList())
        }
    }

    @Test
    fun closeCleansInternalState() = runBlocking {
        val tracker = InvalidationTracker()
        val collected = mutableListOf<Unit>()

        coroutineScope {
            val job = launch {
                tracker.observe(setOf("t_a")).collect { collected.add(Unit) }
            }
            delay(50)
            tracker.notify(listOf("t_a"))
            delay(50)
            assertTrue(collected.isNotEmpty(), "Should receive notification before close")
            job.cancel()
        }

        tracker.close()
        tracker.close()
        tracker.notify(listOf("t_a"))
    }
}