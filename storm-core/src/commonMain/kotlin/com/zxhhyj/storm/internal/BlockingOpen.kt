package com.zxhhyj.storm.internal

/**
 * 阻塞式打开数据库。
 *
 * JVM/Native 有 `runBlocking`，浏览器没有——JS/Wasm 是单线程事件循环，任何阻塞都会死锁。
 * 所以 wasm 上这个入口直接报错，调用方必须改用挂起版本 [openReadWriteDatabase]。
 */
internal expect fun <T> runBlockingOpen(block: suspend () -> T): T
