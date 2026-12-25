package com.zxhhyj.storm

/**
 * 标记实验性 API：调用方须显式选择启用，它可能随时变更或移除。
 *
 * Marks an API as experimental: callers must opt in, and it may change or disappear.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This API is experimental and may change in future versions. " +
            "To use it, opt in via @OptIn(ExperimentalStormApi::class) or " +
            "add '-opt-in=com.zxhhyj.storm.ExperimentalStormApi' to your compiler arguments."
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY)
public annotation class ExperimentalStormApi
