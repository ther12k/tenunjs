package id.my.tenun.embedder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidOpaqueFallbackTest {
    @Test
    fun transparentFlagPreservesOpaqueBackgroundAndPaintedContent() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val size = 32
        for (flag in listOf("", "\"transparent\":true,")) {
            val variant = if (flag.isEmpty()) "flag omitted" else "transparent:true"
            val scene = """{
                "tenun":"display-list","version":1,"designWidth":$size,"contentHeight":$size,
                $flag"background":"#234567",
                "ops":[{"op":"rect","x":8,"y":8,"w":16,"h":16,"r":0,"color":"#DC6020"}],
                "taps":[]
            }"""

            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            try {
                var accepted = false
                instrumentation.runOnMainSync {
                    // A fresh view prevents a rejected scene from passing by retaining the baseline.
                    val view = TenunSurfaceView(instrumentation.targetContext)
                    val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
                    view.measure(spec, spec)
                    view.layout(0, 0, size, size)
                    view.syncFromScene(scene)
                    val committed = view.committedSceneForTest().first
                    accepted = committed != null
                    if (committed != null) view.renderDisplayListForTest(Canvas(bitmap), committed)
                }
                assertTrue("$variant: scene was not accepted", accepted)
                assertEquals("$variant: background outside the rect", Color.rgb(35, 69, 103), bitmap.getPixel(2, 2))
                assertEquals("$variant: content inside the rect", Color.rgb(220, 96, 32), bitmap.getPixel(16, 16))
            } finally {
                bitmap.recycle()
            }
        }
    }
}
