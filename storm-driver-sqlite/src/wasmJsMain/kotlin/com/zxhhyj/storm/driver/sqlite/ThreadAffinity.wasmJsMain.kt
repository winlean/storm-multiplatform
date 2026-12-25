package com.zxhhyj.storm.driver.sqlite

import kotlinx.coroutines.Dispatchers

/**
 * 浏览器里没有线程可亲和：WebWorkerSQLiteDriver 自己保证串行，这里只做并行度 1。
 *
 * The browser has no thread to pin: WebWorkerSQLiteDriver already serialises work, so this only caps parallelism at 1.
 */
internal actual fun acquireThreadAffinityContext(name: String): ThreadAffinity =
    ThreadAffinity(Dispatchers.Default.limitedParallelism(1)) {}
