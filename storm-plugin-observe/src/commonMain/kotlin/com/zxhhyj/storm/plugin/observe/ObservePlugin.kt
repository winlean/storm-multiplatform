package com.zxhhyj.storm.plugin.observe

import com.zxhhyj.storm.client.StormPlugin
import com.zxhhyj.storm.client.requireInstalled
import com.zxhhyj.storm.client.requireOpening
import com.zxhhyj.storm.database.Database
import com.zxhhyj.storm.database.HookRegistration
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.driver.AttributeKey
import com.zxhhyj.storm.observe.InvalidationTracker
import com.zxhhyj.storm.sql.SqlFeature

/**
 * [Observe] 插件按数据库保存的状态：一个失效通知跟踪器，以及一个表变更监听注册。
 *
 * State the [Observe] plugin keeps per database: one tracker and one change-listener registration.
 */
public class ObserveConfig internal constructor() {
    internal val tracker = InvalidationTracker()
    internal var registration: HookRegistration? = null
}

/**
 * 本地观察插件：把已提交的表变更转成失效通知，驱动
 * [com.zxhhyj.storm.observe.observe]。
 *
 * 需要支持本地观察的方言；数据库关闭时跟踪器一并关闭。
 *
 * Local observation plugin: turns committed table changes into invalidations that drive
 * [com.zxhhyj.storm.observe.observe].
 *
 * Requires a dialect supporting local observation; the tracker is closed when the database closes.
 */
public object Observe : StormPlugin<ObserveConfig> {
    override val key: AttributeKey<ObserveConfig> = AttributeKey("observe")

    override fun createConfig(): ObserveConfig = ObserveConfig()

    override suspend fun onOpen(database: ReadWriteDatabase, config: ObserveConfig) {
        requireOpening(database, config)
        config.registration = database.attachTableChangeListener { config.tracker.notify(it) }
    }

    override fun onClose(database: ReadWriteDatabase, config: ObserveConfig) {
        config.tracker.close()
        config.registration?.close()
        config.registration = null
    }

    internal fun trackerFor(database: Database): InvalidationTracker {
        val tracker = requireInstalled(database).tracker
        check(database.dialect.supports(SqlFeature.LocalObservation)) {
            "Dialect '${database.dialect.name}' does not support local observe(); use a backend-specific change subscription."
        }
        return tracker
    }
}
