package com.zxhhyj.storm

/**
 * 用于限定嵌套构建器 lambda 中隐式 `this` 接收者的 DSL 标记。
 *
 * 每个 Storm DSL 作用域（例如 [com.zxhhyj.storm.crud.RowBuilder]、
 * [com.zxhhyj.storm.dsl.QueryBuilder]）都标注了该标记。当两个标注了 [StormDsl]
 * 的接收者嵌套时（例如 `db.transaction { TransactionScope.() -> T }` 块内部的
 * `UpdateBuilder.set { RowBuilder.() -> Unit }` 块），Kotlin 的 `@DslMarker`
 * 规则生效：只有最内层已标记接收者的成员能作为隐式 `this` 访问。外层构建器的
 * 方法必须显式指定，于是跨作用域的误调用会变成编译期错误，而不是运行时才
 * 暴露的静默意外。
 *
 * DSL marker used to scope implicit `this` receivers in nested builder lambdas.
 *
 * Every Storm DSL scope (e.g. [com.zxhhyj.storm.crud.RowBuilder],
 * [com.zxhhyj.storm.dsl.QueryBuilder])
 * is annotated with this marker. When two receivers annotated with [StormDsl]
 * are nested (for example, an `UpdateBuilder.set { RowBuilder.() -> Unit }`
 * block sitting inside a `db.transaction { TransactionScope.() -> T }` block),
 * Kotlin's `@DslMarker` rule applies: only members of the innermost marked
 * receiver are reachable as implicit `this`. Outer builders' methods must
 * be addressed explicitly, which makes accidental cross-scope calls a
 * compile-time error instead of a silent runtime surprise.
 */
@DslMarker
public annotation class StormDsl