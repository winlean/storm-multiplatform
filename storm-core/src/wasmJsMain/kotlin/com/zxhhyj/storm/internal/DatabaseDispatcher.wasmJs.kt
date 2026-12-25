package com.zxhhyj.storm.internal

import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/** 浏览器里没有线程池：SQLite 由 Web Worker 承载，这里只做串行化。 */
internal actual val DatabaseDispatcher: CoroutineContext = Dispatchers.Default.limitedParallelism(1)
