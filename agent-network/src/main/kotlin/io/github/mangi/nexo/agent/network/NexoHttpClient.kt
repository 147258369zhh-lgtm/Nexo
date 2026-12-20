package io.github.mangi.nexo.agent.network

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** Process-wide transport. Install run bindings without introducing an Android -> runtime dependency. */
object NexoHttpClient {
    @Volatile private var failureInterceptor: Interceptor? = null

    fun configure(interceptor: Interceptor) {
        failureInterceptor = interceptor
    }

    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxySelector(NexoNetworkProxyProvider.proxySelector())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                failureInterceptor?.intercept(chain) ?: chain.proceed(chain.request())
            }
            .eventListenerFactory { RunCallListener() }
            .build()
    }

    fun forScope(scope: TailscaleTrafficScope): OkHttpClient = when (scope) {
        TailscaleTrafficScope.GENERAL -> base
        else -> base.newBuilder().proxySelector(NexoNetworkProxyProvider.proxySelector(scope)).build()
    }

    fun withLease(builder: OkHttpClient.Builder, acquire: () -> AutoCloseable?): OkHttpClient.Builder =
        builder.eventListenerFactory { RunCallListener(acquire) }

    private class RunCallListener(private val acquire: (() -> AutoCloseable?)? = null) : EventListener() {
        private var lease: AutoCloseable? = null
        private var binding: AutoCloseable? = null

        override fun callStart(call: Call) {
            if (acquire != null) {
                lease = acquire.invoke()
                if (lease == null) call.cancel()
            }
            binding = RunExecutionScope.current()?.registerCancel(call::cancel)
        }

        // A streaming response belongs to its Run until its body is closed.
        override fun callEnd(call: Call) = release()
        override fun callFailed(call: Call, ioe: IOException) = release()

        private fun release() {
            try {
                binding?.close()
            } finally {
                binding = null
                lease?.close()
                lease = null
            }
        }
    }
}
