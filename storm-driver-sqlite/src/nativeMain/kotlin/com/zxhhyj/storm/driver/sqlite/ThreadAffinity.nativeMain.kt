package com.zxhhyj.storm.driver.sqlite

import kotlinx.coroutines.Dispatchers

internal actual fun acquireThreadAffinityContext(name: String): ThreadAffinity =
    ThreadAffinity(Dispatchers.Default.limitedParallelism(1)) {}
