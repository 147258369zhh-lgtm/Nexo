package io.github.mangi.nexo.storage

import android.os.Looper
import androidx.room.RoomDatabase
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** Synchronous host APIs use the owning database executor for main-thread calls. */
internal inline fun <T> runOffMain(db: RoomDatabase, crossinline block: () -> T): T {
    if (Looper.myLooper() != Looper.getMainLooper()) return block()
    val future = CompletableFuture<T>()
    db.queryExecutor.execute {
        try {
            future.complete(block())
        } catch (error: Throwable) {
            future.completeExceptionally(error)
        }
    }
    return try {
        future.get()
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw interrupted
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    }
}
