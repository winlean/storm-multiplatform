@file:OptIn(ExperimentalWasmJsInterop::class)

package com.zxhhyj.storm.sqljs

import kotlinx.coroutines.delay
import kotlin.js.ExperimentalWasmJsInterop

/**
 * 与 sql.js 的最小桥接层。
 *
 * 跨语言边界只传 [Int] / [Double] / [String] / [Boolean]，不传对象、不走 JSON：
 * Kotlin/Wasm 的 JS 互操作对对象参数的约束较多，而按句柄 + 基本类型传参最稳。
 * sql.js 的数据库与语句都放在 JS 侧的注册表里，Kotlin 只持有一个整数句柄。
 *
 * 持久化也在 JS 侧完成（导出字节写 IndexedDB），因此字节数组不需要跨越边界。
 */
internal object SqlJsBridge {

    /** 启动 sql.js 加载；重复调用无副作用。 Starts loading sql.js; repeated calls have no side effect. */
    fun start() {
        jsEnsureRegistry()
        if (jsState() != 0 || jsInitStarted() != 0) return
        jsMarkInitStarted()
        jsAttachInit(initSqlJs())
    }

    /** 返回加载状态：0 = 加载中，1 = 就绪，2 = 失败。 Returns the load state: 0 = loading, 1 = ready, 2 = failed. */
    fun state(): Int = jsState()

    fun error(): String = jsError()

    suspend fun awaitReady() {
        start()
        var waited = 0
        while (state() == 0) {
            if (waited > 30_000) error("sql.js 初始化超时")
            delay(10)
            waited += 10
        }
        if (state() == 2) error("sql.js 初始化失败：${error()}")
    }

    /**
     * 打开（或新建）数据库；已有数据从 IndexedDB 读回。
     *
     * Opens (or creates) the database; existing bytes are read back from IndexedDB.
     */
    suspend fun open(name: String) {
        awaitReady()
        jsOpenAsync(name)
        var waited = 0
        while (jsOpenState() == 0) {
            if (waited > 10_000) error("sql.js 打开数据库超时：$name")
            delay(10)
            waited += 10
        }
        if (jsOpenState() == 2) error("sql.js 打开数据库失败：${error()}")
    }

    /** 导出整库并写入 IndexedDB。 Exports the whole database and writes it to IndexedDB. */
    suspend fun save() {
        jsSaveAsync()
        var waited = 0
        while (jsSaveState() == 0) {
            if (waited > 10_000) error("sql.js 保存超时")
            delay(10)
            waited += 10
        }
        if (jsSaveState() == 2) error("sql.js 保存失败：${error()}")
    }

    fun closeDatabase() = jsCloseDatabase()

    fun run(sql: String): Int = jsRun(sql)

    fun prepare(sql: String): Int = jsPrepare(sql)
    fun bindNull(handle: Int, index: Int) = jsBindNull(handle, index)
    fun bindLong(handle: Int, index: Int, value: Long) = jsBindLong(handle, index, value.toDouble())
    fun bindDouble(handle: Int, index: Int, value: Double) = jsBindDouble(handle, index, value)
    fun bindText(handle: Int, index: Int, value: String) = jsBindText(handle, index, value)

    fun step(handle: Int): Boolean = jsStep(handle)
    fun columnCount(handle: Int): Int = jsColumnCount(handle)
    fun columnName(handle: Int, index: Int): String = jsColumnName(handle, index)
    /**
     * 返回列的类型码：0 NULL / 1 INTEGER / 2 REAL / 3 TEXT / 4 BLOB。
     *
     * Returns the column type code: 0 NULL / 1 INTEGER / 2 REAL / 3 TEXT / 4 BLOB.
     */
    fun columnKind(handle: Int, index: Int): Int = jsColumnKind(handle, index)
    fun columnLong(handle: Int, index: Int): Double = jsColumnLong(handle, index)
    fun columnDouble(handle: Int, index: Int): Double = jsColumnDouble(handle, index)
    fun columnText(handle: Int, index: Int): String = jsColumnText(handle, index)
    fun reset(handle: Int) = jsReset(handle)
    fun free(handle: Int) = jsFree(handle)
}

// ---- JS 侧实现：全部挂在 globalThis.__stormSql 上 ----

@JsFun("""() => {
  if (globalThis.__stormSql) return;
  globalThis.__stormSql = {
    state: 0, error: '', initStarted: 0,
    openState: 0, saveState: 0,
    SQL: null, db: null, stmts: new Map(), next: 1, name: null
  };
}""")
private external fun jsEnsureRegistry()

@JsFun("() => globalThis.__stormSql.state")
private external fun jsState(): Int

@JsFun("() => globalThis.__stormSql.error")
private external fun jsError(): String

@JsFun("() => globalThis.__stormSql.initStarted")
private external fun jsInitStarted(): Int

@JsFun("() => { globalThis.__stormSql.initStarted = 1; }")
private external fun jsMarkInitStarted()

@JsFun("""(promise) => {
  const s = globalThis.__stormSql;
  promise.then(
    (SQL) => { s.SQL = SQL; s.state = 1; },
    (e) => { s.state = 2; s.error = String(e); }
  );
}""")
private external fun jsAttachInit(promise: kotlin.js.JsAny)

@JsFun("""(name) => {
  const s = globalThis.__stormSql;
  s.openState = 0;
  const req = indexedDB.open('storm-db', 1);
  req.onupgradeneeded = () => { req.result.createObjectStore('db'); };
  req.onerror = () => { s.openState = 2; s.error = String(req.error); };
  req.onsuccess = () => {
    const conn = req.result;
    const tx = conn.transaction('db', 'readonly');
    const get = tx.objectStore('db').get(name);
    get.onerror = () => { s.openState = 2; s.error = String(get.error); };
    get.onsuccess = () => {
      try {
        s.db = get.result ? new s.SQL.Database(new Uint8Array(get.result)) : new s.SQL.Database();
        s.name = name;
        s.openState = 1;
      } catch (e) {
        s.openState = 2;
        s.error = String(e);
      }
    };
  };
}""")
private external fun jsOpenAsync(name: String)

@JsFun("() => globalThis.__stormSql.openState")
private external fun jsOpenState(): Int

@JsFun("""() => {
  const s = globalThis.__stormSql;
  s.saveState = 0;
  try {
    // sql.js 的 export() 会重新打开 SQLite 连接，并丢弃会话级的 PRAGMA 设置。
    // sql.js export() reopens the SQLite connection and discards its session PRAGMAs.
    const enforceForeignKeys = s.db.exec('PRAGMA foreign_keys')[0].values[0][0] === 1;
    let bytes;
    try { bytes = s.db.export(); }
    finally { s.db.run(enforceForeignKeys ? 'PRAGMA foreign_keys = ON' : 'PRAGMA foreign_keys = OFF'); }
    const req = indexedDB.open('storm-db', 1);
    req.onupgradeneeded = () => { req.result.createObjectStore('db'); };
    req.onerror = () => { s.saveState = 2; s.error = String(req.error); };
    req.onsuccess = () => {
      const tx = req.result.transaction('db', 'readwrite');
      const put = tx.objectStore('db').put(bytes, s.name);
      put.onerror = () => { s.saveState = 2; s.error = String(put.error); };
      put.onsuccess = () => { s.saveState = 1; };
    };
  } catch (e) {
    s.saveState = 2;
    s.error = String(e);
  }
}""")
private external fun jsSaveAsync()

@JsFun("() => globalThis.__stormSql.saveState")
private external fun jsSaveState(): Int

@JsFun("""() => {
  const s = globalThis.__stormSql;
  if (s.db) { s.db.close(); s.db = null; }
  s.stmts.clear();
}""")
private external fun jsCloseDatabase()

@JsFun("""(sql) => {
  const s = globalThis.__stormSql;
  s.db.run(sql);
  return s.db.getRowsModified();
}""")
private external fun jsRun(sql: String): Int

@JsFun("""(sql) => {
  const s = globalThis.__stormSql;
  const stmt = s.db.prepare(sql);
  const id = s.next++;
  s.stmts.set(id, { stmt: stmt, args: [], bound: false });
  return id;
}""")
private external fun jsPrepare(sql: String): Int

@JsFun("(h, i) => { const e = globalThis.__stormSql.stmts.get(h); e.args[i] = null; e.bound = false; }")
private external fun jsBindNull(h: Int, i: Int)

@JsFun("(h, i, v) => { const e = globalThis.__stormSql.stmts.get(h); e.args[i] = v; e.bound = false; }")
private external fun jsBindLong(h: Int, i: Int, v: Double)

@JsFun("(h, i, v) => { const e = globalThis.__stormSql.stmts.get(h); e.args[i] = v; e.bound = false; }")
private external fun jsBindDouble(h: Int, i: Int, v: Double)

@JsFun("(h, i, v) => { const e = globalThis.__stormSql.stmts.get(h); e.args[i] = v; e.bound = false; }")
private external fun jsBindText(h: Int, i: Int, v: String)

@JsFun("""(h) => {
  const e = globalThis.__stormSql.stmts.get(h);
  // sql.js 只接受整个数组/对象，没有 bind(index, value)；不一次性绑定参数会全是 NULL
  if (!e.bound) { if (e.args.length) e.stmt.bind(e.args); e.bound = true; }
  return e.stmt.step();
}""")
private external fun jsStep(h: Int): Boolean

@JsFun("(h) => globalThis.__stormSql.stmts.get(h).stmt.getColumnNames().length")
private external fun jsColumnCount(h: Int): Int

@JsFun("(h, i) => globalThis.__stormSql.stmts.get(h).stmt.getColumnNames()[i]")
private external fun jsColumnName(h: Int, i: Int): String

@JsFun("""(h, i) => {
  const v = globalThis.__stormSql.stmts.get(h).stmt.get()[i];
  if (v === null || v === undefined) return 0;
  if (typeof v === 'number') return Number.isInteger(v) ? 1 : 2;
  if (typeof v === 'string') return 3;
  return 4;
}""")
private external fun jsColumnKind(h: Int, i: Int): Int

@JsFun("(h, i) => globalThis.__stormSql.stmts.get(h).stmt.get()[i]")
private external fun jsColumnLong(h: Int, i: Int): Double

@JsFun("(h, i) => globalThis.__stormSql.stmts.get(h).stmt.get()[i]")
private external fun jsColumnDouble(h: Int, i: Int): Double

@JsFun("(h, i) => String(globalThis.__stormSql.stmts.get(h).stmt.get()[i])")
private external fun jsColumnText(h: Int, i: Int): String

@JsFun("(h) => { const e = globalThis.__stormSql.stmts.get(h); if (e) { e.stmt.reset(); e.args.length = 0; e.bound = false; } }")
private external fun jsReset(h: Int)

@JsFun("(h) => { const e = globalThis.__stormSql.stmts.get(h); if (e) { e.stmt.free(); globalThis.__stormSql.stmts.delete(h); } }")
private external fun jsFree(h: Int)

// ---- BLOB 支持：跨语言不能直接传字节数组，走 0-255 的十进制串 ----

@JsFun("(h, i) => globalThis.__stormSql.stmts.get(h).stmt.get()[i].length")
internal external fun jsBlobLength(h: Int, i: Int): Int

@JsFun("(h, i, j) => globalThis.__stormSql.stmts.get(h).stmt.get()[i][j]")
internal external fun jsBlobByte(h: Int, i: Int, j: Int): Int

@JsFun("""(h, i, csv) => {
  const bytes = new Uint8Array(csv.length ? csv.split(',').map(Number) : []);
  const e = globalThis.__stormSql.stmts.get(h);
  e.args[i] = bytes;
  e.bound = false;
}""")
internal external fun jsBindBlob(h: Int, i: Int, csv: String)
