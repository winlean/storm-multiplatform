package com.zxhhyj.storm.driver.sqlite

import kotlin.coroutines.CoroutineContext

/**
 * 需要线程亲和性的驱动（Android 的 SQLite 连接只能在同一线程上使用）专用上下文。
 *
 * JVM/Android 上是一条专属线程，用完必须 [close]；Native 与 WasmJS 没有这种约束，
 * 退化成并行度为 1 的调度器，[close] 是空操作。
 */
internal class ThreadAffinity(
    val context: CoroutineContext,
    private val release: () -> Unit,
) {
    fun close() = release()
}

internal expect fun acquireThreadAffinityContext(name: String): ThreadAffinity
