package com.zxhhyj.storm.plugin.retry

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.driver.SqlCall
import com.zxhhyj.storm.driver.SqlInterceptor
import com.zxhhyj.storm.driver.SqlPlan
import com.zxhhyj.storm.error.retryOnTransient

/**
 * 配置：重试次数与退避。
 *
 * Configuration: retry attempts and backoff.
 */
public class RetryConfig {

    /**
     * 总尝试次数（首次 + 重试）。
     *
     * Total number of attempts (the first try plus retries).
     */
    public var maxAttempts: Int = 3

    /**
     * 首次重试前的等待毫秒数。
     *
     * Delay before the first retry, in milliseconds.
     */
    public var initialDelayMillis: Long = 50

    /**
     * 退避延迟的上限，毫秒。
     *
     * Upper bound of the backoff delay, in milliseconds.
     */
    public var maxDelayMillis: Long = 1_000
}

/**
 * 重试插件：只重放**可恢复**的失败（死锁、串行化失败、锁超时）。
 *
 * 判定交给 core 的错误分类（`Retryable`）：唯一约束这类错误不会重试，直接抛出。
 * 只对写/DDL 生效——整条查询由调用方在事务外重放更安全。
 *
 * Retry plugin: replays only **transient** failures (deadlock, serialization failure, lock
 * timeout).
 *
 * Classification is delegated to the core error model (`Retryable`): errors such as a unique
 * constraint violation are never retried and surface immediately. Only write and DDL statements are
 * retried — replaying a whole query is safer left to the caller outside the transaction.
 */
public object Retry : StormPlugin<RetryConfig> {

    override val key: AttributeKey<RetryConfig> = AttributeKey("retry")

    override fun createConfig(): RetryConfig = RetryConfig()

    override suspend fun interceptor(config: RetryConfig): SqlInterceptor =
        object : SqlInterceptor {
            override suspend fun execute(call: SqlCall, next: suspend (SqlPlan) -> Long): Long =
                retryOnTransient(
                    maxAttempts = config.maxAttempts,
                    initialDelayMillis = config.initialDelayMillis,
                    maxDelayMillis = config.maxDelayMillis,
                ) {
                    next(call.plan)
                }
        }
}
