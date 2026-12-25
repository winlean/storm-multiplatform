package com.zxhhyj.storm.internal

internal actual fun <T> runBlockingOpen(block: suspend () -> T): T =
    throw UnsupportedOperationException(
        "浏览器的单线程事件循环无法阻塞打开数据库；请改用挂起版 openReadWriteDatabase(...)",
    )
