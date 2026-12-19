package io.github.mangi.nexo.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class SherpaTtsAudioCallbackTest {
    @Test fun exposesTheBoxedSignatureLookedUpByNativeSherpa() {
        val callback = SherpaTtsAudioCallback { samples -> samples.size }
        val method = callback.javaClass.getMethod("invoke", FloatArray::class.java)
        assertEquals(Int::class.javaObjectType, method.returnType)
        assertEquals(2, method.invoke(callback, floatArrayOf(0f, 0.5f)))
    }
}
