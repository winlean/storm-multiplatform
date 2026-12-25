package com.zxhhyj.storm.driver.sqlite

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.newSingleThreadContext

@OptIn(DelicateCoroutinesApi::class)
internal actual fun acquireThreadAffinityContext(name: String): ThreadAffinity {
    val context = newSingleThreadContext(name)
    return ThreadAffinity(context) { context.close() }
}
