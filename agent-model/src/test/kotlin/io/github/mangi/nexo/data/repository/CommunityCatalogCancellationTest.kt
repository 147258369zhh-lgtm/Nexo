package io.github.mangi.nexo.data.repository

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

class CommunityCatalogCancellationTest {
    @Test fun cancellingRefreshAbortsInFlightHttpWithoutWaitingForTimeout() = runBlocking {
        val started = CompletableDeferred<Call>()
        val cancelled = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.complete(Unit)
                }
            })
            .addInterceptor { chain ->
                started.complete(chain.call())
                unblock.await(10, TimeUnit.SECONDS)
                throw IOException("Synthetic stalled response")
            }
            .build()
        try {
            withTimeout(5_000) {
                val refresh = launch { CommunityCatalogRepository.fetchRaw(client) }
                val call = started.await()
                refresh.cancel()
                cancelled.await()
                assertTrue(call.isCanceled())
                refresh.join()
                assertTrue(refresh.isCancelled)
            }
        } finally {
            unblock.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }
}
