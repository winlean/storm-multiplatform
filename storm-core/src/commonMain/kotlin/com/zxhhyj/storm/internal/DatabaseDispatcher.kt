package com.zxhhyj.storm.internal

import kotlin.coroutines.CoroutineContext

internal expect val DatabaseDispatcher: CoroutineContext

/**
 * 嵌入式后端的 I/O 上下文：一次只跑一条语句。SQLite 这类文件数据库只允许一个写入者，因此
 * 嵌入式传输调度在平台 I/O 调度器的串行视图上；客户端/服务端传输应使用自己的调度器。
 *
 * I/O context for an embedded backend: one statement at a time.
 *
 * A file-backed database such as SQLite allows a single writer, so embedded
 * transports dispatch on a serialised view of the platform's I/O dispatcher. A
 * client/server transport should use its own dispatcher instead.
 */
public fun serializedDatabaseDispatcher(): CoroutineContext = DatabaseDispatcher
