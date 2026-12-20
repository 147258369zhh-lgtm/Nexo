package io.github.mangi.nexo.agent.voice

import java.io.File

internal class SmartTurnRuntime(file: File) : SmartTurnScorer, AutoCloseable {
    private var handle: Long

    init {
        System.loadLibrary("nexo_smart_turn")
        handle = nativeCreate(file.absolutePath)
        check(handle != 0L) { "Unable to initialize Smart Turn" }
    }

    @Synchronized
    override fun isComplete(samples: FloatArray): Boolean {
        check(handle != 0L) { "Smart Turn is closed" }
        return nativePredict(handle, samples) > 0.5f
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) {
            nativeClose(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(path: String): Long
    private external fun nativePredict(handle: Long, samples: FloatArray): Float
    private external fun nativeClose(handle: Long)
}
