package com.zxhhyj.storm.internal

import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

internal actual val DatabaseDispatcher: CoroutineContext = Dispatchers.IO.limitedParallelism(1)
