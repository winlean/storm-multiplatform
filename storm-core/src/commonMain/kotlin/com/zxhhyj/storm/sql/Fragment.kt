package com.zxhhyj.storm.sql

/**
 * 不可变的一段 SQL 文本及其 `?` 占位符所绑定的参数。
 *
 * An immutable piece of SQL text with the arguments bound to its `?` placeholders.
 */
public data class SqlFragment(val sql: String, val args: List<Any?>) {
    public companion object {

        /** 不含 SQL 文本与参数的片段。 A fragment with no text and no arguments. */
        public val EMPTY: SqlFragment = SqlFragment("", emptyList())

        internal inline fun build(block: Builder.() -> Unit): SqlFragment {
            val builder = Builder()
            builder.block()
            return builder.toFragment()
        }
    }

    /**
     * 用 SQL 文本与参数拼装 [SqlFragment] 的可变累加器。
     *
     * Mutable accumulator that assembles a [SqlFragment] from SQL text and arguments.
     */
    public class Builder internal constructor() {
        private val sql = StringBuilder()
        private val args = mutableListOf<Any?>()

        /** 把原始 SQL 文本 [text] 追加到缓冲区。 Appends raw SQL [text] to the buffer. */
        public fun append(text: String): Builder = apply { sql.append(text) }

        /** 向缓冲区追加单个字符 [char]。 Appends a single [char] to the buffer. */
        public fun append(char: Char): Builder = apply { sql.append(char) }

        /** 追加一个绑定 [value] 的 `?` 占位符。 Appends a `?` placeholder bound to [value]. */
        public fun appendParam(value: Any?): Builder = apply {
            sql.append('?')
            args.add(value)
        }

        /** 追加另一个 [fragment] 及其参数。 Appends another [fragment] and its arguments. */
        public fun append(fragment: SqlFragment): Builder = apply {
            sql.append(fragment.sql)
            args.addAll(fragment.args)
        }

        /** 追加 [builder] 已收集的 SQL 与参数。 Appends the SQL and arguments collected by [builder]. */
        public fun append(builder: Builder): Builder = apply {
            sql.append(builder.sql)
            args.addAll(builder.args)
        }

        /** 用 [separator] 连接并追加 [fragments]。 Appends [fragments] joined by [separator]. */
        public fun appendAll(fragments: List<SqlFragment>, separator: String): Builder = apply {
            for ((i, fragment) in fragments.withIndex()) {
                if (i > 0) sql.append(separator)
                append(fragment)
            }
        }

        internal fun appendAll(
            nodes: List<SqlNode>,
            separator: String,
            engine: RenderEngine,
            precedence: RenderEngine.Precedence = RenderEngine.Precedence.OR,
        ): Builder = apply {
            for ((i, node) in nodes.withIndex()) {
                if (i > 0) sql.append(separator)
                // 嵌套节点必须由同一个引擎渲染，否则（例如）VALUES 里的 CAST 会退回 SQLite 的类型映射。
                // Nested nodes must be rendered by the same engine, or a CAST inside
                // VALUES (for example) would fall back to SQLite's type mapping.
                engine.renderExprTo(node, precedence, this)
            }
        }

        /** 返回是否尚未追加任何内容。 Returns whether nothing has been appended yet. */
        public fun isEmpty(): Boolean = sql.isEmpty()

        /** 用缓冲区内容构建不可变的 [SqlFragment]。 Builds an immutable [SqlFragment] from the buffer. */
        public fun toFragment(): SqlFragment = SqlFragment(sql.toString(), args.toList())
    }

    /** 拼接两个片段，并保持两边参数顺序。 Concatenates two fragments, keeping both argument lists in order. */
    public operator fun plus(other: SqlFragment): SqlFragment =
        SqlFragment(this.sql + other.sql, this.args + other.args)
}
