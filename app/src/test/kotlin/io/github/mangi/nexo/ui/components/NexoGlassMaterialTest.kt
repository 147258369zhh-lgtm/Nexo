package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.glassRenderPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.GlassRenderPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.rememberGlassRenderPolicy
import io.github.zhh_lgtm.nexo.ui.foundation.NexoLensShader
import io.github.zhh_lgtm.nexo.ui.foundation.computeScaledLensUniforms

import android.graphics.RuntimeShader
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.ComposeView
import io.github.zhh_lgtm.nexo.ui.foundation.NexoAttachedAnimationState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoMotionHost
import io.github.zhh_lgtm.nexo.ui.foundation.ReportNexoMotionBlock
import io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoAttachedAnimationState
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.AppearanceSkin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NexoGlassMaterialTest {
    @Test
    fun attachedOverlayStateDoesNotDependOnWindowFocus() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        controller.get().window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        controller.setup().visible()
        try {
            val activity = controller.get()
            val view = ComposeView(activity)
            var state: NexoAttachedAnimationState? = null
            view.setContent {
                val current = rememberNexoAttachedAnimationState()
                SideEffect { state = current }
            }
            activity.setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            assertTrue(view.isAttachedToWindow)
            assertTrue(!view.hasWindowFocus())
            assertTrue(requireNotNull(state).visible)
            activity.setContentView(View(activity))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            assertTrue(!view.isAttachedToWindow)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun glassPolicyRemainsStableWhenMotionIsBlocked() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            val view = ComposeView(activity)
            val blocked = androidx.compose.runtime.mutableStateOf(false)
            var policy: GlassRenderPolicy? = null
            var lens: androidx.compose.runtime.State<Boolean>? = null
            view.setContent {
                io.github.mangi.nexo.ui.app.AgentAppTheme(
                    io.github.mangi.nexo.data.model.AppearanceSettings(skin = AppearanceSkin.LIQUID_GLASS), false,
                ) {
                    NexoMotionHost {
                        ReportNexoMotionBlock(blocked.value)
                        val current = rememberGlassRenderPolicy()
                        val active = io.github.zhh_lgtm.nexo.ui.foundation.rememberNexoLensActive()
                        SideEffect { policy = current; lens = active }
                    }
                }
            }
            activity.setContentView(view)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            val before = requireNotNull(policy)
            blocked.value = true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            assertEquals(before, policy)
            assertEquals(false, requireNotNull(lens).value)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun softwareLowRamAndDisabledEffectsAlwaysSelectStaticMaterial() {
        for (skin in AppearanceSkin.entries) {
            for (blur in listOf(false, true)) for (supported in listOf(false, true)) {
                for (hardware in listOf(false, true)) for (lowRam in listOf(false, true)) {
                    val policy = glassRenderPolicy(skin, blur, supported, hardware, lowRam)
                    val canSample = skin.isGlass && blur && supported && hardware && !lowRam
                    assertEquals(canSample, policy.sampleBackdrop)
                    assertEquals(canSample && skin == AppearanceSkin.LIQUID_GLASS, policy.refract)
                }
            }
        }
    }

    @Test
    fun disablingRefractionPreservesBackdropSamplingAndDefaultBehavior() {
        val disabled = glassRenderPolicy(
            AppearanceSkin.LIQUID_GLASS, true, true, true, false,
            refractionEnabled = false,
        )
        val default = glassRenderPolicy(AppearanceSkin.LIQUID_GLASS, true, true, true, false)

        assertEquals(true, disabled.sampleBackdrop)
        assertEquals(false, disabled.refract)
        assertEquals(true, default.sampleBackdrop)
        assertEquals(true, default.refract)
    }

    @Test
    fun lensShaderCompilesOnNativeSkiaAndAcceptsAllGeometryUniforms() {
        val shader = RuntimeShader(NexoLensShader)
        shader.setFloatUniform("extent", 240f, 96f)
        shader.setFloatUniform("inset", 24f)
        shader.setFloatUniform("radius", 32f)
        shader.setFloatUniform("rim", 14f)
        shader.setFloatUniform("bend", 5f)
    }

    @Test
    fun scaledLensUniformsStayWithinDownsampledTextureBounds() {
        val downscales = listOf(1, 2, 4, 8, 16)
        val cases = listOf(
            // 38dp 圆形按钮 @3x
            floatArrayOf(114f, 114f, 52f, 57f, 34.5f, 12f),
            // 136x38dp 顶部切换胶囊 @3x
            floatArrayOf(408f, 114f, 52f, 57f, 34.5f, 12f),
            // 390x80dp 底部输入框 @3x
            floatArrayOf(1170f, 240f, 64f, 72f, 34.5f, 12f),
            // 400x600dp 对话框 @3x
            floatArrayOf(1200f, 1800f, 96f, 84f, 34.5f, 12f),
        )
        for (scale in downscales) {
            for (c in cases) {
                val width = c[0]
                val height = c[1]
                val padding = c[2]
                val scaled = computeScaledLensUniforms(
                    widthPx = width,
                    heightPx = height,
                    paddingPx = padding,
                    radiusPx = c[3],
                    rimPx = c[4],
                    bendPx = c[5],
                    downscaleFactor = scale.toFloat(),
                )
                assertNotNull("scale=$scale size=${width}x$height", scaled)
                val u = requireNotNull(scaled)
                val texW = ((width + padding * 2f).toInt() / scale).coerceAtLeast(1).toFloat()
                val texH = ((height + padding * 2f).toInt() / scale).coerceAtLeast(1).toFloat()
                assertTrue(u.inset >= 0f)
                assertTrue("maxX=${u.inset + u.extentWidth} <= texW=$texW", u.inset + u.extentWidth <= texW + 1f)
                assertTrue("maxY=${u.inset + u.extentHeight} <= texH=$texH", u.inset + u.extentHeight <= texH + 1f)
                assertTrue(u.radius > 0f && u.radius <= minOf(u.extentWidth, u.extentHeight) * 0.5f + 0.01f)
                assertTrue(u.bend >= 0f && u.bend <= minOf(u.extentWidth, u.extentHeight) * 0.5f)
            }
        }
    }

    @Test
    fun fractionalDownscalePreservesLensGeometry() {
        val lens = requireNotNull(computeScaledLensUniforms(300f, 150f, 24f, 30f, 12f, 4f, 1.5f))
        assertEquals(200f, lens.extentWidth, 0.01f)
        assertEquals(100f, lens.extentHeight, 0.01f)
        assertEquals(16f, lens.inset, 0.01f)
    }

    @Test
    fun nexoShapesImplementCornerBasedShapeForBloomStrokeParity() {
        val uniform: CornerBasedShape = smoothShape(16.dp)
        val asymmetric: CornerBasedShape = NexoSmoothShape(topStart = 28.dp, topEnd = 28.dp)
        assertTrue(uniform is CornerBasedShape)
        assertTrue(asymmetric is CornerBasedShape)
    }

    @Test
    fun overlayTextStyleScalingPreservesUserTypographyKnobs() {
        val userTitle = TextStyle(
            fontSize = 21.25.sp,
            lineHeight = 31.875.sp,
            fontWeight = FontWeight(750),
            letterSpacing = 0.6.sp,
        )
        val scaled = scaleOverlayTextStyle(userTitle, 1.04f)
        assertEquals(21.25f * 1.04f, scaled.fontSize.value, 0.01f)
        assertEquals(31.875f * 1.04f, scaled.lineHeight.value, 0.01f)
        assertEquals(FontWeight(750), scaled.fontWeight)
        assertEquals(0.6f, scaled.letterSpacing.value, 0.001f)
    }
}
