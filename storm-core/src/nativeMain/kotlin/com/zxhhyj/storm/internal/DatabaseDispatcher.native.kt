package com.zxhhyj.storm.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlin.coroutines.CoroutineContext

// 在 Default 调度器上做阻塞式打开，不得让数据库那唯一的串行工作线程饿死。
// Blocking opens on Default must not starve the database's serialized worker.
internal actual val DatabaseDispatcher: CoroutineContext = Dispatchers.IO.limitedParallelism(1)
