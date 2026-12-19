package io.github.mangi.nexo.agent.capability

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/** Prevents HTTP follow-ups from transmitting the same effectful request a second time. */
class SingleHttpDispatch {
    private val entered = AtomicBoolean()
    val mayHaveBeenSent: Boolean get() = entered.get()

    fun enter() {
        if (!entered.compareAndSet(false, true)) throw IOException("HTTP request already dispatched")
    }
}

fun Request.withSingleHttpDispatch(dispatch: SingleHttpDispatch = SingleHttpDispatch()): Request {
    val guardedBody = body?.let { original ->
        object : RequestBody() {
            override fun contentType() = original.contentType()
            override fun contentLength() = original.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = original.writeTo(sink)
        }
    }
    return newBuilder().tag(SingleHttpDispatch::class.java, dispatch).method(method, guardedBody).build()
}

fun OkHttpClient.Builder.guardSingleHttpDispatch(): OkHttpClient.Builder =
    addNetworkInterceptor { chain ->
        val request = chain.request()
        request.tag(SingleHttpDispatch::class.java)?.enter()
        chain.proceed(request)
    }
