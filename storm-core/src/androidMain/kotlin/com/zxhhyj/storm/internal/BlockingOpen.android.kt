package com.zxhhyj.storm.internal

import kotlinx.coroutines.runBlocking

internal actual fun <T> runBlockingOpen(block: suspend () -> T): T = runBlocking { block() }
