package io.github.mangi.nexo.core

import android.util.Log

interface AgentLogger {
    /**
     * 记录仅用于开发期诊断的信息。
     *
     * supplier 只能构造诊断文本，不能承担程序正确性依赖的副作用；Release 构建会删除整次调用。
     */
    fun debug(message: () -> String)

    fun info(message: String)
    fun warn(message: String)
    fun error(message: String, throwable: Throwable? = null)
}

object AndroidAgentLogger : AgentLogger {
    private const val LOG_TAG = "Nexo"
    private const val HOT_PATH_LOG_WINDOW_MS = 60_000L
    private val logThrottle = LogThrottle()

    override fun debug(message: () -> String) {
        Log.d(LOG_TAG, message())
    }

    override fun info(message: String) {
        Log.i(LOG_TAG, message)
    }

    override fun warn(message: String) {
        Log.w(LOG_TAG, message)
    }

    fun warnThrottled(
        key: String,
        windowMs: Long = HOT_PATH_LOG_WINDOW_MS,
        message: () -> String
    ) {
        if (logThrottle.shouldLog("warn:$key", windowMs)) {
            warn(message())
        }
    }

    override fun error(message: String, throwable: Throwable?) {
        if (throwable == null) {
            Log.e(LOG_TAG, message)
        } else {
            Log.e(LOG_TAG, message, throwable)
        }
    }

    fun errorThrottled(
        key: String,
        throwable: Throwable? = null,
        windowMs: Long = HOT_PATH_LOG_WINDOW_MS,
        message: () -> String
    ) {
        if (logThrottle.shouldLog("error:$key", windowMs)) {
            error(message(), throwable)
        }
    }
}
