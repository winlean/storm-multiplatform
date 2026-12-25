package com.zxhhyj.storm.sql

/** 用于归类列值运行时类型的 SQLite 存储类型。 SQLite storage type used to classify the runtime type of a column value. */
public enum class DataType {

    /** SQL 空值 `NULL`。 SQL `NULL`. */
    NULL,

    /** 64 位有符号整数（也用于布尔和时间戳）。 64-bit signed integer (also used for booleans and timestamps). */
    INTEGER,

    /** 64 位 IEEE-754 浮点数。 64-bit IEEE-754 floating-point number. */
    REAL,

    /** UTF-8 文本值。 UTF-8 text value. */
    TEXT,

    /** 任意二进制数据。 Arbitrary binary data. */
    BLOB,

    /**
     * 布尔值。SQLite 没有布尔存储类，以 `INTEGER` 0/1 保存；
     * 而客户端/服务端后端可能拥有真正的 `BOOLEAN` 列。
     *
     * Boolean. SQLite has no boolean storage class and keeps it as `INTEGER` 0/1,
     * while a client/server backend may have a real `BOOLEAN` column.
     */
    BOOLEAN,

    /**
     * 时间中的某一瞬时。SQLite 以 ISO-8601 的 `TEXT` 值保存；
     * 拥有原生时间戳类型的后端（PostgreSQL `TIMESTAMPTZ`）则用原生类型存储。
     *
     * An instant in time. SQLite keeps it as an ISO-8601 `TEXT` value; a backend with
     * a native timestamp type (PostgreSQL `TIMESTAMPTZ`) stores it natively.
     */
    TIMESTAMP,

    /**
     * 定点数。SQLite 保存精确的十进制文本；
     * 拥有原生类型的后端（PostgreSQL `NUMERIC`）则用原生类型存储。
     *
     * A fixed-point number. SQLite keeps the exact decimal text; a backend with a
     * native type (PostgreSQL `NUMERIC`) stores it natively.
     */
    DECIMAL,

    /**
     * UUID。SQLite 以规范化的 `TEXT` 形式保存；
     * 拥有原生类型的后端（PostgreSQL `UUID`）则用原生类型存储。
     *
     * A UUID. SQLite keeps it as its canonical `TEXT` form; a backend with a native
     * type (PostgreSQL `UUID`) stores it natively.
     */
    UUID,

    /**
     * 以文本承载的 JSON 文档。SQLite 存储为 `TEXT`；拥有原生 JSON 类型的后端
     * （PostgreSQL `JSONB`）会使用该类型，Storm 也会相应地转换绑定的参数，
     * 从而可以把普通字符串写入该列。
     *
     * JSON document carried as text. SQLite stores `TEXT`; a backend with a native
     * JSON type (PostgreSQL `JSONB`) uses it, and Storm casts the bound parameter
     * so a plain string can be written to that column.
     */
    JSON,
}
