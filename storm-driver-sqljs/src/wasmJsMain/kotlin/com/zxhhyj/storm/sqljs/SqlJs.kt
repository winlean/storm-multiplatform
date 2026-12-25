@file:OptIn(ExperimentalWasmJsInterop::class)

package com.zxhhyj.storm.sqljs

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.JsModule

/**
 * sql.js 的最小外部声明。
 *
 * sql.js 把 SQLite 编译成 wasm（或 asm.js），**同步**跑在调用线程上——没有 Worker、
 * 没有消息往返。这正好贴合 storm 的同步驱动模型，代价是数据库整体驻留内存，
 * 落盘要靠 [SqlJsDatabase.export] 手动导出。
 */
@JsModule("sql.js")
internal external fun initSqlJs(config: JsAny = definedExternally): Promise<SqlJsStatic>

internal external interface SqlJsStatic : JsAny {
    fun Database(data: JsAny = definedExternally): SqlJsDatabase
}

internal external interface SqlJsDatabase : JsAny {
    fun run(sql: String, params: JsAny = definedExternally): SqlJsDatabase
    fun prepare(sql: String): SqlJsStatementJs
    fun close(): Unit
    fun getRowsModified(): Int
}

internal external interface SqlJsStatementJs : JsAny {
    fun step(): Boolean
    fun get(): JsArray<JsAny>
    fun getColumnNames(): JsArray<JsString>
    fun bind(values: JsArray<JsAny>): Boolean
    fun reset(): Unit
    fun free(): Unit
}

// ---- 值类型判定与读取：用 JS 侧一行代码完成转换，避免在 Kotlin/Wasm 里猜类型 ----

@JsFun("(v) => v === null || v === undefined")
internal external fun isNullish(v: JsAny?): Boolean

@JsFun("(v) => typeof v === 'number'")
internal external fun isNumber(v: JsAny?): Boolean

@JsFun("(v) => typeof v === 'string'")
internal external fun isString(v: JsAny?): Boolean

@JsFun("(v) => v instanceof Uint8Array")
internal external fun isBlob(v: JsAny?): Boolean

@JsFun("(v) => Number.isInteger(v)")
internal external fun isIntegral(v: JsAny?): Boolean

@JsFun("(v) => v")
internal external fun asLong(v: JsAny): Double

@JsFun("(v) => v")
internal external fun asDouble(v: JsAny): Double

@JsFun("(v) => v")
internal external fun asString(v: JsAny): String

@JsFun("(u8) => { const out = new Array(u8.length); for (let i = 0; i < u8.length; i++) out[i] = u8[i]; return out; }")
internal external fun blobToArray(u8: JsAny): JsArray<JsAny>
