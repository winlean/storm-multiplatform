package com.zxhhyj.storm.observe

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * 为本地响应式查询跟踪已提交的表变更（失效通知）。
 *
 * Tracks committed table changes for local reactive queries.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class InvalidationTracker {

    private class Subscription(val tables: Set<String>) {
        val generation = MutableStateFlow<Long?>(0L)
    }

    private val subscriptions = AtomicReference<Set<Subscription>?>(emptySet())

    /**
     * 结束所有活动中的观察，不再接受新的订阅。
     *
     * Completes all active observations and prevents new subscriptions.
     */
    public fun close() {
        subscriptions.exchange(null)?.forEach { it.generation.value = null }
    }

    /**
     * 对每个命中的观察发一次失效通知；连续快速的变化可能被合并。
     *
     * Invalidates each matching observation once; rapid changes may be coalesced.
     */
    public fun notify(tables: Collection<String>) {
        if (tables.isEmpty()) return
        subscriptions.load()?.forEach { subscription ->
            if (tables.any { it in subscription.tables }) {
                subscription.generation.update { it?.plus(1) }
            }
        }
    }

    /**
     * 订阅时发射一次，此后任何被观察的表变化都再发射一次。
     *
     * Emits once on subscription and again whenever any observed table changes.
     */
    public fun observe(tables: Set<String>): Flow<Unit> = flow {
        val subscription = Subscription(tables.toSet())
        if (!register(subscription)) return@flow
        try {
            subscription.generation.takeWhile { it != null }.collect { emit(Unit) }
        } finally {
            unregister(subscription)
        }
    }

    private fun register(subscription: Subscription): Boolean {
        while (true) {
            val current = subscriptions.load() ?: return false
            if (subscriptions.compareAndSet(current, current + subscription)) return true
        }
    }

    private fun unregister(subscription: Subscription) {
        while (true) {
            val current = subscriptions.load() ?: return
            if (subscriptions.compareAndSet(current, current - subscription)) return
        }
    }
}
